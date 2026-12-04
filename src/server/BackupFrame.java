package server;

import util.NetworkConfig;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.text.DecimalFormat;
import java.util.List;

/**
 * THÀNH VIÊN 3 PHỤ TRÁCH GIAO DIỆN BACKUP COORDINATOR (BackupCoordinator.jar):
 * Chạy độc lập trên Laptop 2 (hoặc chạy cùng máy với Primary) để demo kịch bản Failover chống SPOF.
 * Sau khi thăng cấp lên Master (:8889), tự mở khóa điều khiển Lease Time & Reset 10 triệu.
 */
public class BackupFrame extends JFrame implements BackupCoordinator.BackupListener {

    private final JComboBox<String> cbLocalIp = new JComboBox<>();
    private final JTextField txtPrimaryHost = new JTextField(12);
    private final JTextField txtPrimaryPort = new JTextField(5);
    private final JTextField txtBackupPort = new JTextField(5);
    private final JButton btnStart = new JButton("Khởi Động Standby");
    private final JButton btnStop = new JButton("Dừng Backup");

    private final JLabel lblRole = new JLabel("TRẠNG THÁI: CHƯA KHỞI ĐỘNG", SwingConstants.CENTER);
    private final JLabel lblMutexState = new JLabel("Khóa vùng găng: Chờ thăng cấp Master...");
    private final JLabel lblBalance = new JLabel("10,000,000 VNĐ");
    private final JSpinner spLeaseSeconds = new JSpinner(new SpinnerNumberModel(5, 2, 120, 1));
    private final JButton btnResetBalance = new JButton("Đặt Lại 10 Triệu (Sync All)");

    private final DefaultListModel<String> queueModel = new DefaultListModel<>();
    private final JList<String> listQueue = new JList<>(queueModel);
    private final JTextArea txtLog = new JTextArea();

    private BackupCoordinator backupCoordinator;
    private final NetworkConfig config;
    private final DecimalFormat moneyFormat = new DecimalFormat("#,###");

    public BackupFrame() {
        this.config = NetworkConfig.load();
        setTitle("BACKUP COORDINATOR (HOT-STANDBY) - CHỐNG SINGLE POINT OF FAILURE");
        setSize(940, 660);
        setLocationRelativeTo(null);
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        initUI();
    }

    private void initUI() {
        JPanel main = new JPanel(new BorderLayout(10, 10));
        main.setBorder(new EmptyBorder(12, 12, 12, 12));

        JPanel top = new JPanel(new GridLayout(2, 1, 6, 6));
        top.setBorder(BorderFactory.createTitledBorder("Cấu hình Hot-Standby (Đọc mặc định từ config.properties)"));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        row1.add(new JLabel("IP LAN máy Backup này:"));
        for (String ipItem : NetworkConfig.getRealLanIps()) {
            cbLocalIp.addItem(ipItem);
        }
        row1.add(cbLocalIp);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        txtPrimaryHost.setText(config.getPrimaryHost());
        txtPrimaryPort.setText(String.valueOf(config.getPrimaryPort()));
        txtBackupPort.setText(String.valueOf(config.getBackupPort()));

        row2.add(new JLabel("Primary Host:"));
        row2.add(txtPrimaryHost);
        row2.add(new JLabel("Primary Port:"));
        row2.add(txtPrimaryPort);
        row2.add(new JLabel(" | Cổng mở khi lên Master:"));
        row2.add(txtBackupPort);
        row2.add(btnStart);
        row2.add(btnStop);
        btnStop.setEnabled(false);

        top.add(row1);
        top.add(row2);

        JPanel statusPanel = new JPanel(new GridLayout(3, 1, 6, 6));
        statusPanel.setBorder(BorderFactory.createTitledBorder("Trạng Thái Đồng Bộ & Quyền Điều Phối"));

        lblRole.setFont(new Font("Segoe UI", Font.BOLD, 15));
        lblRole.setOpaque(true);
        lblRole.setBackground(Color.LIGHT_GRAY);
        lblRole.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 10));

        JPanel balRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 4));
        JLabel balTitle = new JLabel("Số dư đồng bộ từ Primary:");
        balTitle.setFont(new Font("Segoe UI", Font.BOLD, 14));
        lblBalance.setFont(new Font("Segoe UI", Font.BOLD, 17));
        lblBalance.setForeground(new Color(0, 102, 204));
        spLeaseSeconds.setValue(config.getDefaultLeaseSeconds());
        spLeaseSeconds.setEnabled(false);
        btnResetBalance.setEnabled(false);
        balRow.add(balTitle);
        balRow.add(lblBalance);
        balRow.add(new JLabel(" | Lease (giây):"));
        balRow.add(spLeaseSeconds);
        balRow.add(btnResetBalance);

        JPanel mutexRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 4));
        lblMutexState.setFont(new Font("Segoe UI", Font.BOLD, 13));
        mutexRow.add(lblMutexState);

        statusPanel.add(lblRole);
        statusPanel.add(balRow);
        statusPanel.add(mutexRow);

        JPanel queuePanel = new JPanel(new BorderLayout(5, 5));
        queuePanel.setBorder(BorderFactory.createTitledBorder("Hàng Đợi FIFO (Khi lên Master)"));
        listQueue.setFont(new Font("Consolas", Font.PLAIN, 13));
        queueModel.addElement("(Chế độ Standby)");
        queuePanel.add(new JScrollPane(listQueue), BorderLayout.CENTER);

        JPanel logPanel = new JPanel(new BorderLayout(5, 5));
        logPanel.setBorder(BorderFactory.createTitledBorder("Nhật Ký Đồng Bộ & Failover"));
        txtLog.setEditable(false);
        txtLog.setFont(new Font("Consolas", Font.PLAIN, 12));
        logPanel.add(new JScrollPane(txtLog), BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, queuePanel, logPanel);
        split.setDividerLocation(280);

        JPanel center = new JPanel(new BorderLayout(10, 10));
        center.add(statusPanel, BorderLayout.NORTH);
        center.add(split, BorderLayout.CENTER);

        main.add(top, BorderLayout.NORTH);
        main.add(center, BorderLayout.CENTER);
        setContentPane(main);

        btnStart.addActionListener(e -> startStandby());
        btnStop.addActionListener(e -> stopStandby());

        spLeaseSeconds.addChangeListener(e -> {
            if (backupCoordinator != null && backupCoordinator.isMaster()) {
                backupCoordinator.setMasterLeaseSeconds((Integer) spLeaseSeconds.getValue());
            }
        });

        btnResetBalance.addActionListener(e -> {
            if (backupCoordinator != null && backupCoordinator.isMaster()) {
                backupCoordinator.resetMasterBalance(BankAccountService.DEFAULT_BALANCE);
            }
        });
    }

    private void startStandby() {
        try {
            String pHost = txtPrimaryHost.getText().trim();
            int pPort = Integer.parseInt(txtPrimaryPort.getText().trim());
            int bPort = Integer.parseInt(txtBackupPort.getText().trim());
            long leaseMs = ((Integer) spLeaseSeconds.getValue()) * 1000L;

            backupCoordinator = new BackupCoordinator(pHost, pPort, bPort, leaseMs, this);
            backupCoordinator.startStandby();

            btnStart.setEnabled(false);
            btnStop.setEnabled(true);
            txtPrimaryHost.setEnabled(false);
            txtPrimaryPort.setEnabled(false);
            txtBackupPort.setEnabled(false);

            lblRole.setText("HOT-STANDBY: Đang kết nối giám sát Primary [" + pHost + ":" + pPort + "]...");
            lblRole.setBackground(new Color(255, 243, 205));
            lblRole.setForeground(new Color(133, 100, 4));
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Lỗi cấu hình: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void stopStandby() {
        if (backupCoordinator != null) {
            backupCoordinator.stopBackup();
            backupCoordinator = null;
        }
        btnStart.setEnabled(true);
        btnStop.setEnabled(false);
        txtPrimaryHost.setEnabled(true);
        txtPrimaryPort.setEnabled(true);
        txtBackupPort.setEnabled(true);
        spLeaseSeconds.setEnabled(false);
        btnResetBalance.setEnabled(false);
        lblRole.setText("TRẠNG THÁI: ĐÃ DỪNG");
        lblRole.setBackground(Color.LIGHT_GRAY);
        lblRole.setForeground(Color.BLACK);
    }

    @Override
    public void onBackupLog(String message) {
        SwingUtilities.invokeLater(() -> {
            txtLog.append(message + "\n");
            txtLog.setCaretPosition(txtLog.getDocument().getLength());
        });
    }

    @Override
    public void onBalanceSynced(long balance) {
        SwingUtilities.invokeLater(() -> lblBalance.setText(moneyFormat.format(balance) + " VNĐ"));
    }

    @Override
    public void onStandbyConnected(String primaryAddress) {
        SwingUtilities.invokeLater(() -> {
            lblRole.setText("HOT-STANDBY: Đã kết nối & đồng bộ từ Primary [" + primaryAddress + "]");
            lblRole.setBackground(new Color(255, 243, 205));
            lblRole.setForeground(new Color(133, 100, 4));
        });
    }

    @Override
    public void onPromotedToMaster(int masterPort, long preservedBalance) {
        SwingUtilities.invokeLater(() -> {
            lblRole.setText("PROMOTED MASTER: Đang phục vụ trên cổng " + masterPort + " (Failover thành công!)");
            lblRole.setBackground(new Color(212, 237, 218));
            lblRole.setForeground(new Color(21, 87, 36));
            lblBalance.setText(moneyFormat.format(preservedBalance) + " VNĐ");
            lblMutexState.setText("Khóa vùng găng: RẢNH (FREE - Reset sạch sau Failover)");
            spLeaseSeconds.setEnabled(true);
            btnResetBalance.setEnabled(true);
            setTitle("BACKUP COORDINATOR [MASTER MỚI - PORT " + masterPort + "]");
        });
    }

    @Override
    public void onMasterMutexStateChanged(boolean isLocked, String owner, long leaseToken, long remainingMs) {
        SwingUtilities.invokeLater(() -> {
            if (!isLocked) {
                lblMutexState.setText("Khóa vùng găng: RẢNH (FREE)");
                lblMutexState.setForeground(new Color(0, 128, 0));
            } else {
                lblMutexState.setText(String.format("Khóa vùng găng: BẬN bởi [%s] | token=#%d | Còn: %.1fs",
                        owner, leaseToken, remainingMs / 1000.0));
                lblMutexState.setForeground(new Color(180, 0, 0));
            }
        });
    }

    @Override
    public void onMasterQueueChanged(List<String> queue) {
        SwingUtilities.invokeLater(() -> {
            queueModel.clear();
            if (queue.isEmpty()) {
                queueModel.addElement("(Hàng đợi rỗng)");
            } else {
                for (int i = 0; i < queue.size(); i++) {
                    queueModel.addElement("Vị trí " + (i + 1) + ": [ " + queue.get(i) + " ]");
                }
            }
        });
    }

    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        SwingUtilities.invokeLater(() -> new BackupFrame().setVisible(true));
    }
}
