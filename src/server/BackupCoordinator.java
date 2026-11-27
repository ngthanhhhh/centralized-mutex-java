package server;

/**
 * [Task 3 - Phi] Máy chủ dự phòng Hot-Standby chống Single Point of Failure (SPOF)
 * - Chủ động kết nối Primary (:8888) nhận SYNC_STATE và lưu bền vững backup_account_data.txt
 * - Tự động Failover mở cổng 8889 (Clean Lock Reset: giữ số dư, reset lock = FREE, queue = [])
 */
public class BackupCoordinator {
    // TODO [Task 3 - Phi]: Hiện thực BackupListener, standbyLoop(), persistReplicaBalance(), triggerFailover()
}
