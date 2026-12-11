package client;

import util.NetworkConfig;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.text.DecimalFormat;

/**
 * [Task 5 - Thanh] Giao diện Java Swing cho máy khách ATM:
 * - Nạp sẵn Primary & Backup Host/Port từ config.properties và cho chỉnh trực tiếp trên UI.
 * - Khóa nút giao dịch khi chưa kết nối và khi đang WANTED/HELD (chặn bấm trùng REQUEST).
 * - Validate số tiền nhập vào (> 0, hỗ trợ gõ dấu phẩy/chấm ngăn cách hàng nghìn) và validate Port 1..65535.
 * - Hỗ trợ Chaos Testing: Giả lập Treo máy, Thử Gửi RELEASE Trễ (Token cũ) sau REVOKE, và Giả lập Sập Client.
 * - Tương thích 100% chữ ký ClientNode.ClientListener (lưu lastGrantedToken ngay tại onGranted).
 */
public class ClientFrame extends JFrame implements ClientNode.ClientListener {

    private final JTextField txtPrimaryHost = new JTextField(10);
    private final JTextField txtPrimaryPort = new JTextField(4);
    private final JTextField txtBackupHost = new JTextField(10);
    private final JTextField txtBackupPort = new JTextField(4);
    private final JTextField txtClientId = new JTextField("ATM_01", 7);
    private final JButton btnConnect = new JButton("Kết Nối");
    private final JButton btnDisconnect = new JButton("Ngắt");

    // Đèn trạng thái & Số dư
    private final JLabel lblState = new JLabel("TRẠNG THÁI: CHƯA KẾT NỐI", SwingConstants.CENTER);
    private final JLabel lblBalance = new JLabel("Chưa đồng bộ");

    // Thao tác giao dịch
    private final JComboBox<String> cbAction = new JComboBox<>(new String[]{"Rút tiền (WITHDRAW)", "Nạp tiền (DEPOSIT)"});
    private final JTextField txtAmount = new JTextField("2000000", 10);
    private final JButton btnAutoTx = new JButton("Rút/Nạp Tự Động");
    private final JButton btnManualRequest = new JButton("1. Xin Khóa (REQUEST)");
    private final JButton btnManualRelease = new JButton("2. Trả Khóa (RELEASE)");

    // Chaos Testing
    private final JButton btnSimulateFreeze = new JButton("Giả Lập Treo Máy (Quá hạn Lease)");
    private final JButton btnLateRelease = new JButton("Thử Gửi RELEASE Trễ (Token cũ)");
    private final JButton btnSimulateCrash = new JButton("Giả Lập Sập Client Đột Tử");

    // Nhật ký
    private final JTextArea txtLog = new JTextArea();
    private final JButton btnClearLog = new JButton("Xóa Log");

    private ClientNode clientNode;
    private Runnable pendingAutoAction = null;
    private long lastGrantedToken = -1;
    private long lastRevokedToken = -1;
    private final NetworkConfig config;
    private final DecimalFormat moneyFormat = new DecimalFormat("#,###");

    public ClientFrame(String defaultId) {
        this.config = NetworkConfig.load();
        if (defaultId != null && !defaultId.isEmpty()) {
            txtClientId.setText(defaultId);
        }
        setTitle("MÁY KHÁCH ATM - " + txtClientId.getText().trim());
        setSize(900, 720);
        setLocationRelativeTo(null);
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        initUI();

        // Đóng socket gọn gàng khi người dùng bấm dấu X tắt cửa sổ
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                if (clientNode != null) {
                    clientNode.disconnect();
                }
            }
        });
    }

    private void initUI() {
        JPanel main = new JPanel(new BorderLayout(10, 10));
        main.setBorder(new EmptyBorder(12, 12, 12, 12));

        // 1. THANH KẾT NỐI PRIMARY + BACKUP
        JPanel connPanel = new JPanel(new GridLayout(2, 1, 4, 4));
        connPanel.setBorder(BorderFactory.createTitledBorder("Cấu hình kết nối Primary & Backup (config.properties)"));

        txtPrimaryHost.setText(config.getPrimaryHost());
        txtPrimaryPort.setText(String.valueOf(config.getPrimaryPort()));
        txtBackupHost.setText(config.getBackupHost());
        txtBackupPort.setText(String.valueOf(config.getBackupPort()));

        JPanel connRow1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        connRow1.add(new JLabel("Primary Host:"));
        connRow1.add(txtPrimaryHost);
        connRow1.add(new JLabel("Port:"));
        connRow1.add(txtPrimaryPort);
        connRow1.add(new JLabel(" | Backup Host:"));
        connRow1.add(txtBackupHost);
        connRow1.add(new JLabel("Port:"));
        connRow1.add(txtBackupPort);

        JPanel connRow2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        connRow2.add(new JLabel("Client ID:"));
        connRow2.add(txtClientId);
        connRow2.add(btnConnect);
        connRow2.add(btnDisconnect);
        btnDisconnect.setEnabled(false);

        connPanel.add(connRow1);
        connPanel.add(connRow2);

        // 2. TRẠNG THÁI & NGHIỆP VỤ
        JPanel center = new JPanel(new BorderLayout(10, 10));

        JPanel statusPanel = new JPanel(new GridLayout(2, 1, 6, 6));
        statusPanel.setBorder(BorderFactory.createTitledBorder("Trạng Thái Máy Trạm & Số Dư Tài Khoản Chung"));

        lblState.setFont(new Font("Segoe UI", Font.BOLD, 14));
        lblState.setOpaque(true);
        lblState.setBackground(Color.LIGHT_GRAY);
        lblState.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));

        JPanel balPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 15, 4));
        JLabel lblBalTitle = new JLabel("Số dư tài khoản ngân hàng:");
        lblBalTitle.setFont(new Font("Segoe UI", Font.BOLD, 14));
        lblBalance.setFont(new Font("Segoe UI", Font.BOLD, 17));
        lblBalance.setForeground(new Color(0, 102, 204));
        balPanel.add(lblBalTitle);
        balPanel.add(lblBalance);

        statusPanel.add(lblState);
        statusPanel.add(balPanel);

        JPanel txPanel = new JPanel(new GridLayout(4, 1, 8, 8));
        txPanel.setBorder(BorderFactory.createTitledBorder("Bảng Thao Tác Giao Dịch Vào Vùng Găng"));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        row1.add(new JLabel("Loại GD:"));
        row1.add(cbAction);
        row1.add(new JLabel("Số tiền (VNĐ):"));
        row1.add(txtAmount);

        JButton b1m = new JButton("1tr");
        JButton b2m = new JButton("2tr");
        JButton b5m = new JButton("5tr");
        JButton b8m = new JButton("8tr");
        b1m.addActionListener(e -> txtAmount.setText("1000000"));
        b2m.addActionListener(e -> txtAmount.setText("2000000"));
        b5m.addActionListener(e -> txtAmount.setText("5000000"));
        b8m.addActionListener(e -> txtAmount.setText("8000000"));
        row1.add(b1m);
        row1.add(b2m);
        row1.add(b5m);
        row1.add(b8m);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 4));
        btnAutoTx.setFont(new Font("Segoe UI", Font.BOLD, 13));
        btnAutoTx.setBackground(new Color(230, 245, 255));
        row2.add(btnAutoTx);
        row2.add(new JLabel("<- Tự động xin khóa, xử lý 1.5s và trả khóa (hoặc chạy Unsafe nếu Server tắt Mutex)"));

        JPanel row3 = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 4));
        row3.add(btnManualRequest);
        row3.add(btnManualRelease);

        JPanel row4 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        row4.setBorder(BorderFactory.createTitledBorder("Kịch Bản Giả Lập Lỗi (Chaos Testing)"));
        btnSimulateFreeze.setForeground(new Color(180, 0, 0));
        btnLateRelease.setForeground(new Color(150, 80, 0));
        btnSimulateCrash.setForeground(Color.RED);
        row4.add(btnSimulateFreeze);
        row4.add(btnLateRelease);
        row4.add(btnSimulateCrash);

        txPanel.add(row1);
        txPanel.add(row2);
        txPanel.add(row3);
        txPanel.add(row4);

        // Khóa toàn bộ nút giao dịch khi chưa kết nối
        setConnectedActionsEnabled(false);

        // 3. NHẬT KÝ
        JPanel logPanel = new JPanel(new BorderLayout(5, 5));
        logPanel.setBorder(BorderFactory.createTitledBorder("Nhật Ký Giao Tiếp Socket"));
        txtLog.setFont(new Font("Consolas", Font.PLAIN, 12));
        txtLog.setEditable(false);
        logPanel.add(new JScrollPane(txtLog), BorderLayout.CENTER);

        JPanel btnBar = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        btnBar.add(btnClearLog);
        logPanel.add(btnBar, BorderLayout.SOUTH);
        logPanel.setPreferredSize(new Dimension(700, 180));

        center.add(statusPanel, BorderLayout.NORTH);
        center.add(txPanel, BorderLayout.CENTER);

        main.add(connPanel, BorderLayout.NORTH);
        main.add(center, BorderLayout.CENTER);
        main.add(logPanel, BorderLayout.SOUTH);
        setContentPane(main);

        // SỰ KIỆN
        btnConnect.addActionListener(e -> connect());
        btnDisconnect.addActionListener(e -> disconnect());
        btnClearLog.addActionListener(e -> txtLog.setText(""));

        btnAutoTx.addActionListener(e -> executeAutoTransaction(false));

        btnManualRequest.addActionListener(e -> {
            if (clientNode == null || !clientNode.isConnected()) {
                JOptionPane.showMessageDialog(this, "Vui lòng kết nối tới Coordinator trước!");
                return;
            }
            long amt = parseValidAmount();
            if (amt <= 0) return;

            pendingAutoAction = null;
            String action = cbAction.getSelectedIndex() == 0 ? "WITHDRAW" : "DEPOSIT";
            clientNode.requestAccess(action, amt);
        });

        btnManualRelease.addActionListener(e -> {
            if (clientNode != null && clientNode.isConnected()) {
                long amt = parseValidAmount();
                if (amt <= 0) return;

                String action = cbAction.getSelectedIndex() == 0 ? "WITHDRAW" : "DEPOSIT";
                clientNode.releaseAccess(action, amt);
            }
        });

        btnSimulateFreeze.addActionListener(e -> {
            if (clientNode == null || !clientNode.isConnected()) {
                JOptionPane.showMessageDialog(this, "Vui lòng kết nối tới Coordinator trước!");
                return;
            }
            executeAutoTransaction(true);
        });

        btnLateRelease.addActionListener(e -> {
            if (clientNode != null && clientNode.isConnected() && lastRevokedToken > 0) {
                long amt = parseValidAmount();
                if (amt <= 0) return;

                String action = cbAction.getSelectedIndex() == 0 ? "WITHDRAW" : "DEPOSIT";
                clientNode.sendRawRelease(lastRevokedToken, action, amt);
            }
        });

        btnSimulateCrash.addActionListener(e -> {
            int confirm = JOptionPane.showConfirmDialog(this,
                    "Client này sẽ sập đột ngột (Crash)! Bạn có chắc chắn không?",
                    "Cảnh báo", JOptionPane.YES_NO_OPTION);
            if (confirm == JOptionPane.YES_OPTION) {
                System.exit(0);
            }
        });
    }

    private long parseValidAmount() {
        String raw = txtAmount.getText().trim().replace(",", "").replace(".", "");
        try {
            long amt = Long.parseLong(raw);
            if (amt <= 0) {
                JOptionPane.showMessageDialog(this,
                        "Số tiền giao dịch phải lớn hơn 0 VNĐ!",
                        "Số Tiền Không Hợp Lệ", JOptionPane.WARNING_MESSAGE);
                return -1;
            }
            return amt;
        } catch (NumberFormatException e) {
            JOptionPane.showMessageDialog(this,
                    "Số tiền phải là số nguyên hợp lệ (VD: 2000000 hoặc 2,000,000)!",
                    "Số Tiền Không Hợp Lệ", JOptionPane.WARNING_MESSAGE);
            return -1;
        }
    }

    private void connect() {
        String pHost = txtPrimaryHost.getText().trim();
        String bHost = txtBackupHost.getText().trim();
        String cid = txtClientId.getText().trim();

        if (cid.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Client ID không được để trống!", "Lỗi", JOptionPane.WARNING_MESSAGE);
            return;
        }

        int pPort, bPort;
        try {
            pPort = Integer.parseInt(txtPrimaryPort.getText().trim());
            bPort = Integer.parseInt(txtBackupPort.getText().trim());
            if (pPort < 1 || pPort > 65535 || bPort < 1 || bPort > 65535) {
                JOptionPane.showMessageDialog(this,
                        "Port Primary và Backup phải nằm trong khoảng 1 đến 65535!",
                        "Cổng Không Hợp Lệ", JOptionPane.WARNING_MESSAGE);
                return;
            }
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this,
                    "Port phải là số nguyên hợp lệ!",
                    "Cổng Không Hợp Lệ", JOptionPane.WARNING_MESSAGE);
            return;
        }

        try {
            lastGrantedToken = -1;
            lastRevokedToken = -1;
            clientNode = new ClientNode(cid, pHost, pPort, bHost, bPort, this);
            clientNode.connect();

            setConnectionInputsEnabled(false);
            setConnectedActionsEnabled(true);
            setTitle("MÁY KHÁCH ATM - " + cid + " (PRIMARY :" + pPort + ")");
        } catch (Exception ex) {
            clientNode = null;
            JOptionPane.showMessageDialog(this, "Kết nối thất bại: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void disconnect() {
        if (clientNode != null) {
            clientNode.disconnect();
            clientNode = null;
        }
        pendingAutoAction = null;
        lastGrantedToken = -1;
        lastRevokedToken = -1;
        setConnectionInputsEnabled(true);
        setConnectedActionsEnabled(false);
        lblBalance.setText("Chưa đồng bộ");
        lblState.setText("TRẠNG THÁI: ĐÃ NGẮT KẾT NỐI");
        lblState.setBackground(Color.LIGHT_GRAY);
        lblState.setForeground(Color.BLACK);
    }

    private void setConnectionInputsEnabled(boolean enabled) {
        btnConnect.setEnabled(enabled);
        btnDisconnect.setEnabled(!enabled);
        txtPrimaryHost.setEnabled(enabled);
        txtPrimaryPort.setEnabled(enabled);
        txtBackupHost.setEnabled(enabled);
        txtBackupPort.setEnabled(enabled);
        txtClientId.setEnabled(enabled);
    }

    private void setConnectedActionsEnabled(boolean connected) {
        btnAutoTx.setEnabled(connected);
        btnManualRequest.setEnabled(connected);
        btnSimulateFreeze.setEnabled(connected);
        btnManualRelease.setEnabled(false);
        btnLateRelease.setEnabled(false);
        btnLateRelease.setText("Thử Gửi RELEASE Trễ (Token cũ)");
    }

    private void setActionButtonsForState(ClientNode.State st) {
        if (clientNode == null || !clientNode.isConnected()) {
            setConnectedActionsEnabled(false);
            return;
        }
        boolean busy = (st == ClientNode.State.WANTED || st == ClientNode.State.HELD);
        btnAutoTx.setEnabled(!busy);
        btnManualRequest.setEnabled(!busy);
        btnSimulateFreeze.setEnabled(!busy);
        btnManualRelease.setEnabled(st == ClientNode.State.HELD);
    }

    private void executeAutoTransaction(boolean simulateFreeze) {
        if (clientNode == null || !clientNode.isConnected()) {
            JOptionPane.showMessageDialog(this, "Vui lòng kết nối tới Coordinator trước!");
            return;
        }

        long amt = parseValidAmount();
        if (amt <= 0) return;

        String action = cbAction.getSelectedIndex() == 0 ? "WITHDRAW" : "DEPOSIT";

        pendingAutoAction = () -> {
            if (simulateFreeze) {
                onLog(">>> [GIẢ LẬP TREO MÁY]: Đã nhận GRANT nhưng CỐ TÌNH KHÔNG gửi RELEASE. Chờ Server REVOKE!");
                return;
            }
            new Thread(() -> {
                try {
                    onLog("Đang thao tác trong vùng găng (1.5s)...");
                    Thread.sleep(1500);
                    if (clientNode != null && clientNode.getState() == ClientNode.State.HELD) {
                        clientNode.releaseAccess(action, amt);
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "AutoTx-Worker").start();
        };

        boolean sent = clientNode.requestAccess(action, amt);
        if (!sent) {
            pendingAutoAction = null;
        }
    }

    @Override
    public void onStateChanged(ClientNode.State newState) {
        SwingUtilities.invokeLater(() -> {
            setActionButtonsForState(newState);
            if (newState == ClientNode.State.RELEASED) {
                lblState.setText("TRẠNG THÁI: RELEASED (Rảnh ngoài vùng găng)");
                lblState.setBackground(new Color(230, 230, 230));
                lblState.setForeground(Color.DARK_GRAY);
            } else if (newState == ClientNode.State.WANTED) {
                lblState.setText("TRẠNG THÁI: WANTED (Đang chờ cấp khóa FIFO / xử lý...)");
                lblState.setBackground(new Color(255, 243, 205));
                lblState.setForeground(new Color(133, 100, 4));
            } else if (newState == ClientNode.State.HELD) {
                lblState.setText("TRẠNG THÁI: HELD (ĐANG GIỮ KHÓA - Trong vùng găng)");
                lblState.setBackground(new Color(212, 237, 218));
                lblState.setForeground(new Color(21, 87, 36));
            }
        });
    }

    @Override
    public void onGranted(long leaseToken, long leaseDurationMs, long currentBalance) {
        SwingUtilities.invokeLater(() -> {
            lastGrantedToken = leaseToken;
            lblBalance.setText(moneyFormat.format(currentBalance) + " VNĐ");
            lblState.setText(String.format("TRẠNG THÁI: HELD (Giữ khóa token=#%d | Hạn %ds)",
                    leaseToken, leaseDurationMs / 1000));
            if (pendingAutoAction != null) {
                Runnable action = pendingAutoAction;
                pendingAutoAction = null;
                action.run();
            }
        });
    }

    @Override
    public void onWait(int queuePosition, String currentLockOwner) {
        SwingUtilities.invokeLater(() -> lblState.setText(
                String.format("TRẠNG THÁI: WANTED (Hàng đợi FIFO vị trí #%d | Chủ khóa: %s)",
                        queuePosition, currentLockOwner)));
    }

    @Override
    public void onRevoked(String reason) {
        SwingUtilities.invokeLater(() -> {
            pendingAutoAction = null;
            if (lastGrantedToken > 0) {
                lastRevokedToken = lastGrantedToken;
                btnLateRelease.setEnabled(true);
                btnLateRelease.setText("Thử Gửi RELEASE Trễ (Token #" + lastRevokedToken + ")");
            }
            JOptionPane.showMessageDialog(this,
                    "Khóa" + (lastRevokedToken > 0 ? " (token=#" + lastRevokedToken + ")" : "")
                            + " đã bị Coordinator cưỡng chế thu hồi: " + reason
                            + "\nBạn có thể bấm nút [Thử Gửi RELEASE Trễ] để kiểm chứng Server từ chối gói trễ!",
                    "Thu Hồi Khóa (REVOKE)", JOptionPane.WARNING_MESSAGE);
        });
    }

    @Override
    public void onTxResult(boolean success, String message, long newBalance) {
        SwingUtilities.invokeLater(() -> {
            pendingAutoAction = null;
            lblBalance.setText(moneyFormat.format(newBalance) + " VNĐ");
            if (!success) {
                JOptionPane.showMessageDialog(this, message, "Giao Dịch Bị Từ Chối", JOptionPane.WARNING_MESSAGE);
            }
        });
    }

    @Override
    public void onError(String errorMessage) {
        SwingUtilities.invokeLater(() ->
                JOptionPane.showMessageDialog(this, errorMessage, "Lỗi Từ Server", JOptionPane.ERROR_MESSAGE));
    }

    @Override
    public void onBalanceSynced(long balance) {
        SwingUtilities.invokeLater(() -> lblBalance.setText(moneyFormat.format(balance) + " VNĐ"));
    }

    @Override
    public void onFailoverStarted(String backupHost, int backupPort) {
        SwingUtilities.invokeLater(() -> {
            pendingAutoAction = null;
            lastGrantedToken = -1;
            lastRevokedToken = -1;
            setConnectedActionsEnabled(false);
            lblState.setText("PRIMARY SẬP! Đang tự động retry nối Backup [" + backupHost + ":" + backupPort + "]...");
            lblState.setBackground(new Color(255, 220, 180));
            lblState.setForeground(new Color(150, 60, 0));
        });
    }

    @Override
    public void onFailoverSucceeded(String host, int port) {
        SwingUtilities.invokeLater(() -> {
            setConnectedActionsEnabled(true);
            boolean onBackup = (clientNode != null && clientNode.isUsingBackup());
            if (onBackup) {
                setTitle("MÁY KHÁCH ATM - " + txtClientId.getText().trim() + " (BACKUP MASTER :" + port + ")");
                lblState.setText("AUTO-FAILOVER THÀNH CÔNG! Đã nối Backup Master [" + host + ":" + port + "]");
            } else {
                setTitle("MÁY KHÁCH ATM - " + txtClientId.getText().trim() + " (PRIMARY :" + port + ")");
                lblState.setText("ĐÃ KẾT NỐI LẠI PRIMARY! [" + host + ":" + port + "]");
            }
            lblState.setBackground(new Color(212, 237, 218));
            lblState.setForeground(new Color(21, 87, 36));
        });
    }

    @Override
    public void onLog(String logMessage) {
        SwingUtilities.invokeLater(() -> {
            txtLog.append(logMessage + "\n");
            txtLog.setCaretPosition(txtLog.getDocument().getLength());
        });
    }

    @Override
    public void onDisconnected() {
        SwingUtilities.invokeLater(() -> {
            clientNode = null;
            pendingAutoAction = null;
            lastGrantedToken = -1;
            lastRevokedToken = -1;
            setConnectionInputsEnabled(true);
            setConnectedActionsEnabled(false);
            lblBalance.setText("Chưa đồng bộ");
            lblState.setText("TRẠNG THÁI: MẤT KẾT NỐI");
            lblState.setBackground(Color.LIGHT_GRAY);
            lblState.setForeground(Color.BLACK);
        });
    }

    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        String id = args.length > 0 ? args[0] : "ATM_01";
        SwingUtilities.invokeLater(() -> new ClientFrame(id).setVisible(true));
    }
}
