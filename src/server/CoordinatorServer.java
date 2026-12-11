package server;

import model.Message;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * [Task 1 - Hoàng] Lõi TCP Server đa luồng cho Primary Coordinator
 * - Bind 0.0.0.0 nhận kết nối từ cả Localhost lẫn 5 laptop mạng LAN/Hotspot.
 * - Đặt socket.setSoTimeout(6000) để tự động phát hiện Client tắt Wi-Fi ngang trên Windows (3 nhịp Heartbeat 2s).
 * - Ủy quyền 100% logic khóa cho MutexLockManager và tài nguyên dùng chung cho server.BankAccountService.
 * - Hỗ trợ bật/tắt chế độ Mutex (Safe / Unsafe) và đồng bộ SYNC_STATE sang Backup Coordinator đang kết nối.
 */
public class CoordinatorServer implements MutexLockManager.MutexListener {

    public interface ServerListener {
        void onLog(String message);
        void onMutexStateChanged(boolean isLocked, String lockOwner, long leaseToken, long leaseRemainingMs);
        void onQueueChanged(List<String> waitingQueue);
        void onBalanceChanged(long newBalance);
        void onBackupCountChanged(int backupCount);
    }

    public static final int CLIENT_SO_TIMEOUT_MS = 6000; // 3 x Heartbeat(2s)
    public static final long DEFAULT_UNSAFE_DELAY_MS = 1500;

    private final int port;
    private final ServerListener listener;
    private final BankAccountService bankService;
    private final MutexLockManager mutexManager;

    private ServerSocket serverSocket;
    private volatile boolean isRunning = false;
    private volatile boolean mutexEnabled = true;
    private volatile long unsafeSimulatedDelayMs = DEFAULT_UNSAFE_DELAY_MS;

    private final Map<String, ClientHandler> activeClients = new ConcurrentHashMap<>();
    private final List<ClientHandler> backupHandlers = new CopyOnWriteArrayList<>();

    private ExecutorService threadPool;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    public CoordinatorServer(int port, long initialLeaseMs, ServerListener listener) {
        this(port, "account_data.txt", initialLeaseMs, listener);
    }

    public CoordinatorServer(int port, String dataFileName, long initialLeaseMs, ServerListener listener) {
        this.port = port;
        this.listener = listener;
        this.bankService = new BankAccountService(dataFileName);
        this.mutexManager = new MutexLockManager(initialLeaseMs, this);
    }

    public CoordinatorServer(int port, String dataFileName, long initialBalance, long initialLeaseMs, ServerListener listener) {
        this.port = port;
        this.listener = listener;
        this.bankService = new BankAccountService(dataFileName, initialBalance);
        this.mutexManager = new MutexLockManager(initialLeaseMs, this);
    }

    public synchronized void startServer() throws IOException {
        if (isRunning) return;
        serverSocket = new ServerSocket(port);
        isRunning = true;
        threadPool = Executors.newCachedThreadPool();

        mutexManager.start();
        log(String.format("Coordinator Server đã khởi động (bind 0.0.0.0:%d) | Số dư: %,d VNĐ | Lease: %ds",
                port, bankService.getBalance(), mutexManager.getLeaseDurationMs() / 1000));
        notifyBalance();
        notifyBackupCount();

        threadPool.execute(() -> {
            while (isRunning) {
                try {
                    Socket socket = serverSocket.accept();
                    socket.setSoTimeout(CLIENT_SO_TIMEOUT_MS);
                    ClientHandler handler = new ClientHandler(socket);
                    threadPool.execute(handler);
                } catch (SocketException e) {
                    if (!isRunning) break;
                } catch (IOException e) {
                    log("Lỗi tiếp nhận kết nối: " + e.getMessage());
                }
            }
        });
    }

    public synchronized void stopServer() {
        if (!isRunning) return;
        isRunning = false;
        mutexManager.stop();
        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        for (ClientHandler h : activeClients.values()) {
            h.close();
        }
        activeClients.clear();
        for (ClientHandler b : backupHandlers) {
            b.close();
        }
        backupHandlers.clear();
        notifyBackupCount();
        if (threadPool != null) {
            threadPool.shutdownNow();
        }
        log("Coordinator Server đã dừng hoạt động.");
    }

    public void setMutexEnabled(boolean enabled) {
        this.mutexEnabled = enabled;
        log(enabled
                ? ">>> Đã BẬT chế độ MUTEX (Safe Mode — Bảo vệ vùng găng theo FIFO)."
                : "!!! Đã TẮT chế độ MUTEX (Unsafe Mode — Chạy song song không khóa để demo Race Condition).");
    }

    public boolean isMutexEnabled() {
        return mutexEnabled;
    }

    public void setUnsafeSimulatedDelayMs(long delayMs) {
        this.unsafeSimulatedDelayMs = Math.max(0L, delayMs);
    }

    public void setLeaseSeconds(int seconds) {
        mutexManager.setLeaseDurationMs(seconds * 1000L);
    }

    public long getSharedBalance() {
        return bankService.getBalance();
    }

    public synchronized void resetBalance(long newBalance) {
        bankService.resetBalance(newBalance);
        log(String.format("Đã đặt lại số dư tài khoản chung về %,d VNĐ (đồng bộ ATM & Backup).", newBalance));
        broadcastBalance();
        pushSyncStateToBackups();
    }

    @Override
    public void onLockGranted(String clientId, long leaseToken, long leaseDurationMs) {
        ClientHandler handler = activeClients.get(clientId);
        if (handler == null) {
            mutexManager.handleClientDisconnect(clientId);
            return;
        }
        Message grantMsg = new Message(Message.GRANT, "COORDINATOR")
                .put("leaseToken", String.valueOf(leaseToken))
                .put("leaseMs", String.valueOf(leaseDurationMs))
                .put("balance", String.valueOf(bankService.getBalance()));
        handler.send(grantMsg);
    }

    @Override
    public void onClientQueued(String clientId, int position, String currentLockOwner) {
        ClientHandler handler = activeClients.get(clientId);
        if (handler != null) {
            Message waitMsg = new Message(Message.WAIT, "COORDINATOR")
                    .put("queuePos", String.valueOf(position))
                    .put("lockOwner", currentLockOwner == null ? "" : currentLockOwner);
            handler.send(waitMsg);
        }
    }

    @Override
    public void onLockRevoked(String clientId, long leaseToken, String reason) {
        ClientHandler handler = activeClients.get(clientId);
        if (handler != null) {
            Message revokeMsg = new Message(Message.REVOKE, "COORDINATOR")
                    .put("leaseToken", String.valueOf(leaseToken))
                    .put("reason", reason);
            handler.send(revokeMsg);
        }
    }

    @Override
    public void onStateChanged(boolean isLocked, String currentOwner, long currentLeaseToken, long remainingLeaseMs) {
        if (listener != null) {
            listener.onMutexStateChanged(isLocked, currentOwner, currentLeaseToken, remainingLeaseMs);
        }
    }

    @Override
    public void onQueueChanged(List<String> queueSnapshot) {
        if (listener != null) {
            listener.onQueueChanged(queueSnapshot);
        }
    }

    @Override
    public void onLog(String message) {
        log(message);
    }

    private void handleUnsafeTransaction(String clientId, String txType, long amount) {
        log(String.format("[UNSAFE-NO-LOCK] Nhận giao dịch %s %,d VNĐ từ [%s] -> Chạy song song KHÔNG khóa!",
                txType, amount, clientId));

        threadPool.execute(() -> {
            BankAccountService.TransactionResult res = bankService.executeUnsafe(txType, amount, unsafeSimulatedDelayMs);
            log(String.format("[UNSAFE] [%s]: %s", clientId, res.message));

            ClientHandler handler = activeClients.get(clientId);
            if (handler != null) {
                handler.send(new Message(Message.TX_RESULT, "COORDINATOR")
                        .put("success", String.valueOf(res.isSuccess))
                        .put("message", res.message)
                        .put("balance", String.valueOf(res.newBalance)));
            }
            broadcastBalance();
            pushSyncStateToBackups();
        });
    }

    private void handleRelease(String clientId, long leaseToken, String txType, long amount) {
        boolean released = mutexManager.releaseLock(clientId, leaseToken, () -> {
            BankAccountService.TransactionResult res = bankService.executeSafe(txType, amount);
            log(String.format("[SAFE] [%s]: %s", clientId, res.message));

            ClientHandler handler = activeClients.get(clientId);
            if (handler != null) {
                handler.send(new Message(Message.TX_RESULT, "COORDINATOR")
                        .put("success", String.valueOf(res.isSuccess))
                        .put("message", res.message)
                        .put("balance", String.valueOf(res.newBalance)));
            }
            broadcastBalance();
            pushSyncStateToBackups();
        });

        if (!released) {
            ClientHandler handler = activeClients.get(clientId);
            if (handler != null) {
                handler.send(new Message(Message.ERROR, "COORDINATOR")
                        .put("message", "RELEASE bị từ chối (khóa đã bị thu hồi hoặc leaseToken #" + leaseToken + " không khớp)."));
            }
        }
    }

    private void broadcastBalance() {
        long bal = bankService.getBalance();
        Message syncMsg = new Message(Message.SYNC_BALANCE, "COORDINATOR")
                .put("balance", String.valueOf(bal));
        for (ClientHandler h : activeClients.values()) {
            h.send(syncMsg);
        }
        notifyBalance();
    }

    private void pushSyncStateToBackups() {
        long bal = bankService.getBalance();
        Message stateMsg = new Message(Message.SYNC_STATE, "COORDINATOR")
                .put("balance", String.valueOf(bal));
        for (ClientHandler b : backupHandlers) {
            b.send(stateMsg);
        }
    }

    private void log(String msg) {
        String timedMsg = String.format("[%s] %s", LocalTime.now().format(TIME_FMT), msg);
        if (listener != null) {
            listener.onLog(timedMsg);
        }
    }

    private void notifyBalance() {
        if (listener != null) {
            listener.onBalanceChanged(bankService.getBalance());
        }
    }

    private void notifyBackupCount() {
        if (listener != null) {
            listener.onBackupCountChanged(backupHandlers.size());
        }
    }

    private class ClientHandler implements Runnable {
        private final Socket socket;
        private BufferedReader reader;
        private PrintWriter writer;
        private String clientId = null;
        private boolean isBackup = false;

        public ClientHandler(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                writer = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

                String line;
                while ((line = reader.readLine()) != null) {
                    Message msg = Message.deserialize(line);
                    if (msg == null) continue;

                    String type = msg.getType();
                    if (Message.REGISTER.equals(type)) {
                        String requestedId = msg.getSenderId();
                        if (requestedId == null || requestedId.isEmpty()) {
                            send(new Message(Message.ERROR, "COORDINATOR").put("message", "Client ID không được để trống!"));
                            break;
                        }
                        ClientHandler existing = activeClients.putIfAbsent(requestedId, this);
                        if (existing != null && existing != this) {
                            log(String.format("TỪ CHỐI kết nối: Client ID [%s] đã tồn tại trên hệ thống!", requestedId));
                            send(new Message(Message.ERROR, "COORDINATOR")
                                    .put("message", "Client ID [" + requestedId + "] đã có máy khác sử dụng! Vui lòng đổi ID."));
                            break;
                        }
                        this.clientId = requestedId;
                        log(String.format("Client [%s] đã kết nối từ %s", clientId, socket.getRemoteSocketAddress()));
                        send(new Message(Message.SYNC_BALANCE, "COORDINATOR")
                                .put("balance", String.valueOf(bankService.getBalance())));

                    } else if (Message.REGISTER_BACKUP.equals(type)) {
                        this.isBackup = true;
                        this.clientId = msg.getSenderId().isEmpty() ? "BACKUP_STANDBY" : msg.getSenderId();
                        backupHandlers.add(this);
                        notifyBackupCount();
                        log(String.format("Backup Coordinator [%s] đã kết nối Standby từ %s",
                                clientId, socket.getRemoteSocketAddress()));
                        send(new Message(Message.SYNC_STATE, "COORDINATOR")
                                .put("balance", String.valueOf(bankService.getBalance())));

                    } else if (Message.REQUEST.equals(type)) {
                        if (clientId == null || isBackup) continue;
                        String tx = msg.get("txType") != null ? msg.get("txType") : "WITHDRAW";
                        long amt = msg.getLong("amount", 0);
                        if (!mutexEnabled) {
                            handleUnsafeTransaction(clientId, tx, amt);
                        } else {
                            log(String.format("Nhận REQUEST từ [%s] (%s %,d VNĐ)", clientId, tx, amt));
                            mutexManager.requestLock(clientId);
                        }

                    } else if (Message.UNSAFE_TX.equals(type)) {
                        if (clientId == null || isBackup) continue;
                        String tx = msg.get("txType") != null ? msg.get("txType") : "WITHDRAW";
                        long amt = msg.getLong("amount", 0);
                        handleUnsafeTransaction(clientId, tx, amt);

                    } else if (Message.RELEASE.equals(type)) {
                        if (clientId == null || isBackup) continue;
                        String tx = msg.get("txType") != null ? msg.get("txType") : "CHECK";
                        long amt = msg.getLong("amount", 0);
                        long token = msg.getLong("leaseToken", -1);
                        handleRelease(clientId, token, tx, amt);

                    } else if (Message.HEARTBEAT.equals(type)) {
                        if (isBackup) {
                            send(new Message(Message.HEARTBEAT, "COORDINATOR"));
                        }
                    }
                }
            } catch (SocketTimeoutException e) {
                log(String.format("TIMEOUT kết nối (quá %ds không nhận Heartbeat) từ [%s] -> Ngắt kết nối an toàn!",
                        CLIENT_SO_TIMEOUT_MS / 1000, clientId == null ? "UNKNOWN" : clientId));
            } catch (SocketException e) {
                // Client đóng ứng dụng hoặc mất mạng
            } catch (IOException e) {
                if (isRunning) {
                    log("Lỗi đọc dữ liệu từ [" + (clientId == null ? "UNKNOWN" : clientId) + "]: " + e.getMessage());
                }
            } finally {
                close();
                if (isBackup) {
                    backupHandlers.remove(this);
                    notifyBackupCount();
                    if (isRunning) {
                        log(String.format("Backup Coordinator [%s] đã ngắt kết nối Standby.", clientId));
                    }
                } else if (clientId != null) {
                    if (activeClients.remove(clientId, this)) {
                        if (isRunning) {
                            log(String.format("Client [%s] đã ngắt kết nối.", clientId));
                        }
                        mutexManager.handleClientDisconnect(clientId);
                    }
                }
            }
        }

        public synchronized void send(Message msg) {
            if (writer != null && !socket.isClosed()) {
                writer.println(msg.serialize());
                writer.flush();
            }
        }

        public void close() {
            try {
                if (socket != null && !socket.isClosed()) socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
