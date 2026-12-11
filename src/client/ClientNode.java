package client;

import model.Message;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * [Task 4 - Ka & Task 3 - Phi] Lõi máy khách phân tán TCP Client:
 * - [Task 4 - Ka]: Quản lý kết nối TCP Socket đa luồng, gửi Heartbeat định kỳ 2 giây,
 *   máy trạng thái RELEASED -> WANTED -> HELD kèm leaseToken (epoch), chặn gửi trùng REQUEST,
 *   cung cấp requestAccess(), releaseAccess(), sendRawRelease().
 * - [Task 3 - Phi]: Logic Auto-Failover retry sang Backup (500ms x 20 lần = 10s) trong handleConnectionLost().
 */
public class ClientNode {

    public enum State {
        RELEASED, // Rảnh ngoài vùng găng
        WANTED,   // Đã gửi REQUEST, chờ xếp hàng FIFO
        HELD      // Đã nhận GRANT, đang trong vùng găng
    }

    public interface ClientListener {
        void onStateChanged(State newState);
        void onGranted(long leaseToken, long leaseDurationMs, long currentBalance);
        void onWait(int queuePosition, String currentLockOwner);
        void onRevoked(String reason);
        void onTxResult(boolean success, String message, long newBalance);
        void onError(String errorMessage);
        void onBalanceSynced(long balance);
        void onFailoverStarted(String backupHost, int backupPort);
        void onFailoverSucceeded(String backupHost, int backupPort);
        void onLog(String logMessage);
        void onDisconnected();
    }

    private static final int FAILOVER_RETRY_INTERVAL_MS = 500;
    private static final int FAILOVER_MAX_ATTEMPTS = 20;

    private final String clientId;
    private final String primaryHost;
    private final int primaryPort;
    private final String backupHost;
    private final int backupPort;
    private final ClientListener listener;

    private Socket socket;
    private BufferedReader reader;
    private PrintWriter writer;

    private volatile boolean isConnected = false;
    private volatile boolean manualDisconnect = false;
    private volatile boolean usingBackup = false;
    private volatile State state = State.RELEASED;
    private volatile long currentLeaseToken = -1;
    private volatile boolean hasRegistered = false;
    private volatile boolean isFailingOver = false;


    private Thread listenerThread;
    private ScheduledExecutorService heartbeatScheduler;

    public ClientNode(String clientId, String primaryHost, int primaryPort,
                      String backupHost, int backupPort, ClientListener listener) {
        this.clientId = clientId;
        this.primaryHost = primaryHost;
        this.primaryPort = primaryPort;
        this.backupHost = backupHost;
        this.backupPort = backupPort;
        this.listener = listener;
    }

    public synchronized void connect() throws IOException {
        if (isConnected) return;
        manualDisconnect = false;
        usingBackup = false;
        hasRegistered = false;
        connectToEndpoint(primaryHost, primaryPort);
    }

    protected synchronized void connectToEndpoint(String host, int port) throws IOException {
        connectToEndpoint(host, port, 2000);
    }

    protected synchronized void connectToEndpoint(String host, int port, int connectTimeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        this.socket = s;
        this.reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        this.writer = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
        this.isConnected = true;
        this.currentLeaseToken = -1;
        setState(State.RELEASED);

        log(String.format("Đã kết nối tới Coordinator [%s:%d] (%s)",
                host, port, usingBackup ? "BACKUP MASTER" : "PRIMARY"));

        send(new Message(Message.REGISTER, clientId));

        stopHeartbeat();
        heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Client-Heartbeat-" + clientId);
            t.setDaemon(true);
            return t;
        });
        heartbeatScheduler.scheduleAtFixedRate(() -> {
            if (isConnected) {
                send(new Message(Message.HEARTBEAT, clientId));
            }
        }, 2, 2, TimeUnit.SECONDS);

        listenerThread = new Thread(this::listenIncomingMessages, "Client-Listener-" + clientId);
        listenerThread.start();
    }

    private void listenIncomingMessages() {
        try {
            String line;
            while (isConnected && (line = reader.readLine()) != null) {
                Message msg = Message.deserialize(line);
                if (msg == null) continue;
                handleIncomingMessage(msg);
            }
        } catch (SocketException e) {
            // Mất kết nối tới Server
        } catch (IOException e) {
            if (!manualDisconnect) {
                log("Mất kết nối mạng: " + e.getMessage());
            }
        } finally {
            handleConnectionLost();
        }
    }

    private void handleConnectionLost() {
        closeSocketOnly();

        // Chỉ kích hoạt Auto-Failover nếu:
        // 1. Không phải người dùng tự bấm ngắt
        // 2. Đã từng REGISTER thành công với Primary (tránh failover nhầm khi bị từ chối do ID rỗng/trùng)
        // 3. Chưa đang ở Backup và có cấu hình Backup hợp lệ
        if (manualDisconnect || !hasRegistered || usingBackup
                || backupHost == null || backupHost.isEmpty() || backupPort <= 0) {
            setState(State.RELEASED);
            currentLeaseToken = -1;
            hasRegistered = false;
            if (listener != null) listener.onDisconnected();
            return;
        }

        if (isFailingOver) return;
        isFailingOver = true;
        currentLeaseToken = -1;
        setState(State.RELEASED);

        log(String.format("!!! Mất kết nối tới Primary [%s:%d]! Bắt đầu Auto-Failover sang Backup [%s:%d] (retry 500ms trong 10s)...",
                primaryHost, primaryPort, backupHost, backupPort));
        if (listener != null) {
            listener.onFailoverStarted(backupHost, backupPort);
        }

        Thread failoverThread = new Thread(() -> {
            boolean reconnected = false;
            long deadlineMs = System.currentTimeMillis() + 12_000L;
            for (int attempt = 1; attempt <= FAILOVER_MAX_ATTEMPTS && !manualDisconnect; attempt++) {
                try {
                    usingBackup = true;
                    connectToEndpoint(backupHost, backupPort, 600);
                    reconnected = true;
                    log(String.format(">>> AUTO-FAILOVER THÀNH CÔNG ở lần thử %d! Đã chuyển sang Backup Master [%s:%d].",
                            attempt, backupHost, backupPort));
                    if (listener != null) {
                        listener.onFailoverSucceeded(backupHost, backupPort);
                    }
                    break;
                } catch (IOException backupEx) {
                    usingBackup = false;
                    // Nếu Primary khởi động lại ngay trước khi Backup kịp thăng cấp, nối lại Primary
                    try {
                        connectToEndpoint(primaryHost, primaryPort, 600);
                        reconnected = true;
                        log(String.format(">>> KẾT NỐI LẠI PRIMARY THÀNH CÔNG ở lần thử %d! [%s:%d] (Backup vẫn ở Standby).",
                                attempt, primaryHost, primaryPort));
                        if (listener != null) {
                            listener.onFailoverSucceeded(primaryHost, primaryPort);
                        }
                        break;
                    } catch (IOException primaryEx) {
                        if (System.currentTimeMillis() >= deadlineMs) {
                            break;
                        }
                        if (attempt % 4 == 1 || attempt == FAILOVER_MAX_ATTEMPTS) {
                            log(String.format("Đang chờ Backup [%s:%d] mở cổng hoặc Primary [%s:%d] phục hồi... (lần thử %d/%d)",
                                    backupHost, backupPort, primaryHost, primaryPort, attempt, FAILOVER_MAX_ATTEMPTS));
                        }
                        try {
                            Thread.sleep(FAILOVER_RETRY_INTERVAL_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }

            isFailingOver = false;
            if (!reconnected) {
                hasRegistered = false;
                log("!!! Auto-Failover thất bại (Backup lẫn Primary đều không phản hồi).");
                if (listener != null) listener.onDisconnected();
            }
        }, "Client-Failover-" + clientId);
        failoverThread.start();
    }

    private void handleIncomingMessage(Message msg) {
        String type = msg.getType();

        if (Message.GRANT.equals(type)) {
            long token = msg.getLong("leaseToken", -1);
            long leaseMs = msg.getLong("leaseMs", 5000);
            long bal = msg.getLong("balance", 0);
            this.currentLeaseToken = token;
            setState(State.HELD);
            log(String.format(">>> ĐƯỢC CẤP KHÓA (GRANT) | leaseToken=#%d | Hạn Lease: %d ms", token, leaseMs));
            if (listener != null) listener.onGranted(token, leaseMs, bal);

        } else if (Message.WAIT.equals(type)) {
            setState(State.WANTED);
            int pos = msg.getInt("queuePos", 1);
            String owner = msg.get("lockOwner");
            log(String.format("Vùng găng đang bận (bởi %s). Đang đứng ở vị trí #%d trong FIFO.", owner, pos));
            if (listener != null) listener.onWait(pos, owner);

        } else if (Message.REVOKE.equals(type)) {
            this.currentLeaseToken = -1;
            setState(State.RELEASED);
            String reason = msg.get("reason");
            log("!!! BỊ CƯỠNG CHẾ THU HỒI KHÓA (REVOKE): " + reason);
            if (listener != null) listener.onRevoked(reason);

        } else if (Message.TX_RESULT.equals(type)) {
            boolean ok = msg.getBoolean("success", false);
            String text = msg.get("message");
            long bal = msg.getLong("balance", 0);
            // Nếu Server ở chế độ Unsafe Mode (không cấp GRANT), trả trạng thái về RELEASED khi xong giao dịch
            if (state == State.WANTED) {
                setState(State.RELEASED);
            }
            log((ok ? "[KẾT QUẢ GD] " : "[TỪ CHỐI GD] ") + text);
            if (listener != null) listener.onTxResult(ok, text, bal);

        } else if (Message.ERROR.equals(type)) {
            String err = msg.get("message");
            log("[LỖI TỪ SERVER] " + err);
            if (err != null && err.contains("đã có máy khác sử dụng")) {
                manualDisconnect = true; // Không failover nếu bị từ chối do trùng Client ID
            }
            if (listener != null) listener.onError(err);

        } else if (Message.SYNC_BALANCE.equals(type)) {
            hasRegistered = true;
            long bal = msg.getLong("balance", 0);
            if (listener != null) listener.onBalanceSynced(bal);
        }
    }

    /**
     * Xin vào vùng găng (chặn gửi trùng khi đang WANTED hoặc HELD).
     */
    public synchronized boolean requestAccess(String txType, long amount) {
        if (!isConnected) {
            log("Chưa kết nối tới Coordinator!");
            return false;
        }
        if (state == State.WANTED || state == State.HELD) {
            log("Đang trong trạng thái " + state + " -> Chặn gửi trùng REQUEST!");
            return false;
        }
        setState(State.WANTED);
        log(String.format("Gửi REQUEST xin vào vùng găng [%s %,d VNĐ]...", txType, amount));
        send(new Message(Message.REQUEST, clientId)
                .put("txType", txType)
                .put("amount", String.valueOf(amount)));
        return true;
    }

    /**
     * Trả khóa kèm leaseToken hiện hành sau khi hoàn tất giao dịch.
     */
    public synchronized boolean releaseAccess(String txType, long amount) {
        if (!isConnected || state != State.HELD) {
            log("Không đang giữ khóa để gửi RELEASE!");
            return false;
        }
        long tokenToSend = this.currentLeaseToken;
        log(String.format("Gửi RELEASE trả khóa (leaseToken=#%d) kèm giao dịch [%s %,d VNĐ]...",
                tokenToSend, txType, amount));
        send(new Message(Message.RELEASE, clientId)
                .put("leaseToken", String.valueOf(tokenToSend))
                .put("txType", txType)
                .put("amount", String.valueOf(amount)));
        this.currentLeaseToken = -1;
        setState(State.RELEASED);
        return true;
    }

    /**
     * Gửi trực tiếp gói RELEASE với token chỉ định (dùng để kiểm thử gói RELEASE trễ sau REVOKE).
     */
    public synchronized void sendRawRelease(long leaseToken, String txType, long amount) {
        if (!isConnected) return;
        send(new Message(Message.RELEASE, clientId)
                .put("leaseToken", String.valueOf(leaseToken))
                .put("txType", txType)
                .put("amount", String.valueOf(amount)));
    }

    public synchronized void send(Message msg) {
        if (writer != null && socket != null && !socket.isClosed()) {
            writer.println(msg.serialize());
            writer.flush();
        }
    }

    public synchronized void disconnect() {
        manualDisconnect = true;
        hasRegistered = false;
        closeSocketOnly();
        currentLeaseToken = -1;
        setState(State.RELEASED);
        log("Đã ngắt kết nối khỏi Coordinator.");
    }

    private synchronized void closeSocketOnly() {
        isConnected = false;
        stopHeartbeat();
        try {
            if (socket != null && !socket.isClosed()) socket.close();
        } catch (IOException ignored) {
        }
        socket = null;
        writer = null;
        reader = null;
    }

    private void stopHeartbeat() {
        if (heartbeatScheduler != null) {
            heartbeatScheduler.shutdownNow();
            heartbeatScheduler = null;
        }
    }

    private void setState(State newState) {
        this.state = newState;
        if (listener != null) listener.onStateChanged(newState);
    }

    private void log(String msg) {
        if (listener != null) listener.onLog(msg);
    }

    public State getState() { return state; }
    public String getClientId() { return clientId; }
    public long getCurrentLeaseToken() { return currentLeaseToken; }
    public boolean isConnected() { return isConnected; }
    public boolean isUsingBackup() { return usingBackup; }
}
