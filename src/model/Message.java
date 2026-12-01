package model;

import java.util.HashMap;
import java.util.Map;

/**
 * [Task 1 - Hoàng] Giao thức bản tin TCP phẳng (13 OpCodes)
 * Đại diện cho thông điệp trao đổi qua TCP Socket giữa Coordinator, Backup và Client.
 * Định dạng văn bản phẳng: type=<OPCODE>;senderId=<ID>;key1=val1;key2=val2\n
 */
public class Message {
    // Các loại thông điệp (OpCodes) chuẩn Spec v2
    public static final String REGISTER = "REGISTER";                 // Client đăng ký ID với Coordinator
    public static final String REGISTER_BACKUP = "REGISTER_BACKUP";   // Backup chủ động kết nối Primary nhận đồng bộ
    public static final String REQUEST = "REQUEST";                   // Client xin vào vùng găng (Critical Section)
    public static final String WAIT = "WAIT";                         // Coordinator báo Client đợi trong hàng đợi FIFO
    public static final String GRANT = "GRANT";                       // Coordinator cấp khóa kèm leaseToken & leaseMs
    public static final String RELEASE = "RELEASE";                   // Client trả khóa kèm leaseToken & thông tin giao dịch
    public static final String REVOKE = "REVOKE";                     // Coordinator cưỡng chế thu hồi khóa do quá hạn Lease
    public static final String UNSAFE_TX = "UNSAFE_TX";               // Giao dịch bỏ qua Mutex (demo Race Condition)
    public static final String TX_RESULT = "TX_RESULT";               // Server trả kết quả giao dịch (thành công / từ chối)
    public static final String SYNC_BALANCE = "SYNC_BALANCE";         // Server đồng bộ số dư mới nhất tới tất cả ATM
    public static final String SYNC_STATE = "SYNC_STATE";             // Primary đẩy số dư mới nhất sang Backup
    public static final String HEARTBEAT = "HEARTBEAT";               // Nhịp tim định kỳ (2s/lần)
    public static final String ERROR = "ERROR";                       // Thông báo lỗi (trùng Client ID, RELEASE trễ, v.v.)

    private String type;
    private String senderId;
    private final Map<String, String> data = new HashMap<>();

    public Message(String type, String senderId) {
        this.type = sanitize(type);
        this.senderId = sanitize(senderId);
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = sanitize(type);
    }

    public String getSenderId() {
        return senderId;
    }

    public void setSenderId(String senderId) {
        this.senderId = sanitize(senderId);
    }

    public Message put(String key, String value) {
        if (key != null && value != null) {
            data.put(sanitize(key), sanitize(value));
        }
        return this;
    }

    public String get(String key) {
        return data.get(key);
    }

    public long getLong(String key, long defaultValue) {
        String val = data.get(key);
        if (val == null) return defaultValue;
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public int getInt(String key, int defaultValue) {
        String val = data.get(key);
        if (val == null) return defaultValue;
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        String val = data.get(key);
        if (val == null) return defaultValue;
        return Boolean.parseBoolean(val);
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace(";", ",").replace("\n", " ").replace("\r", " ").trim();
    }

    /**
     * Chuyển đổi đối tượng Message thành chuỗi để gửi qua Socket.
     */
    public String serialize() {
        StringBuilder sb = new StringBuilder();
        sb.append("type=").append(type).append(";");
        sb.append("senderId=").append(senderId == null ? "" : senderId);
        for (Map.Entry<String, String> entry : data.entrySet()) {
            sb.append(";").append(entry.getKey()).append("=").append(entry.getValue());
        }
        return sb.toString();
    }

    /**
     * Chuyển chuỗi nhận từ Socket thành đối tượng Message.
     */
    public static Message deserialize(String line) {
        if (line == null || line.trim().isEmpty()) {
            return null;
        }
        String[] pairs = line.trim().split(";");
        String type = "";
        String senderId = "";
        Map<String, String> extra = new HashMap<>();

        for (String pair : pairs) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = pair.substring(0, idx).trim();
                String v = pair.substring(idx + 1).trim();
                if ("type".equalsIgnoreCase(k)) {
                    type = v;
                } else if ("senderId".equalsIgnoreCase(k)) {
                    senderId = v;
                } else {
                    extra.put(k, v);
                }
            }
        }

        Message msg = new Message(type, senderId);
        for (Map.Entry<String, String> e : extra.entrySet()) {
            msg.put(e.getKey(), e.getValue());
        }
        return msg;
    }

    @Override
    public String toString() {
        return serialize();
    }
}
