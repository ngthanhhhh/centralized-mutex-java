package server;

/**
 * [Task 2 - Quỳnh] Lõi giải thuật Loại trừ tương hỗ tập trung
 * - Hàng đợi FIFO (ConcurrentLinkedQueue), Lease Checker 250ms, leaseToken (epoch)
 * - Chặn trùng REQUEST, chặn RELEASE trễ, tự động dọn FIFO khi Client ngắt kết nối
 */
public class MutexLockManager {
    // TODO [Task 2 - Quỳnh]: Hiện thực MutexListener, requestLock(), releaseLock(), checkLeaseTimeout(), handleClientDisconnect()
}
