package test;

import client.ClientNode;
import server.CoordinatorServer;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [Task 5 - Thanh] Công cụ Stress Test & Benchmark tự động (10 Clients đồng thời qua TCP Socket):
 * - Có bước JVM warm-up trước khi bấm giờ chính thức.
 * - Dùng CountDownLatch 3 tầng (allReady -> startGun -> allDone) để bắn đồng loạt.
 * - Có kiểm soát deadline chống treo vô hạn khi timeout, tính chính xác TPS & độ trễ TB.
 * - So sánh trực tiếp Unsafe Mode (Lost Update) vs Safe Mode (0% sai lệch Safety).
 */
public class StressTestRunner {

    private static final int TEST_PORT = 18888;
    private static final String TEST_FILE = "stress_test_account.txt";
    private static final long INITIAL_BALANCE = 10_000_000L;
    private static final long TX_TIMEOUT_MS = 5000L;

    public static void main(String[] args) throws Exception {
        System.out.println("=========================================================================");
        System.out.println("  STRESS TEST & BENCHMARK - CENTRALIZED MUTUAL EXCLUSION (TCP SOCKET)");
        System.out.println("=========================================================================");

        CoordinatorServer server = new CoordinatorServer(TEST_PORT, TEST_FILE, INITIAL_BALANCE, 5000L,
                new CoordinatorServer.ServerListener() {
                    @Override public void onLog(String message) {}
                    @Override public void onMutexStateChanged(boolean isLocked, String lockOwner, long leaseToken, long leaseRemainingMs) {}
                    @Override public void onQueueChanged(List<String> waitingQueue) {}
                    @Override public void onBalanceChanged(long newBalance) {}
                    @Override public void onBackupCountChanged(int backupCount) {}
                });

        server.startServer();
        try {
            // Bước 0: Warm-up JVM & TCP Socket (2 Clients x 2 GD) để ổn định số liệu JIT
            server.setMutexEnabled(true);
            server.resetBalance(INITIAL_BALANCE);
            runBenchmark(server, true, 2, 2, 10_000L, true);

            // Bước 1: UNSAFE MODE — 10 Clients x 5 GD rút 100,000 VNĐ = 50 GD (Kỳ vọng còn 5,000,000 VNĐ)
            server.setMutexEnabled(false);
            server.setUnsafeSimulatedDelayMs(60);
            server.resetBalance(INITIAL_BALANCE);
            runBenchmark(server, false, 10, 5, 100_000L, false);

            // Bước 2: SAFE MODE — 10 Clients x 10 GD rút 50,000 VNĐ = 100 GD (Kỳ vọng còn 5,000,000 VNĐ)
            server.setMutexEnabled(true);
            server.resetBalance(INITIAL_BALANCE);
            runBenchmark(server, true, 10, 10, 50_000L, false);
        } finally {
            server.stopServer();
            Files.deleteIfExists(Paths.get(TEST_FILE));
        }

        System.out.println("=========================================================================");
        System.out.println("  HOAN TAT BENCHMARK! Co the copy bang so lieu tren vao Chuong 4 Bao cao.");
        System.out.println("=========================================================================");
    }

    private static void runBenchmark(CoordinatorServer server, boolean safeMode,
                                     int numClients, int txPerClient, long amountPerTx,
                                     boolean isWarmUp) throws Exception {
        int totalTx = numClients * txPerClient;
        long expectedWithdraw = totalTx * amountPerTx;
        long expectedBalance = INITIAL_BALANCE - expectedWithdraw;

        CountDownLatch allReady = new CountDownLatch(numClients);
        CountDownLatch startGun = new CountDownLatch(1);
        CountDownLatch allDone = new CountDownLatch(numClients);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger completedCount = new AtomicInteger(0);
        AtomicInteger timeoutCount = new AtomicInteger(0);
        AtomicLong totalLatencyMs = new AtomicLong(0);

        ClientNode[] clients = new ClientNode[numClients];

        for (int i = 0; i < numClients; i++) {
            final int idx = i;
            final String cid = String.format("%s_ATM_%02d", isWarmUp ? "WARMUP" : "STRESS", i + 1);
            final Object txLock = new Object();
            final boolean[] txFinished = {false};

            clients[i] = new ClientNode(cid, "127.0.0.1", TEST_PORT, "", 0, new ClientNode.ClientListener() {
                @Override public void onStateChanged(ClientNode.State newState) {}

                @Override
                public void onGranted(long leaseToken, long leaseDurationMs, long currentBalance) {
                    clients[idx].releaseAccess("WITHDRAW", amountPerTx);
                }

                @Override public void onWait(int queuePosition, String currentLockOwner) {}
                @Override public void onRevoked(String reason) {}

                @Override
                public void onTxResult(boolean success, String message, long newBalance) {
                    if (success) successCount.incrementAndGet();
                    synchronized (txLock) {
                        txFinished[0] = true;
                        txLock.notifyAll();
                    }
                }

                @Override public void onError(String errorMessage) {}
                @Override public void onBalanceSynced(long balance) {}
                @Override public void onFailoverStarted(String backupHost, int backupPort) {}
                @Override public void onFailoverSucceeded(String backupHost, int backupPort) {}
                @Override public void onLog(String logMessage) {}
                @Override public void onDisconnected() {}
            });

            clients[i].connect();

            Thread worker = new Thread(() -> {
                allReady.countDown();
                try {
                    startGun.await();
                    for (int t = 0; t < txPerClient; t++) {
                        long t0 = System.currentTimeMillis();
                        long deadline = t0 + TX_TIMEOUT_MS;
                        boolean completed;
                        synchronized (txLock) {
                            txFinished[0] = false;
                            clients[idx].requestAccess("WITHDRAW", amountPerTx);
                            while (!txFinished[0]) {
                                long remain = deadline - System.currentTimeMillis();
                                if (remain <= 0) {
                                    break;
                                }
                                txLock.wait(remain);
                            }
                            completed = txFinished[0];
                        }
                        if (completed) {
                            completedCount.incrementAndGet();
                            totalLatencyMs.addAndGet(System.currentTimeMillis() - t0);
                        } else {
                            timeoutCount.incrementAndGet();
                            System.err.println("[WARN] Timeout giao dich tai " + cid + " lan " + (t + 1));
                        }
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    allDone.countDown();
                }
            }, "StressWorker-" + cid);
            worker.start();
        }

        allReady.await(5, TimeUnit.SECONDS);
        Thread.sleep(150); // Đợi các gói REGISTER hoàn tất
        long benchStart = System.currentTimeMillis();
        startGun.countDown();
        allDone.await(60, TimeUnit.SECONDS);
        long elapsedMs = Math.max(1, System.currentTimeMillis() - benchStart);

        for (ClientNode c : clients) {
            c.disconnect();
        }

        if (isWarmUp) {
            return;
        }

        long actualBalance = server.getSharedBalance();
        long discrepancy = Math.abs(actualBalance - expectedBalance);
        double lossPct = (discrepancy * 100.0) / expectedWithdraw;
        double tps = (completedCount.get() * 1000.0) / elapsedMs;
        double avgLatency = completedCount.get() > 0
                ? (double) totalLatencyMs.get() / completedCount.get() : 0;

        System.out.println();
        System.out.printf(">>> CHE DO: %s (%d Clients x %d GD rut %,d VND = %d GD)%n",
                safeMode ? "SAFE MODE (CO MUTEX FIFO)" : "UNSAFE MODE (TAT MUTEX)",
                numClients, txPerClient, amountPerTx, totalTx);
        System.out.printf("    - Giao dich thanh cong : %d / %d (Timeout: %d)%n",
                successCount.get(), totalTx, timeoutCount.get());
        System.out.printf("    - So du ky vong        : %,d VND%n", expectedBalance);
        System.out.printf("    - So du thuc te        : %,d VND%n", actualBalance);
        System.out.printf("    - Sai lech (Lost Update): %,d VND (%.2f%%)%n", discrepancy, lossPct);
        System.out.printf("    - Tong thoi gian       : %d ms | Thong luong: %.1f TPS | Do tre TB: %.1f ms/GD%n",
                elapsedMs, tps, avgLatency);
        System.out.printf("    - Ket luan Safety      : %s%n",
                discrepancy == 0 ? "DAT 100% (KHONG SAI LECH)" : "VI PHAM SAFETY (MAT DU LIEU!)");
    }
}
