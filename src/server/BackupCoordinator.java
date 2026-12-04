package server;

import model.Message;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * THÀNH VIÊN 3 PHỤ TRÁCH CHỊU LỖI SINGLE POINT OF FAILURE (SPOF):
 * Máy Chủ Dự Phòng (Backup Coordinator - Hot-Standby):
 * 1. Chủ động kết nối TCP vào Primary (:8888) từ đầu với lệnh REGISTER_BACKUP để nhận SYNC_STATE (số dư).
 * 2. Mỗi khi nhận SYNC_STATE, ghi bền vững xuống file backup_account_data.txt.
 * 3. Gửi Heartbeat mỗi 1 giây; nếu mất kết nối và thử nối lại 3 lần liên tiếp đều thất bại ->
 *    Tự thăng cấp lên MASTER, mở cổng Backup (:8889) bằng CoordinatorServer mới.
 * 4. Failover sạch: GIỮ NGUYÊN số dư (balance) đã đồng bộ, RESET lock = FREE và queue = [] để tránh kẹt khóa giả.
 */
public class BackupCoordinator {

    public interface BackupListener {
        void onBackupLog(String message);
        void onBalanceSynced(long balance);
        void onStandbyConnected(String primaryAddress);
        void onPromotedToMaster(int masterPort, long preservedBalance);
        void onMasterMutexStateChanged(boolean isLocked, String owner, long leaseToken, long remainingMs);
        void onMasterQueueChanged(List<String> queue);
    }

    private static final String BACKUP_DATA_FILE = "backup_account_data.txt";
    private static final int MAX_FAILURES_BEFORE_FAILOVER = 3;
    private static final int CONNECT_TIMEOUT_MS = 1000;
    private static final int READ_TIMEOUT_MS = 2500;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final String primaryHost;
    private final int primaryPort;
    private final int backupPort;
    private final long defaultLeaseMs;
    private final BackupListener listener;

    private volatile boolean isRunning = false;
    private volatile boolean isMaster = false;
    private volatile long replicatedBalance = BankAccountService.DEFAULT_BALANCE;

    private Socket standbySocket;
    private PrintWriter standbyWriter;
    private Thread monitorThread;
    private ScheduledExecutorService heartbeatExec;

    private CoordinatorServer promotedServer;

    public BackupCoordinator(String primaryHost, int primaryPort, int backupPort, long defaultLeaseMs, BackupListener listener) {
        this.primaryHost = primaryHost;
        this.primaryPort = primaryPort;
        this.backupPort = backupPort;
        this.defaultLeaseMs = defaultLeaseMs;
        this.listener = listener;
    }

    public synchronized void startStandby() {
        if (isRunning) return;
        isRunning = true;
        isMaster = false;

        log(String.format("Khởi động Backup Coordinator (Hot-Standby). Mục tiêu giám sát Primary: [%s:%d], cổng dự phòng: %d.",
                primaryHost, primaryPort, backupPort));

        monitorThread = new Thread(this::standbyLoop, "Backup-Standby-Monitor");
        monitorThread.start();
    }

    private void standbyLoop() {
        int consecutiveFailures = 0;

        while (isRunning && !isMaster) {
            try {
                Socket sock = new Socket();
                sock.connect(new InetSocketAddress(primaryHost, primaryPort), CONNECT_TIMEOUT_MS);
                sock.setSoTimeout(READ_TIMEOUT_MS);
                standbySocket = sock;

                BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                standbyWriter = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true);

                sendToPrimary(new Message(Message.REGISTER_BACKUP, "BACKUP_" + backupPort));
                consecutiveFailures = 0;
                log(String.format("Đã kết nối Standby tới Primary [%s:%d]. Đang chờ nhận SYNC_STATE...", primaryHost, primaryPort));
                if (listener != null) {
                    listener.onStandbyConnected(primaryHost + ":" + primaryPort);
                }

                startHeartbeatSender();

                String line;
                while (isRunning && !isMaster && (line = reader.readLine()) != null) {
                    Message msg = Message.deserialize(line);
                    if (msg == null) continue;

                    if (Message.SYNC_STATE.equals(msg.getType())) {
                        long bal = msg.getLong("balance", replicatedBalance);
                        replicatedBalance = bal;
                        persistReplicaBalance(bal);
                        log(String.format("Nhận SYNC_STATE từ Primary -> Số dư đồng bộ: %,d VNĐ (đã lưu %s)",
                                bal, BACKUP_DATA_FILE));
                        if (listener != null) {
                            listener.onBalanceSynced(bal);
                        }
                    }
                }

                if (isRunning && !isMaster) {
                    throw new IOException("Primary đã đóng kết nối Standby.");
                }

            } catch (IOException e) {
                stopHeartbeatSender();
                closeStandbySocket();
                if (!isRunning || isMaster) break;

                consecutiveFailures++;
                log(String.format("CẢNH BÁO: Mất kết nối Primary (%d/%d lần thất bại) - %s",
                        consecutiveFailures, MAX_FAILURES_BEFORE_FAILOVER, e.getMessage()));

                if (consecutiveFailures >= MAX_FAILURES_BEFORE_FAILOVER) {
                    triggerFailover();
                    break;
                }

                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void persistReplicaBalance(long balance) {
        try {
            Files.write(Paths.get(BACKUP_DATA_FILE), String.valueOf(balance).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private void startHeartbeatSender() {
        stopHeartbeatSender();
        heartbeatExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Backup-Heartbeat");
            t.setDaemon(true);
            return t;
        });
        heartbeatExec.scheduleAtFixedRate(() -> {
            if (isRunning && !isMaster) {
                sendToPrimary(new Message(Message.HEARTBEAT, "BACKUP_" + backupPort));
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private void stopHeartbeatSender() {
        if (heartbeatExec != null) {
            heartbeatExec.shutdownNow();
            heartbeatExec = null;
        }
    }

    private synchronized void sendToPrimary(Message msg) {
        if (standbyWriter != null && standbySocket != null && !standbySocket.isClosed()) {
            standbyWriter.println(msg.serialize());
            standbyWriter.flush();
        }
    }

    private synchronized void triggerFailover() {
        if (isMaster || !isRunning) return;
        isMaster = true;
        stopHeartbeatSender();
        closeStandbySocket();

        log("============================================================");
        log("PRIMARY COORDINATOR ĐÃ SẬP! KÍCH HOẠT FAILOVER SẠCH!");
        log(String.format("Thăng cấp thành MASTER MỚI trên cổng %d | Bảo toàn số dư: %,d VNĐ",
                backupPort, replicatedBalance));
        log("Reset trạng thái: lock = FREE, queue = [] (tránh kẹt khóa giả).");
        log("============================================================");

        promotedServer = new CoordinatorServer(
                backupPort,
                BACKUP_DATA_FILE,
                replicatedBalance,
                defaultLeaseMs,
                new CoordinatorServer.ServerListener() {
                    @Override
                    public void onLog(String message) {
                        if (listener != null) listener.onBackupLog(message);
                    }

                    @Override
                    public void onMutexStateChanged(boolean isLocked, String lockOwner, long leaseToken, long leaseRemainingMs) {
                        if (listener != null) {
                            listener.onMasterMutexStateChanged(isLocked, lockOwner, leaseToken, leaseRemainingMs);
                        }
                    }

                    @Override
                    public void onQueueChanged(List<String> waitingQueue) {
                        if (listener != null) listener.onMasterQueueChanged(waitingQueue);
                    }

                    @Override
                    public void onBalanceChanged(long newBalance) {
                        replicatedBalance = newBalance;
                        if (listener != null) listener.onBalanceSynced(newBalance);
                    }

                    @Override
                    public void onBackupCountChanged(int backupCount) {
                    }
                }
        );

        try {
            promotedServer.startServer();
            if (listener != null) {
                listener.onPromotedToMaster(backupPort, replicatedBalance);
            }
        } catch (IOException e) {
            log("LỖI NGHIÊM TRỌNG khi mở cổng Master " + backupPort + ": " + e.getMessage());
        }
    }

    public void setMasterLeaseSeconds(int seconds) {
        if (isMaster && promotedServer != null) {
            promotedServer.setLeaseSeconds(seconds);
        }
    }

    public void resetMasterBalance(long newBalance) {
        if (isMaster && promotedServer != null) {
            promotedServer.resetBalance(newBalance);
        }
    }

    public synchronized void stopBackup() {
        isRunning = false;
        stopHeartbeatSender();
        closeStandbySocket();
        if (promotedServer != null) {
            promotedServer.stopServer();
            promotedServer = null;
        }
        log("Backup Coordinator đã dừng.");
    }

    private void closeStandbySocket() {
        try {
            if (standbySocket != null && !standbySocket.isClosed()) {
                standbySocket.close();
            }
        } catch (IOException ignored) {
        }
        standbySocket = null;
        standbyWriter = null;
    }

    private void log(String msg) {
        String timed = String.format("[%s] [BACKUP] %s", LocalTime.now().format(TIME_FMT), msg);
        if (listener != null) {
            listener.onBackupLog(timed);
        } else {
            System.out.println(timed);
        }
    }

    public boolean isMaster() { return isMaster; }
    public boolean isRunning() { return isRunning; }
    public long getReplicatedBalance() { return replicatedBalance; }
    public CoordinatorServer getPromotedServer() { return promotedServer; }
}
