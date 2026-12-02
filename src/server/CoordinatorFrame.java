package server;

import util.NetworkConfig;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.text.DecimalFormat;
import java.util.List;

/**
 * [Task 5 - Thanh] Giao diện Java Swing cho Primary Coordinator Server:
 * - Hiển thị ComboBox IP LAN thật (đã lọc bỏ card ảo VMware/VirtualBox/vEthernet/VPN) kèm nút Copy IP & Làm mới IP.
 * - Cho phép chỉnh thời hạn Lease động (5s mặc định, tăng 30s khi demo thủ công).
 * - Có công tắc Bật/Tắt Mutex (Safe Mode / Unsafe Mode) để demo trực tiếp Race Condition.
 * - Hiển thị trạng thái Backup Standby, hàng đợi FIFO, số dư và nút Reset 10 triệu đồng bộ toàn hệ thống.
 * - Mọi cập nhật giao diện từ luồng mạng đều đẩy qua SwingUtilities.invokeLater() (chuẩn EDT).
 */
public class CoordinatorFrame extends JFrame implements CoordinatorServer.ServerListener {

    private final JComboBox<String> cbLanIps = new JComboBox<>();
    private final JButton btnRefreshIp = new JButton("Làm Mới IP");
    private final JButton btnCopyIp = new JButton("Copy IP");
    private final JTextField txtPort = new JTextField(5);
    private final JButton btnStart = new JButton("Khởi Động Server");
    private final JButton btnStop = new JButton("Dừng Server");

    // Điều khiển Demo: Lease động & Công tắc Mutex
    private final JSpinner spLeaseSeconds = new JSpinner(new SpinnerNumberModel(5, 2, 120, 1));
    private final JToggleButton tglMutex = new JToggleButton("MUTEX: ĐANG BẬT (Safe Mode)", true);
    private final JLabel lblBackupStatus = new JLabel("Backup Standby: 0 kết nối");

    // Trạng thái Mutex & Số dư
    private final JLabel lblMutexState = new JLabel("TRẠNG THÁI: CHƯA KHỞI ĐỘNG");
    private final JLabel lblBalance = new JLabel("10,000,000 VNĐ");
    private final JButton btnResetBalance = new JButton("Đặt Lại 10 Triệu (Sync All)");

    // Hàng đợi FIFO & Log
    private final DefaultListModel<String> queueListModel = new DefaultListModel<>();
    private final JList<String> listQueue = new JList<>(queueListModel);
    private final JTextArea txtLog = new JTextArea();
    private final JButton btnClearLog = new JButton("Xóa Nhật Ký");

    private CoordinatorServer server;
    private final NetworkConfig config;
    private final DecimalFormat moneyFormat = new DecimalFormat("#,###");

    public CoordinatorFrame() {
        this.config = NetworkConfig.load();
        setTitle("PRIMARY COORDINATOR SERVER - LOẠI TRỪ TƯƠNG HỖ TẬP TRUNG (v2)");
        setSize(1060, 720);
        setLocationRelativeTo(null);
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        initUI();

        // Đóng ServerSocket sạch sẽ khi bấm nút X tắt cửa sổ
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                stopServer();
            }
        });
    }

    private void initUI() {
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(12, 12, 12, 12));

        // 1. THANH CẤU HÌNH MẠNG & DEMO (TOP)
        JPanel topPanel = new JPanel(new GridLayout(2, 1, 6, 6));
        topPanel.setBorder(BorderFactory.createTitledBorder("Cấu hình Server (Bind 0.0.0.0) & Điều khiển Demo"));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        row1.add(new JLabel("IP LAN thật (đã lọc VMware/ảo):"));
        reloadLanIps();
        row1.add(cbLanIps);
        row1.add(btnRefreshIp);
        row1.add(btnCopyIp);
        row1.add(new JLabel(" | Cổng:"));
        txtPort.setText(String.valueOf(config.getPrimaryPort()));
        row1.add(txtPort);
        row1.add(btnStart);
        row1.add(btnStop);
        btnStop.setEnabled(false);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 4));
        spLeaseSeconds.setValue(config.getDefaultLeaseSeconds());
        row2.add(new JLabel("Thời hạn Lease (giây):"));
        row2.add(spLeaseSeconds);
        row2.add(new JLabel("(Mặc định 5s, chỉnh 30s khi demo tay)  | "));

        styleMutexToggle(true);
        row2.add(tglMutex);

        lblBackupStatus.setFont(new Font("Segoe UI", Font.BOLD, 12));
        lblBackupStatus.setForeground(new Color(120, 80, 0));
        row2.add(new JLabel(" | "));
        row2.add(lblBackupStatus);

        topPanel.add(row1);
        topPanel.add(row2);

        // 2. TRẠNG THÁI VÙNG GĂNG (CENTER-TOP)
        JPanel centerPanel = new JPanel(new BorderLayout(10, 10));
        JPanel statusPanel = new JPanel(new GridLayout(2, 1, 8, 8));
        statusPanel.setBorder(BorderFactory.createTitledBorder("Quản Lý Vùng Găng (Critical Section: account_data.txt trên Server)"));

        JPanel mutexPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 4));
        lblMutexState.setFont(new Font("Segoe UI", Font.BOLD, 15));
        lblMutexState.setOpaque(true);
        lblMutexState.setBackground(Color.LIGHT_GRAY);
        lblMutexState.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Color.GRAY, 1),
                BorderFactory.createEmptyBorder(6, 12, 6, 12)));
        mutexPanel.add(lblMutexState);

        JPanel balancePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 4));
        JLabel lblBalTitle = new JLabel("Số dư tài khoản chung:");
        lblBalTitle.setFont(new Font("Segoe UI", Font.BOLD, 14));
        lblBalance.setFont(new Font("Segoe UI", Font.BOLD, 18));
        lblBalance.setForeground(new Color(0, 102, 204));
        btnResetBalance.setEnabled(false); // Chỉ bật khi Server đang chạy
        balancePanel.add(lblBalTitle);
        balancePanel.add(lblBalance);
        balancePanel.add(btnResetBalance);

        statusPanel.add(mutexPanel);
        statusPanel.add(balancePanel);

        // 3. HÀNG ĐỢI FIFO & LOG
        JPanel queuePanel = new JPanel(new BorderLayout(5, 5));
        queuePanel.setBorder(BorderFactory.createTitledBorder("Hàng Đợi Yêu Cầu Chờ Cấp Khóa (FIFO Queue)"));
        listQueue.setFont(new Font("Consolas", Font.PLAIN, 14));
        queueListModel.addElement("(Hàng đợi rỗng)");
        queuePanel.add(new JScrollPane(listQueue), BorderLayout.CENTER);

        JPanel logPanel = new JPanel(new BorderLayout(5, 5));
        logPanel.setBorder(BorderFactory.createTitledBorder("Nhật Ký Bản Tin Mạng Socket Thời Gian Thực"));
        txtLog.setEditable(false);
        txtLog.setFont(new Font("Consolas", Font.PLAIN, 12));
        txtLog.setBackground(new Color(245, 247, 250));
        logPanel.add(new JScrollPane(txtLog), BorderLayout.CENTER);

        JPanel logBtnBar = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        logBtnBar.add(btnClearLog);
        logPanel.add(logBtnBar, BorderLayout.SOUTH);

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, queuePanel, logPanel);
        splitPane.setDividerLocation(330);

        centerPanel.add(statusPanel, BorderLayout.NORTH);
        centerPanel.add(splitPane, BorderLayout.CENTER);

        mainPanel.add(topPanel, BorderLayout.NORTH);
        mainPanel.add(centerPanel, BorderLayout.CENTER);
        setContentPane(mainPanel);

        // SỰ KIỆN
        btnRefreshIp.addActionListener(e -> {
            reloadLanIps();
            onLog("[UI] Đã làm mới danh sách IP LAN/Hotspot.");
        });

        btnCopyIp.addActionListener(e -> {
            String selected = (String) cbLanIps.getSelectedItem();
            String ip = NetworkConfig.extractIpFromComboItem(selected);
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(ip), null);
            onLog("[UI] Đã copy IP LAN: " + ip);
        });

        btnStart.addActionListener(e -> startServer());
        btnStop.addActionListener(e -> stopServer());
        btnClearLog.addActionListener(e -> txtLog.setText(""));

        spLeaseSeconds.addChangeListener(e -> {
            if (server != null) {
                int sec = (Integer) spLeaseSeconds.getValue();
                server.setLeaseSeconds(sec);
            }
        });

        tglMutex.addActionListener(e -> {
            boolean enabled = tglMutex.isSelected();
            styleMutexToggle(enabled);
            if (server != null) {
                server.setMutexEnabled(enabled);
            }
        });

        btnResetBalance.addActionListener(e -> {
            if (server != null) {
                server.resetBalance(BankAccountService.DEFAULT_BALANCE);
            }
        });
    }

    private void reloadLanIps() {
        cbLanIps.removeAllItems();
        for (String ip : NetworkConfig.getRealLanIps()) {
            cbLanIps.addItem(ip);
        }
    }

    private void styleMutexToggle(boolean enabled) {
        tglMutex.setFont(new Font("Segoe UI", Font.BOLD, 12));
        if (enabled) {
            tglMutex.setText("MUTEX: ĐANG BẬT (Safe Mode)");
            tglMutex.setBackground(new Color(212, 237, 218));
            tglMutex.setForeground(new Color(21, 87, 36));
        } else {
            tglMutex.setText("MUTEX: ĐANG TẮT (Unsafe — Demo lỗi!)");
            tglMutex.setBackground(new Color(248, 215, 218));
            tglMutex.setForeground(new Color(155, 28, 28));
        }
    }

    private void startServer() {
        int port;
        try {
            port = Integer.parseInt(txtPort.getText().trim());
            if (port < 1 || port > 65535) {
                JOptionPane.showMessageDialog(this,
                        "Cổng mạng (Port) phải nằm trong khoảng 1 đến 65535!",
                        "Cổng Không Hợp Lệ", JOptionPane.WARNING_MESSAGE);
                return;
            }
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this,
                    "Cổng mạng (Port) phải là số nguyên hợp lệ!",
                    "Cổng Không Hợp Lệ", JOptionPane.WARNING_MESSAGE);
            return;
        }

        try {
            int leaseSec = (Integer) spLeaseSeconds.getValue();
            server = new CoordinatorServer(port, leaseSec * 1000L, this);
            server.setMutexEnabled(tglMutex.isSelected());
            server.startServer();

            btnStart.setEnabled(false);
            btnStop.setEnabled(true);
            btnResetBalance.setEnabled(true);
            txtPort.setEnabled(false);
        } catch (Exception ex) {
            server = null;
            JOptionPane.showMessageDialog(this,
                    "Không thể khởi động Server: " + ex.getMessage(),
                    "Lỗi", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void stopServer() {
        if (server != null) {
            server.stopServer();
            server = null;
        }
        btnStart.setEnabled(true);
        btnStop.setEnabled(false);
        btnResetBalance.setEnabled(false);
        txtPort.setEnabled(true);

        lblMutexState.setText("TRẠNG THÁI: ĐÃ DỪNG");
        lblMutexState.setBackground(Color.LIGHT_GRAY);
        lblMutexState.setForeground(Color.BLACK);

        lblBackupStatus.setText("Backup Standby: 0 kết nối");
        lblBackupStatus.setForeground(new Color(150, 80, 0));

        queueListModel.clear();
        queueListModel.addElement("(Hàng đợi rỗng)");
    }

    @Override
    public void onLog(String message) {
        SwingUtilities.invokeLater(() -> {
            txtLog.append(message + "\n");
            txtLog.setCaretPosition(txtLog.getDocument().getLength());
        });
    }

    @Override
    public void onMutexStateChanged(boolean isLocked, String lockOwner, long leaseToken, long leaseRemainingMs) {
        SwingUtilities.invokeLater(() -> {
            if (!isLocked) {
                lblMutexState.setText("TRẠNG THÁI TÀI NGUYÊN: RẢNH (FREE) - Khóa sẵn sàng");
                lblMutexState.setBackground(new Color(220, 245, 220));
                lblMutexState.setForeground(new Color(0, 128, 0));
            } else {
                double sec = leaseRemainingMs / 1000.0;
                lblMutexState.setText(String.format("TRẠNG THÁI: BẬN (BUSY) - [%s] | leaseToken=#%d | Lease còn: %.1fs",
                        lockOwner, leaseToken, sec));
                lblMutexState.setBackground(new Color(255, 230, 230));
                lblMutexState.setForeground(new Color(180, 0, 0));
            }
        });
    }

    @Override
    public void onQueueChanged(List<String> waitingQueue) {
        SwingUtilities.invokeLater(() -> {
            queueListModel.clear();
            if (waitingQueue.isEmpty()) {
                queueListModel.addElement("(Hàng đợi rỗng)");
            } else {
                for (int i = 0; i < waitingQueue.size(); i++) {
                    queueListModel.addElement(String.format("Vị trí %d: [ %s ]", (i + 1), waitingQueue.get(i)));
                }
            }
        });
    }

    @Override
    public void onBalanceChanged(long newBalance) {
        SwingUtilities.invokeLater(() -> lblBalance.setText(moneyFormat.format(newBalance) + " VNĐ"));
    }

    @Override
    public void onBackupCountChanged(int backupCount) {
        SwingUtilities.invokeLater(() -> {
            lblBackupStatus.setText("Backup Standby: " + backupCount + " kết nối");
            lblBackupStatus.setForeground(backupCount > 0 ? new Color(21, 87, 36) : new Color(150, 80, 0));
        });
    }

    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        SwingUtilities.invokeLater(() -> new CoordinatorFrame().setVisible(true));
    }
}
