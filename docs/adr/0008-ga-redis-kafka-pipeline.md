# ADR-0008: Đường ống v3 — Redis Lua → Kafka → Postgres

- Trạng thái: Accepted — 2026-12-22. Chi tiết hoá phần P2 v3 của [ADR-0002](0002-redis-and-kafka.md); không đổi chiến lược
  mặc định. Key Kafka được đổi thành `performanceId` ở [ADR-0009](0009-sale-phase-and-user-quota.md).
- Dữ liệu: [benchmark P2 v3](../benchmarks/2026-12-22-p2-v3-redis-kafka.md)

## Bối cảnh

ADR-0002 đã chọn trừ kho ở Redis và ghi DB sau qua Kafka. Còn phải chốt: làm sao không mất event, không ghi trùng, giữ đúng
thứ tự, và sửa lệch thế nào.

## Quyết định

```mermaid
sequenceDiagram
    participant C as Client
    participant A as RedisHoldService
    participant R as Redis
    participant E as EventRelay
    participant K as Kafka inventory.reservations
    participant W as LedgerWriter
    participant P as Postgres
    C->>A: POST /holds
    A->>R: Lua: kiểm tra idempotency, trừ kho, ghi hold, XADD event
    A-->>C: 201 / 409
    E->>R: XRANGE ga:events
    E->>K: gửi cả lô, key = gaInventoryId
    E->>R: XDEL sau khi Kafka xác nhận cả lô
    W->>K: đọc theo lô
    W->>P: một transaction: INSERT hold, CAS kết thúc, UPDATE kho một lần
    W->>R: settle: giảm số event chưa ghi
```

1. **Trừ kho và event nằm trong cùng một Lua script**, nên không có khoảng hở giữa hai việc.
2. **Mọi thay đổi kho đi cùng một đường.** Huỷ và hết hạn cũng đổi ở Redis trước rồi thành event, nên DB nhận đúng thứ tự.
   Sweeper vẫn tìm hold quá hạn từ DB. Hold không có trong Redis thì sửa thẳng DB. Từ [ADR-0021](0021-failure-handling.md), lần bán
   (`CONVERTED`) còn được ghi thẳng vào DB cùng transaction với đơn.
3. **At-least-once + idempotent.** Relay gửi lại cả lô khi lỗi. Worker dùng `ON CONFLICT DO NOTHING` và CAS, chỉ tính kho cho
   dòng thật sự đổi. Kafka listener thử lại mãi, vì mặc định của Spring Kafka là bỏ qua lô sau 10 lần.
4. **Postgres là chốt chặn cuối.** Nếu Redis cho qua quá kho thật, `available >= 0` chặn lại và hold thừa bị từ chối.
5. **Đối soát lấy DB làm chuẩn**, chỉ sửa khi `unsettled = 0`, cùng độ lệch xuất hiện hai lần liên tiếp và `version` không đổi.

## Khác với ADR-0002

- Một stream `ga:events` chung thay vì `pending:{perf}` cho từng suất: đơn giản hơn khi chỉ có một node Redis.
- Chưa dùng TTL của Redis để tự trả vé. TTL chỉ dọn key cũ; việc hết hạn do sweeper làm.

## Hệ quả

- 201 không còn nghĩa là "đã nằm trong Postgres". Redis chết có thể mất khoảng 1 giây hold đã báo thành công.
- Hold bị DB từ chối ở bước 4 là hold client đã nhận 201. Có log lỗi và metric `ticketing.ledger.rejected`; chưa có
  cách báo cho user.
- API đọc số vé còn từ DB nên có thể trễ hơn Redis một chút.
- Module `order` khi chuyển hold sang `CONVERTED` cũng phải đổi trạng thái ở Redis, nếu không sweeper hoặc user vẫn có
  thể trả lại vé đã bán. Đã làm ở [ADR-0010](0010-order-state-machine.md).
- Đổi chiến lược khi đang chạy: phải chờ `unsettled = 0` rồi mới tắt v3, vì worker chỉ chạy ở v3. Kho có bucket (v2c)
  không dùng được với v3.
- Lua script đụng key ở nhiều hash slot nên chưa chạy được trên Redis Cluster.
- Redis mất dữ liệu làm `unsettled` kẹt lớn hơn 0 thì đối soát gửi một mốc theo cùng đường với event; mốc tới nơi mà kho không đổi thì đặt lại
  bộ đếm. Trong lúc bán liên tục thì kho luôn đổi, nên việc sửa phải chờ tới lúc ngớt ([ADR-0021](0021-failure-handling.md)).
- Idempotency-Key chỉ được nhớ ở Redis trong thời hạn hold + 1 giờ.

## Kiểm chứng

`RedisHoldServiceTests` (Redis và Redpanda thật); endpoint invariant kiểm tra thêm Redis = DB.
