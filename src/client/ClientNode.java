package client;

/**
 * [Task 4 - Ka & Task 3 - Phi] Lõi máy khách phân tán TCP Client
 * - [Task 4 - Ka]: Kết nối TCP, Heartbeat 2s, máy trạng thái RELEASED/WANTED/HELD, REQUEST/RELEASE/sendRawRelease
 * - [Task 3 - Phi]: Logic Auto-Failover retry sang Backup (500ms x 20 lần = 10s) khi Primary sập
 */
public class ClientNode {
    // TODO [Task 4 - Ka]: Hiện thực State, ClientListener, connect(), requestAccess(), releaseAccess(), sendRawRelease()
    // TODO [Task 3 - Phi]: Hiện thực vòng lặp Auto-Failover trong handleConnectionLost()
}
