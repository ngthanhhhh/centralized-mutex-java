package server;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * [Task 2 - Quỳnh] Lõi giải thuật Loại trừ tương hỗ tập trung (Centralized Mutual Exclusion)
 * - Hàng đợi FIFO (ConcurrentLinkedQueue) đảm bảo tính công bằng (Fairness).
 * - Lease Checker quét mỗi 250ms chống Deadlock khi Client bị treo/đơ ứng dụng.
 * - Cơ chế leaseToken (epoch) tăng dần để chặn bản tin RELEASE gửi trễ sau khi khóa đã bị REVOKE.
 * - Chặn trùng REQUEST từ cùng một Client và tự động dọn FIFO khi Client ngắt kết nối đột ngột.
 */
public class MutexLockManager {

    public interface MutexListener {
        void onLockGranted(String clientId, long leaseToken, long leaseDurationMs);
        void onClientQueued(String clientId, int position, String currentLockOwner);
        void onLockRevoked(String clientId, long leaseToken, String reason);
        void onStateChanged(boolean isLocked, String currentOwner, long currentLeaseToken, long remainingLeaseMs);
        void onQueueChanged(List<String> queueSnapshot);
        void onLog(String message);
    }

    public static final long LEASE_CHECK_INTERVAL_MS = 250L;
    public static final long MIN_LEASE_MS = 1000L;

    private final MutexListener listener;
    private final Queue<String> waitQueue = new ConcurrentLinkedQueue<>();

    private volatile long leaseDurationMs;
    private String currentOwner = null;
    private long currentLeaseToken = 0L;
    private long leaseDeadlineMs = 0L;

    private ScheduledExecutorService leaseChecker;
    private volatile boolean isRunning = false;

    public MutexLockManager(long initialLeaseMs, MutexListener listener) {
        this.leaseDurationMs = Math.max(MIN_LEASE_MS, initialLeaseMs);
        this.listener = listener;
    }

    /**
     * Khởi động luồng nền kiểm tra Lease Timeout mỗi 250ms
     */
    public synchronized void start() {
        if (isRunning) return;
        isRunning = true;
        leaseChecker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Mutex-Lease-Checker");
            t.setDaemon(true);
            return t;
        });
        leaseChecker.scheduleAtFixedRate(
                this::checkLeaseTimeout,
                LEASE_CHECK_INTERVAL_MS,
                LEASE_CHECK_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );
        notifyStateAndQueue();
    }

    /**
     * Dừng bộ điều phối khóa và xóa sạch trạng thái
     */
    public synchronized void stop() {
        isRunning = false;
        if (leaseChecker != null) {
            leaseChecker.shutdownNow();
            leaseChecker = null;
        }
        currentOwner = null;
        leaseDeadlineMs = 0L;
        waitQueue.clear();
        notifyStateAndQueue();
    }

    public synchronized void setLeaseDurationMs(long newLeaseMs) {
        this.leaseDurationMs = Math.max(MIN_LEASE_MS, newLeaseMs);
        // Nếu đang có tiến trình giữ khóa, cập nhật lại mốc thời gian hết hạn theo thời lượng mới
        if (currentOwner != null) {
            leaseDeadlineMs = System.currentTimeMillis() + this.leaseDurationMs;
            notifyStateAndQueue();
        }
        if (listener != null) {
            listener.onLog(String.format("[MUTEX] Đã cập nhật thời hạn Lease mới: %ds", this.leaseDurationMs / 1000));
        }
    }

    public long getLeaseDurationMs() {
        return leaseDurationMs;
    }

    /**
     * Xử lý bản tin REQUEST từ Client
     */
    public synchronized void requestLock(String clientId) {
        if (clientId == null || clientId.trim().isEmpty()) return;

        // 1. Chặn trùng REQUEST nếu Client đang giữ khóa
        if (clientId.equals(currentOwner)) {
            if (listener != null) {
                listener.onLog(String.format("[MUTEX] Bỏ qua REQUEST trùng từ [%s] (đang giữ khóa token #%d).",
                        clientId, currentLeaseToken));
            }
            return;
        }

        // 2. Chặn trùng REQUEST nếu Client đã nằm sẵn trong hàng đợi FIFO
        if (waitQueue.contains(clientId)) {
            int pos = getQueuePosition(clientId);
            if (listener != null) {
                listener.onLog(String.format("[MUTEX] Bỏ qua REQUEST trùng từ [%s] (đã ở vị trí #%d trong FIFO).",
                        clientId, pos));
                listener.onClientQueued(clientId, pos, currentOwner);
            }
            return;
        }

        // 3. Nếu vùng găng đang RẢNH -> Cấp khóa GRANT ngay lập tức
        if (currentOwner == null) {
            grantTo(clientId);
        } else {
            // 4. Nếu vùng găng đang BẬN -> Đưa vào cuối hàng đợi FIFO và gửi WAIT
            waitQueue.offer(clientId);
            int pos = getQueuePosition(clientId);
            if (listener != null) {
                listener.onLog(String.format("[MUTEX] Vùng găng đang BẬN bởi [%s] -> Đưa [%s] vào hàng đợi FIFO (vị trí #%d).",
                        currentOwner, clientId, pos));
                listener.onClientQueued(clientId, pos, currentOwner);
            }
            notifyStateAndQueue();
        }
    }

    /**
     * Xử lý bản tin RELEASE từ Client kèm kiểm tra leaseToken và thực thi giao dịch trong vùng găng
     */
    public synchronized boolean releaseLock(String clientId, long token, Runnable criticalSectionAction) {
        // Kiểm tra tính hợp lệ của chủ khóa và leaseToken (chặn RELEASE trễ sau khi bị REVOKE)
        if (currentOwner == null || !currentOwner.equals(clientId) || token != currentLeaseToken) {
            if (listener != null) {
                listener.onLog(String.format("[MUTEX-REJECT] Từ chối RELEASE từ [%s] (token gửi=#%d, owner hiện tại=%s, token hiện tại=#%d).",
                        clientId, token, currentOwner == null ? "FREE" : currentOwner, currentLeaseToken));
            }
            return false;
        }

        if (listener != null) {
            listener.onLog(String.format("[MUTEX] Nhận RELEASE hợp lệ từ [%s] (token #%d) -> Thực thi & trả khóa.",
                    clientId, token));
        }

        // Thực hiện thao tác cập nhật tài nguyên chung (Critical Section) trước khi nhả khóa
        if (criticalSectionAction != null) {
            criticalSectionAction.run();
        }

        // Giải phóng khóa hiện tại và chuyển giao cho tiến trình kế tiếp trong FIFO
        currentOwner = null;
        leaseDeadlineMs = 0L;
        grantNextInQueue();
        return true;
    }

    /**
     * Bộ quét định kỳ mỗi 250ms phát hiện Client giữ khóa quá hạn Lease (chống Deadlock)
     */
    public synchronized void checkLeaseTimeout() {
        if (!isRunning || currentOwner == null) return;

        long now = System.currentTimeMillis();
        long remaining = leaseDeadlineMs - now;

        if (remaining <= 0) {
            String expiredClient = currentOwner;
            long expiredToken = currentLeaseToken;
            String reason = String.format("Quá hạn Lease %ds không gửi RELEASE", leaseDurationMs / 1000);

            if (listener != null) {
                listener.onLog(String.format("[LEASE-TIMEOUT] [%s] giữ khóa quá %ds -> Cưỡng chế REVOKE (token #%d)!",
                        expiredClient, leaseDurationMs / 1000, expiredToken));
                listener.onLockRevoked(expiredClient, expiredToken, reason);
            }

            currentOwner = null;
            leaseDeadlineMs = 0L;
            grantNextInQueue();
        } else {
            // Cập nhật đồng hồ đếm ngược thời gian Lease còn lại lên giao diện Server
            if (listener != null) {
                listener.onStateChanged(true, currentOwner, currentLeaseToken, remaining);
            }
        }
    }

    /**
     * Xử lý khi Client ngắt kết nối đột ngột (tắt app hoặc đứt Wi-Fi)
     */
    public synchronized void handleClientDisconnect(String clientId) {
        if (clientId == null) return;

        // 1. Dọn dẹp nếu Client đang đứng chờ trong hàng đợi FIFO
        boolean removedFromQueue = waitQueue.remove(clientId);
        if (removedFromQueue) {
            if (listener != null) {
                listener.onLog(String.format("[MUTEX-CLEANUP] Đã xóa [%s] khỏi hàng đợi FIFO do mất kết nối.", clientId));
            }
            notifyStateAndQueue();
        }

        // 2. Nếu Client rớt mạng đúng lúc đang giữ khóa -> Giải phóng ngay lập tức cho người kế tiếp
        if (clientId.equals(currentOwner)) {
            if (listener != null) {
                listener.onLog(String.format("[MUTEX-CLEANUP] Chủ khóa [%s] mất kết nối (token #%d) -> Thu hồi khóa khẩn cấp!",
                        clientId, currentLeaseToken));
            }
            currentOwner = null;
            leaseDeadlineMs = 0L;
            grantNextInQueue();
        }
    }

    private void grantTo(String clientId) {
        currentOwner = clientId;
        currentLeaseToken++;
        leaseDeadlineMs = System.currentTimeMillis() + leaseDurationMs;

        if (listener != null) {
            listener.onLog(String.format("[MUTEX] Cấp khóa GRANT -> [%s] (leaseToken=#%d, thời hạn=%ds).",
                    clientId, currentLeaseToken, leaseDurationMs / 1000));
            listener.onLockGranted(clientId, currentLeaseToken, leaseDurationMs);
        }
        notifyStateAndQueue();
    }

    private void grantNextInQueue() {
        String nextClient = waitQueue.poll();
        if (nextClient != null) {
            grantTo(nextClient);
        } else {
            notifyStateAndQueue();
        }
    }

    private int getQueuePosition(String clientId) {
        int index = 1;
        for (String id : waitQueue) {
            if (id.equals(clientId)) return index;
            index++;
        }
        return -1;
    }

    private void notifyStateAndQueue() {
        if (listener == null) return;
        boolean locked = (currentOwner != null);
        long remaining = locked ? Math.max(0L, leaseDeadlineMs - System.currentTimeMillis()) : 0L;
        listener.onStateChanged(locked, currentOwner, currentLeaseToken, remaining);
        listener.onQueueChanged(new ArrayList<>(waitQueue));
    }
}