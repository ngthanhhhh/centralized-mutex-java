# Centralized Mutual Exclusion — Distributed Shared Bank Account

## 1. Tổng quan đề tài

Dự án này hiện thực một hệ thống phân tán theo mô hình Client–Server cho **Đề tài 2**:

> **Xây dựng ứng dụng Server–Client Loại trừ tương hỗ theo Giải thuật tập trung (Centralized Mutual Exclusion)**

Bài toán mô phỏng: nhiều máy khách ATM phân tán cùng truy cập và thay đổi một tài nguyên dùng chung là **số dư tài khoản ngân hàng** (`account_data.txt`) lưu tập trung tại Server.

Mục tiêu của hệ thống là đảm bảo cơ chế truy cập độc quyền vào **vùng găng (Critical Section)** thỏa mãn 3 tính chất cốt lõi:

- **Safety (Tính an toàn):** Tại mọi thời điểm, có tối đa 1 tiến trình được phép truy cập và thay đổi tài nguyên chung.
- **Liveness (Tính sống):** Mọi yêu cầu vào vùng găng cuối cùng đều được đáp ứng — không xảy ra Deadlock hay Starvation.
- **Fairness / Ordering (Tính công bằng):** Các yêu cầu được cấp quyền theo đúng thứ tự đến (**FIFO** — First-In, First-Out).

Ngoài thuật toán chuẩn, hệ thống mở rộng giải quyết trực tiếp 2 nhược điểm lớn của giải thuật tập trung:
1. **Client treo máy / sập đột ngột / đứt Wi-Fi khi đang giữ khóa** → Lease Timeout + `leaseToken` (epoch) + Heartbeat + `socket.setSoTimeout(6000)`.
2. **Single Point of Failure (SPOF) tại Coordinator** → Backup Coordinator (Hot-Standby) tự động đồng bộ trạng thái và Failover.

---

## 2. Kiến trúc hệ thống

Hệ thống gồm **3 ứng dụng Desktop Java Swing độc lập**, giao tiếp trực tiếp qua **TCP Socket thuần** (sẵn sàng chạy trên 1 máy Localhost hoặc 5 laptop qua mạng LAN/Hotspot):

```text
Primary Coordinator (CoordinatorServer.jar) : port 8888 (Bind 0.0.0.0)
Backup Coordinator  (BackupCoordinator.jar) : Standby -> Master port 8889
Client ATM Nodes    (ClientATM.jar)         : ATM_01, ATM_02, ATM_03...
```

### Primary Coordinator (`:8888`)
Đóng vai trò điều phối viên trung tâm (Lock Server) và quản lý tài nguyên dùng chung:
- Lắng nghe trên `0.0.0.0:8888`, lọc bỏ card mạng ảo (VMware, VirtualBox, vEthernet, WSL, Docker) để hiển thị IP LAN/Hotspot thật.
- Quản lý khóa độc quyền, hàng đợi FIFO, bộ đếm Lease Timeout và sinh `leaseToken` tăng dần.
- Quản lý tài nguyên chung `account_data.txt` ở cả 2 chế độ: **Safe Mode** (có Mutex) và **Unsafe Mode** (tắt Mutex, chạy song song không khóa để chứng minh Race Condition).
- Đẩy đồng bộ số dư (`SYNC_STATE`) theo thời gian thực sang Backup Coordinator đang kết nối Standby.

### Backup Coordinator (`Standby → Master :8889`)
Đóng vai trò máy chủ dự phòng nóng (Hot-Standby) chống SPOF:
- Chủ động kết nối TCP tới Primary (`:8888`) từ đầu bằng lệnh `REGISTER_BACKUP` để nhận `SYNC_STATE` và lưu bền vững xuống `backup_account_data.txt`.
- Giám sát Primary qua Heartbeat định kỳ `1s`. Khi mất kết nối và thử lại 3 lần liên tiếp đều thất bại, tự động kích hoạt **Failover sạch**: mở cổng `8889` thăng cấp thành Master mới, bảo toàn số dư và reset trạng thái khóa (`lock = FREE`, `queue = []`).

### Client ATM Nodes
Đóng vai trò các tiến trình phân tán cạnh tranh vào vùng găng:
- Quản lý máy trạng thái `RELEASED` → `WANTED` → `HELD`, tự khóa nút thao tác chống gửi trùng `REQUEST`.
- Gửi Heartbeat định kỳ `2s` tới Coordinator.
- Hỗ trợ chế độ giao dịch **Tự động**, **Thủ công từng bước** và **Chaos Testing** (Giả lập Treo máy, Gửi `RELEASE` trễ với token cũ, Giả lập Sập Client).
- Tự động chạy vòng lặp retry kết nối sang Backup (`500ms × 20 lần = 10s`) khi Primary gặp sự cố.

---

## 3. Cấu trúc thư mục

```text
Demo_DeTai2_CentralizedMutex/
├── src/
│   ├── model/
│   │   └── Message.java               # Định nghĩa giao thức bản tin phẳng TCP (13 OpCodes)
│   ├── server/
│   │   ├── CoordinatorServer.java     # TCP Server đa luồng, setSoTimeout(6000), điều phối Safe/Unsafe
│   │   ├── MutexLockManager.java      # Lõi giải thuật tập trung: FIFO, Lease 250ms, leaseToken
│   │   ├── BankAccountService.java    # Tài nguyên dùng chung account_data.txt (Safe & Unsafe)
│   │   ├── BackupCoordinator.java     # Hot-Standby đồng bộ SYNC_STATE & Clean Lock Reset Failover
│   │   ├── CoordinatorFrame.java      # Giao diện Java Swing cho Primary Coordinator
│   │   └── BackupFrame.java           # Giao diện Java Swing cho Backup Coordinator
│   ├── client/
│   │   ├── ClientNode.java            # Lõi TCP Client, Heartbeat 2s, State Machine & Auto-Failover
│   │   └── ClientFrame.java           # Giao diện Java Swing cho máy ATM & Chaos Testing
│   ├── util/
│   │   └── NetworkConfig.java         # Đọc config.properties & lọc card mạng ảo
│   └── test/
│       └── StressTestRunner.java      # Công cụ Stress Test 10 Client đồng thời (Unsafe vs Safe)
├── report/                            # Tài liệu báo cáo chi tiết theo từng module
├── config.properties                  # Cấu hình Host/Port mặc định cho cả 3 ứng dụng
├── build.bat                          # Biên dịch và đóng gói 3 file .jar
├── run_all_demo.bat                   # Khởi chạy nhanh 1 máy: Primary + Backup + 2 ATM
├── run_demo_5_apps.bat                # Khởi chạy nhanh 1 máy: Primary + Backup + 3 ATM
├── run_server.bat                     # Khởi chạy riêng Primary Coordinator
├── run_backup.bat                     # Khởi chạy riêng Backup Coordinator
├── run_client_ATM1..3.bat             # Khởi chạy riêng từng máy ATM
├── run_stress_test.bat                # Chạy benchmark thực nghiệm
└── README.md
```

---

## 4. Yêu cầu môi trường

- **Java 17 trở lên** (JDK để biên dịch `build.bat`, JRE/JDK để chạy `.jar`).
- Hệ điều hành Windows (hoặc Linux/macOS chạy trực tiếp bằng lệnh `java -jar`).
- Không cần cài đặt cơ sở dữ liệu hay thư viện bên ngoài — dự án sử dụng thuần Java SE (`java.net`, `java.util.concurrent`, `javax.swing`) và lưu trữ file phẳng `account_data.txt`.

---

## 5. Cơ chế Loại trừ tương hỗ tập trung & Chịu lỗi

### 5.1. Quy trình 3 thông điệp & Hàng đợi FIFO
Mỗi lượt truy cập vùng găng chuẩn tốn đúng **3 thông điệp** (thấp nhất trong 3 phương pháp kinh điển):
1. `REQUEST`: Client xin vào vùng găng.
2. `GRANT`: Nếu vùng găng rảnh, Coordinator cấp khóa ngay kèm `leaseToken` tăng dần và hạn Lease. Nếu đang bận, Coordinator xếp Client vào `ConcurrentLinkedQueue` (FIFO) và phản hồi `WAIT` kèm vị trí chờ.
3. `RELEASE`: Sau khi hoàn tất thao tác, Client trả khóa kèm `leaseToken`. Coordinator thực thi cập nhật số dư an toàn, đồng bộ số dư tới các ATM & Backup, sau đó gọi `poll()` cấp khóa cho Client kế tiếp.

### 5.2. Chống Deadlock bằng Lease Timeout & `leaseToken` (Epoch)
- Luồng `ScheduledExecutorService` trên Coordinator quét định kỳ mỗi **`250ms`** theo đồng hồ cục bộ của Server.
- Nếu Client giữ khóa quá thời hạn Lease (mặc định `5s`, chỉnh động được trên UI lên `30s` khi demo thủ công), Coordinator cưỡng chế gửi `REVOKE`, giải phóng khóa và cấp `GRANT` kèm `leaseToken` mới (`token + 1`) cho Client tiếp theo.
- Nếu Client bị treo sống lại sau đó và gửi `RELEASE` trễ mang `leaseToken` cũ, Server đối chiếu `clientId` và `currentLeaseToken` → **từ chối an toàn**, không làm sai lệch dữ liệu.

### 5.3. Phát hiện đứt mạng ngang trên Windows
- Client gửi bản tin `HEARTBEAT` định kỳ mỗi **`2s`**.
- Server thiết lập `socket.setSoTimeout(6000)` (3 nhịp Heartbeat). Khi Client bị tắt Wi-Fi ngang (không gửi TCP FIN), Server tự bắt `SocketTimeoutException` sau 6 giây, lập tức giải phóng khóa nếu đang giữ hoặc xóa Client khỏi hàng đợi FIFO.

### 5.4. Chống Single Point of Failure (Hot-Standby & Clean Lock Reset)
- Backup chủ động nối tới Primary (`:8888`) để nhận `SYNC_STATE` và ghi xuống `backup_account_data.txt`.
- Khi Primary sập, Backup phát hiện sau 3 lần lỗi liên tiếp và gọi `triggerFailover()` mở cổng `8889`:
  - **Bảo toàn số dư** đã đồng bộ mới nhất.
  - **Clean Lock Reset:** đặt lại `lock = FREE`, `queue = []` (và các Client khi reconnect tự reset về `RELEASED`) để triệt tiêu nguy cơ kẹt khóa giả.
- Các Client tự động chạy vòng lặp retry kết nối sang Backup mỗi `500ms` trong tối đa `10s`, vượt qua độ trễ lúc Backup chuyển giao quyền Master.

---

## 6. Giao thức bản tin TCP Socket

Định dạng bản tin văn bản phẳng kết thúc bằng `\n`:

```text
type=<OPCODE>;senderId=<ID>;key1=val1;key2=val2\n
```

| OpCode | Chiều gửi | Ý nghĩa | Tham số chính |
| :--- | :--- | :--- | :--- |
| `REGISTER` | Client → Server | Đăng ký Client ID (chặn trùng ID) | `senderId` |
| `REGISTER_BACKUP` | Backup → Primary | Đăng ký nút Standby nhận đồng bộ | `senderId` |
| `REQUEST` | Client → Server | Xin vào vùng găng | `txType`, `amount` |
| `WAIT` | Server → Client | Báo bận, xếp vào hàng đợi FIFO | `queuePos`, `lockOwner` |
| `GRANT` | Server → Client | Cấp khóa kèm token và hạn Lease | `leaseToken`, `leaseMs`, `balance` |
| `RELEASE` | Client → Server | Trả khóa & thực thi giao dịch | `leaseToken`, `txType`, `amount` |
| `REVOKE` | Server → Client | Cưỡng chế thu hồi khóa quá hạn Lease | `leaseToken`, `reason` |
| `UNSAFE_TX` | Client → Server | Nhánh giao dịch bỏ qua Mutex | `txType`, `amount` |
| `TX_RESULT` | Server → Client | Trả kết quả giao dịch (thành công/từ chối) | `success`, `message`, `balance` |
| `SYNC_BALANCE` | Server → All Clients | Đồng bộ số dư mới nhất xuống các ATM | `balance` |
| `SYNC_STATE` | Primary → Backup | Đồng bộ số dư mới nhất sang Backup | `balance` |
| `HEARTBEAT` | Client/Backup ↔ Server | Tín hiệu sống định kỳ | `senderId` |
| `ERROR` | Server → Client | Thông báo lỗi (trùng ID, `RELEASE` trễ...) | `message` |

---

## 7. Cấu hình mạng & Reset dữ liệu demo

File `config.properties` đặt cùng thư mục với các file `.jar` cho phép đổi IP mạng nhanh mà không cần biên dịch lại:

```properties
primary.host=127.0.0.1
primary.port=8888
backup.host=127.0.0.1
backup.port=8889
lease.default.seconds=5
```

- Để đưa số dư về mức ban đầu trước mỗi kịch bản demo, nhấn nút **Đặt Lại 10 Triệu (Sync All)** trên giao diện Coordinator — hệ thống tự ghi lại `account_data.txt`, bắn `SYNC_BALANCE` xuống toàn bộ ATM và `SYNC_STATE` sang Backup.

---

## 8. Cách biên dịch và chạy hệ thống

### Biên dịch & đóng gói 3 file `.jar`
```bat
build.bat
```

### Cách 1: Chạy kiểm thử trên 1 máy (`127.0.0.1`)
Chạy nhanh bằng script:
```bat
run_all_demo.bat        :: Mở 1 Primary + 1 Backup + 2 ATM
run_demo_5_apps.bat     :: Mở 1 Primary + 1 Backup + 3 ATM
```
Hoặc chạy thủ công từng cửa sổ bằng `java -jar CoordinatorServer.jar`, `java -jar BackupCoordinator.jar`, `java -jar ClientATM.jar ATM_01`.

### Cách 2: Triển khai thực tế trên 5 laptop qua LAN / Hotspot
1. Kết nối cả 5 laptop vào cùng 1 Wi-Fi LAN / Hotspot (cho phép Java qua Windows Firewall).
2. **Laptop 1 (Primary):** Chạy `run_server.bat` → chọn IP LAN thật trên ComboBox (VD: `192.168.43.10`) → bấm **Khởi Động Server**.
3. **Laptop 2 (Backup):** Chạy `run_backup.bat` → nhập `Primary Host = 192.168.43.10`, `Primary Port = 8888`, `Backup Port = 8889` → bấm **Khởi Động Standby** (ghi nhận IP Laptop 2, VD: `192.168.43.11`).
4. **Laptop 3, 4, 5 (`ATM_01`, `ATM_02`, `ATM_03`):** Cập nhật `primary.host` & `backup.host` trong `config.properties` (hoặc nhập trực tiếp trên UI) → chạy `run_client_ATM1..3.bat` → bấm **Kết Nối**.

---

## 9. Kịch bản demo chính

1. **Kịch bản 1 — Unsafe Mode (Tắt Mutex):**
   - Tắt công tắc Mutex trên Primary. Bấm rút `2,000,000 VNĐ` cùng lúc trên `ATM_01` và `ATM_02`.
   - *Kết quả:* Cả 2 luồng cùng đọc `10tr` → delay `1.5s` → ghi đè `8tr` → **Lost Update** (thất thoát `2tr`). Nếu cùng rút `8tr`, cả 2 cùng qua bước kiểm tra số dư → **Double Spending** (tổng rút `16tr` vượt số dư `10tr`, số dư cuối bị ghi đè thành `2tr`).
2. **Kịch bản 2 — Safe Mode & Xếp hàng FIFO:**
   - Bấm Reset `10,000,000 VNĐ`, bật lại Mutex. Bấm rút `2,000,000 VNĐ` liên tiếp trên 3 ATM.
   - *Kết quả:* Các ATM xếp hàng tuần tự theo FIFO, số dư còn chính xác `4,000,000 VNĐ`. Rút tiếp `5,000,000 VNĐ` bị từ chối, không cho rút âm.
3. **Kịch bản 3 — Chống Deadlock (Lease Timeout 5s + `leaseToken`):**
   - `ATM_01` bấm **Giả Lập Treo Máy** (nhận `GRANT` nhưng không gửi `RELEASE`), `ATM_02` bấm rút tiền đứng đợi ở vị trí #1 FIFO.
   - *Kết quả:* Hết 5s, Coordinator phát `REVOKE`, thu hồi khóa và cấp `GRANT` (`leaseToken` mới) cho `ATM_02`. Bấm **[Thử Gửi RELEASE Trễ (Token cũ)]** trên `ATM_01` → Server từ chối an toàn.
4. **Kịch bản 4 — Client sập đột ngột / Tắt Wi-Fi ngang:**
   - Cho `ATM_01` giữ khóa (`HELD`), `ATM_02` đợi trong FIFO → đóng nóng `ATM_01` (hoặc tắt Wi-Fi).
   - *Kết quả:* Server bắt `SocketException` ngay (hoặc `SocketTimeoutException` sau 6s), lập tức giải phóng khóa và cấp cho `ATM_02`.
5. **Kịch bản 5 — Chịu lỗi SPOF (Backup Failover):**
   - Tắt nóng Primary Server (`:8888`).
   - *Kết quả:* Backup (`:8889`) phát hiện mất kết nối sau 3 nhịp lỗi, tự mở cổng `8889` lên **PROMOTED MASTER** giữ nguyên số dư và reset khóa sạch. Các ATM tự động retry nối sang `:8889` và tiếp tục giao dịch bình thường.

---

## 10. Stress Test Benchmark & Kết quả thực nghiệm

Để đánh giá định lượng tính an toàn (Safety) và hiệu năng, dự án tích hợp `test.StressTestRunner` chạy đồng thời **10 Client qua TCP Socket**:

```bat
run_stress_test.bat
```

Kết quả đo thực tế trên môi trường Localhost:

| Chế độ | Workload | Số dư kỳ vọng | Số dư thực tế | Sai lệch (Lost Update) | Thông lượng | Độ trễ TB | Kết luận Safety |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| **Unsafe Mode** (Tắt Mutex) | 10 Clients × 5 GD rút `100,000 VNĐ` (50 GD) | 5,000,000 VNĐ | 9,500,000 VNĐ | **4,500,000 VNĐ (90.00%)** | 131.9 TPS | 74.5 ms | Vi phạm Safety |
| **Safe Mode** (Bật Mutex FIFO) | 10 Clients × 10 GD rút `50,000 VNĐ` (100 GD) | 5,000,000 VNĐ | 5,000,000 VNĐ | **0 VNĐ (0.00%)** | 186.6 TPS | 51.2 ms | **Đạt 100% Safety** |

*(Lưu ý: Thông lượng và độ trễ có thể dao động nhẹ giữa các lần chạy tùy cấu hình máy, nhưng tính chất toàn vẹn dữ liệu ở Safe Mode luôn đạt 0% sai lệch.)*

---

## 11. Ghi chú về phạm vi đề tài

Dự án là hệ thống mô phỏng theo đúng trọng tâm học phần **Các hệ thống phân tán**, tập trung vào:
- Hiện thực giải thuật Loại trừ tương hỗ tập trung qua TCP Socket thuần (không dùng Web/HTTP framework hay CSDL nặng để giữ minh bạch tầng truyền thông điệp).
- Chứng minh trực quan lỗi Race Condition (Lost Update, Double Spending) và đảm bảo 3 tính chất Safety, Liveness, Fairness.
- Mở rộng xử lý 2 lỗi kinh điển: Client treo/đứt mạng (Lease Timeout + `leaseToken` + `setSoTimeout`) và SPOF (Backup Coordinator Hot-Standby).

Các vấn đề nâng cao ở môi trường production như **Failback / Re-sync khi Primary cũ khởi động lại**, **bầu cử đa nút Backup (Bully Algorithm)** hay **mã hóa kênh truyền SSL/TLS** nằm ngoài phạm vi chính của đề tài và là hướng phát triển mở rộng.

---

## 12. Kết luận

Hệ thống đã hiện thực đầy đủ và kiểm chứng thực nghiệm giải thuật Loại trừ tương hỗ tập trung qua TCP Socket:
- Đảm bảo 100% tính **Safety** (0% sai lệch trên Stress Test 100 giao dịch đồng thời), **Fairness** (xếp hàng FIFO chuẩn xác) và **Liveness** (tự động phá Deadlock bằng Lease Timeout + `leaseToken` + `setSoTimeout`).
- Khắc phục nhược điểm **Single Point of Failure** thông qua kiến trúc Backup Coordinator Hot-Standby kết hợp Clean Lock Reset và Auto-Failover phía Client.
- Sẵn sàng triển khai thực tế trên nhiều máy tính qua mạng LAN/Hotspot mà không phụ thuộc thư viện ngoài.
