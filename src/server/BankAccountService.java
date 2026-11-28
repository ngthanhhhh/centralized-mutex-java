package server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * [Task 4 - Ka] Tài nguyên dùng chung (Critical Section: account_data.txt tại Server):
 * Quản lý số dư tài khoản ngân hàng chung lưu xuống file phẳng tại phía Server.
 * - Chế độ SAFE (có Mutex): thực thi tuần tự, chặn rút âm tiền, bảo toàn dữ liệu 100%.
 * - Chế độ UNSAFE (tắt Mutex): chạy song song không khóa với chu kỳ Read -> Delay 1.5s -> Write
 *   để tái hiện lỗi Lost Update & Double Spending thật qua mạng LAN.
 */
public class BankAccountService {

    public static class TransactionResult {
        public final boolean isSuccess;
        public final String message;
        public final long oldBalance;
        public final long newBalance;

        public TransactionResult(boolean isSuccess, String message, long oldBalance, long newBalance) {
            this.isSuccess = isSuccess;
            this.message = message;
            this.oldBalance = oldBalance;
            this.newBalance = newBalance;
        }
    }

    public static final long DEFAULT_BALANCE = 10_000_000L;
    private final Path dataFile;
    private volatile long cachedBalance;

    public BankAccountService(String fileName, long initialBalance) {
        this.dataFile = Paths.get(fileName);
        this.cachedBalance = initialBalance;
        writeBalanceToFile(initialBalance);
    }

    public BankAccountService(String fileName) {
        this.dataFile = Paths.get(fileName);
        if (Files.exists(this.dataFile)) {
            this.cachedBalance = readBalanceFromFile();
        } else {
            this.cachedBalance = DEFAULT_BALANCE;
            writeBalanceToFile(DEFAULT_BALANCE);
        }
    }

    public long getBalance() {
        return cachedBalance;
    }

    public synchronized long resetBalance(long newBalance) {
        this.cachedBalance = newBalance;
        writeBalanceToFile(newBalance);
        return this.cachedBalance;
    }

    public synchronized void setBalance(long newBalance) {
        this.cachedBalance = newBalance;
        writeBalanceToFile(newBalance);
    }

    /**
     * Thực thi giao dịch AN TOÀN (trong vùng găng đã được Mutex bảo vệ).
     * Chặn rút âm tiền và chặn số tiền <= 0.
     */
    public synchronized TransactionResult executeSafe(String txType, long amount) {
        long current = readBalanceFromFile();
        if (amount <= 0) {
            return new TransactionResult(false, "Số tiền giao dịch phải lớn hơn 0 VNĐ!", current, current);
        }

        if ("WITHDRAW".equalsIgnoreCase(txType)) {
            if (amount > current) {
                return new TransactionResult(
                        false,
                        String.format("TỪ CHỐI (Safe Mode): Số dư hiện tại (%,d VNĐ) không đủ để rút %,d VNĐ!", current, amount),
                        current,
                        current
                );
            }
            long updated = current - amount;
            this.cachedBalance = updated;
            writeBalanceToFile(updated);
            return new TransactionResult(
                    true,
                    String.format("Rút thành công %,d VNĐ. Số dư mới: %,d VNĐ", amount, updated),
                    current,
                    updated
            );
        } else if ("DEPOSIT".equalsIgnoreCase(txType)) {
            long updated = current + amount;
            this.cachedBalance = updated;
            writeBalanceToFile(updated);
            return new TransactionResult(
                    true,
                    String.format("Nạp thành công %,d VNĐ. Số dư mới: %,d VNĐ", amount, updated),
                    current,
                    updated
            );
        }

        return new TransactionResult(true, "Kiểm tra số dư: " + current + " VNĐ", current, current);
    }

    /**
     * Thực thi giao dịch KHÔNG AN TOÀN (Bỏ qua Mutex — dùng cho Kịch bản 1 Demo Race Condition).
     * KHÔNG synchronized: Đọc file -> Ngủ simulatedDelayMs (1.5s) -> Tính toán -> Ghi đè file.
     * Khi 2 ATM bấm cùng lúc qua LAN:
     * - Rút 2tr x 2: cả 2 cùng đọc 10tr, cùng ghi 8tr -> Lost Update (mất 2 triệu!).
     * - Rút 8tr x 2: cả 2 cùng thấy 10tr >= 8tr rồi cùng ghi -> Double Spending!
     */
    public TransactionResult executeUnsafe(String txType, long amount, long simulatedDelayMs) {
        long readBal = readBalanceFromFile();
        if (amount <= 0) {
            return new TransactionResult(false, "Số tiền phải > 0!", readBal, readBal);
        }

        if ("WITHDRAW".equalsIgnoreCase(txType) && amount > readBal) {
            return new TransactionResult(
                    false,
                    String.format("Số dư đọc được (%,d VNĐ) không đủ rút %,d VNĐ", readBal, amount),
                    readBal,
                    readBal
            );
        }

        // Giả lập độ trễ xử lý nghiệp vụ trong vùng găng (1.5s) khi KHÔNG có khóa bảo vệ
        if (simulatedDelayMs > 0) {
            try {
                Thread.sleep(simulatedDelayMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        long newBal = readBal;
        String actionLabel = "Giao dịch";
        if ("WITHDRAW".equalsIgnoreCase(txType)) {
            newBal = readBal - amount;
            actionLabel = "Rút (UNSAFE)";
        } else if ("DEPOSIT".equalsIgnoreCase(txType)) {
            newBal = readBal + amount;
            actionLabel = "Nạp (UNSAFE)";
        }

        this.cachedBalance = newBal;
        writeBalanceToFile(newBal);
        return new TransactionResult(
                true,
                String.format("[UNSAFE] %s %,d VNĐ (đọc %,d -> ghi %,d VNĐ)", actionLabel, amount, readBal, newBal),
                readBal,
                newBal
        );
    }

    private long readBalanceFromFile() {
        try {
            if (Files.exists(dataFile)) {
                String content = new String(Files.readAllBytes(dataFile), StandardCharsets.UTF_8).trim();
                if (!content.isEmpty()) {
                    long parsed = Long.parseLong(content);
                    this.cachedBalance = parsed;
                    return parsed;
                }
            }
        } catch (Exception ignored) {
        }
        return this.cachedBalance;
    }

    private void writeBalanceToFile(long value) {
        try {
            Files.write(dataFile, String.valueOf(value).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }
}
