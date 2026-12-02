package util;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;

/**
 * [Task 5 - Thanh] Tiện ích cấu hình mạng & lọc card mạng ảo:
 * 1. Đọc mặc định Primary/Backup Host & Port và Lease từ file config.properties (UTF-8, có validate Port/Lease).
 * 2. Lọc bỏ các card mạng ảo (VMware, VirtualBox, vEthernet, Hyper-V, WSL, Docker, WARP, Tailscale...)
 *    để lấy danh sách IP LAN/Hotspot thật hiển thị trên ComboBox của Server.
 */
public class NetworkConfig {

    private static final String CONFIG_FILE = "config.properties";

    private String primaryHost = "127.0.0.1";
    private int primaryPort = 8888;
    private String backupHost = "127.0.0.1";
    private int backupPort = 8889;
    private int defaultLeaseSeconds = 5;

    /**
     * Nạp cấu hình từ file config.properties bên ngoài (ưu tiên để dễ đổi IP LAN),
     * nếu không có thì thử đọc từ classpath; mọi giá trị lỗi sẽ tự fallback về mặc định an toàn.
     */
    public static NetworkConfig load() {
        NetworkConfig cfg = new NetworkConfig();
        Properties props = new Properties();
        File externalFile = new File(CONFIG_FILE);

        if (externalFile.exists()) {
            try (InputStreamReader reader = new InputStreamReader(
                    new FileInputStream(externalFile), StandardCharsets.UTF_8)) {
                props.load(reader);
                applyProperties(cfg, props);
                return cfg;
            } catch (IOException ignored) {
                return cfg;
            }
        }

        try (InputStream is = NetworkConfig.class.getClassLoader().getResourceAsStream(CONFIG_FILE)) {
            if (is != null) {
                try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                    props.load(reader);
                    applyProperties(cfg, props);
                }
            }
        } catch (IOException ignored) {
            // Dùng giá trị mặc định nếu không đọc được file
        }
        return cfg;
    }

    private static void applyProperties(NetworkConfig cfg, Properties props) {
        String pHost = props.getProperty("primary.host");
        if (pHost != null && !pHost.trim().isEmpty()) {
            cfg.primaryHost = pHost.trim();
        }
        cfg.primaryPort = parsePort(props.getProperty("primary.port"), cfg.primaryPort);

        String bHost = props.getProperty("backup.host");
        if (bHost != null && !bHost.trim().isEmpty()) {
            cfg.backupHost = bHost.trim();
        }
        cfg.backupPort = parsePort(props.getProperty("backup.port"), cfg.backupPort);
        cfg.defaultLeaseSeconds = parsePositiveInt(props.getProperty("lease.default.seconds"), cfg.defaultLeaseSeconds);
    }

    private static int parsePort(String val, int fallback) {
        if (val == null || val.trim().isEmpty()) return fallback;
        try {
            int port = Integer.parseInt(val.trim());
            return (port >= 1 && port <= 65535) ? port : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int parsePositiveInt(String val, int fallback) {
        if (val == null || val.trim().isEmpty()) return fallback;
        try {
            int num = Integer.parseInt(val.trim());
            return num >= 1 ? num : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Lọc bỏ các card mạng ảo (VMware, VirtualBox, vEthernet, Hyper-V, WSL, VPN...)
     * và trả về danh sách IPv4 LAN/Hotspot thật để hiển thị trên ComboBox của Server.
     */
    public static List<String> getRealLanIps() {
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                if (isVirtualInterface(iface)) {
                    continue;
                }

                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        String entry = ip + " (" + iface.getDisplayName() + ")";
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || isPrivate172(ip)) {
                            preferred.add(entry);
                        } else {
                            others.add(entry);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        List<String> result = new ArrayList<>(preferred);
        result.addAll(others);
        if (result.isEmpty()) {
            result.add("127.0.0.1 (Localhost)");
        } else {
            result.add("127.0.0.1 (Localhost - Chạy 1 máy)");
        }
        return result;
    }

    public static String extractIpFromComboItem(String item) {
        if (item == null || item.trim().isEmpty()) return "127.0.0.1";
        int idx = item.indexOf(' ');
        return idx > 0 ? item.substring(0, idx).trim() : item.trim();
    }

    private static boolean isVirtualInterface(NetworkInterface iface) {
        String name = (iface.getName() + " " + iface.getDisplayName()).toLowerCase();
        String[] blacklist = {
                "vmware", "vmnet", "virtualbox", "vbox",
                "vethernet", "hyper-v", "wsl", "docker",
                "tap-", "tun0", "wintun", "openvpn",
                "nordlynx", "wireguard", "tailscale", "cloudflare", "warp",
                "zerotier", "radmin", "hamachi"
        };
        for (String keyword : blacklist) {
            if (name.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPrivate172(String ip) {
        if (!ip.startsWith("172.")) return false;
        String[] parts = ip.split("\\.");
        if (parts.length < 2) return false;
        try {
            int second = Integer.parseInt(parts[1]);
            return second >= 16 && second <= 31;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public String getPrimaryHost() { return primaryHost; }
    public int getPrimaryPort() { return primaryPort; }
    public String getBackupHost() { return backupHost; }
    public int getBackupPort() { return backupPort; }
    public int getDefaultLeaseSeconds() { return defaultLeaseSeconds; }
}
