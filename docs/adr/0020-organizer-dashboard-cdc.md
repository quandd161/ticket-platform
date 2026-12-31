# ADR-0020: Dashboard cho ban tổ chức qua CDC

- Trạng thái: Accepted — 2026-12-23
- Dữ liệu: [benchmark P7 dashboard](../benchmarks/2026-12-23-p7-dashboard.md)

## Bối cảnh

Ban tổ chức muốn xem doanh thu, vé bán và số người đã vào cổng gần như tức thì, ngay trong lúc mở bán. Cộng lại từ bảng `orders` và `ticket` thì mỗi lượt
xem tốn thời gian theo số vé đã bán, và tốn ở đúng database đang bận nhất.

## Quyết định

```mermaid
flowchart LR
    P[(Postgres của core)] -- WAL --> D[Debezium] --> K[[topic cdc.public.*]] --> S[Kafka Streams<br/>cộng dồn] --> V[[topic dashboard.*]] --> G[bảng trong RAM/đĩa<br/>của mỗi instance] --> H[GET /api/admin/dashboard]
```

1. **Lấy thay đổi từ WAL bằng Debezium**, không thêm việc gì vào transaction bán vé và không sợ quên phát event ở một đường code nào đó.
2. **Chỉ những cột cần mới ra khỏi database** (`column.include.list`). Mã QR, idempotency key và tài khoản không bao giờ vào Kafka của dashboard.
3. **Topic là trạng thái của từng dòng (KTable), không phải dòng sự kiện.** Dòng đổi thì trừ giá trị cũ, cộng giá trị mới. Debezium gửi trùng không làm
   đếm hai lần, đơn hoàn tiền tự bị trừ ra.
4. **Kết quả ghi ra topic, instance nào cũng đọc đủ** (GlobalKTable). Trả lời từ bộ nhớ tại chỗ, không hỏi instance khác, không hỏi Postgres.
5. **Vai riêng `dashboard`**, không có kết nối Postgres hay Redis. Nó chết hay chậm thì việc bán vé không biết.
6. **Biết mình đang cũ.** Debezium cập nhật `cdc_heartbeat` mỗi 5 giây; nhịp cuối cũ hơn 15 giây thì trang báo số liệu đang trễ. Không có nhịp này thì
   "không ai mua" và "CDC hỏng" trông giống hệt nhau. Nhịp này cũng giúp slot tiến lên khi database không có thay đổi nào.
7. **Giới hạn WAL bị giữ lại: 4 GB** (`max_slot_wal_keep_size`). Debezium chết lâu thì mất slot và phải chụp lại từ đầu, chứ không làm đầy đĩa của database
   bán vé.
8. **Cột `orders.paid_at`**: doanh thu theo phút phải theo lúc trả tiền; `updated_at` đổi tiếp khi phát vé.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Câu SQL cộng lại, có cache vài giây | Đơn giản nhất và đủ cho sự kiện nhỏ. Mỗi lần tính vẫn tốn theo số vé đã bán, ở database bán hàng |
| Đọc từ replica | Không đụng primary, nhưng vẫn tính lại từ đầu mỗi lần |
| Bảng tổng cập nhật trong transaction bán vé | Thêm đúng loại dòng nóng mà P2 đã phải tránh |
| Outbox / event nghiệp vụ | Đi được, nhưng mỗi đường đổi trạng thái đơn phải nhớ phát event. Dashboard là việc đọc, không nên bắt core gánh |
| Flink | Mạnh hơn (event time, join lớn) nhưng thêm một cụm để vận hành; ở đây chỉ có cộng dồn |

## Hệ quả

- Thêm hai tiến trình (Connect và dashboard) cùng một replication slot phải trông. `scripts/dashboard.sh status` cho biết slot đang giữ bao nhiêu WAL.
- **Tắt Debezium mà không xoá slot thì Postgres giữ WAL.** Tắt hẳn phải dùng `scripts/dashboard.sh down`.
- Số liệu trễ và chỉ để xem. Đối soát tiền vẫn phải hỏi Postgres.
- Đổi tên hoặc xoá cột trong danh sách ở mục 2 là đổi hợp đồng với dashboard.
- Bật lần đầu phải chụp cả bảng `orders` và `ticket`; nên bật trước giờ mở bán.
- Admin xem mọi suất diễn, ban tổ chức chỉ xem suất của mình (ADR-0031). Chủ của sự kiện cũng đi qua CDC.

## Kiểm chứng

`DashboardTopologyTests` (trùng, hoàn tiền, đổi trạng thái), `DashboardServiceTests` (Redpanda thật, không có Postgres). `scripts/bench-dashboard.sh`
đo chi phí, độ trễ, và giết cả Debezium lẫn dashboard giữa lúc đơn đang đổi trạng thái rồi so với SQL.
