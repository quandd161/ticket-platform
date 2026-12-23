# ADR-0002: Redis và Kafka (Redpanda): dùng vào lúc nào, cho việc gì

- Trạng thái: Accepted — 2026-12-21

## Bối cảnh

Flash sale tạo đỉnh ghi vào một số ít dòng (counter vé GA, ghế VIP). Postgres với
`UPDATE ... WHERE available >= n` (v2) bị giới hạn bởi row lock: các transaction trên cùng
một dòng phải xếp hàng. Hệ thống thật (Taobao, Shopee) trừ kho ở cache trước rồi ghi DB
bất đồng bộ qua queue.

## Quyết định

**Redis** (từ P2 v3):
- Trừ kho nguyên tử bằng Lua script (kiểm tra + trừ + ghi nhận hold trong một lệnh).
- Hold ghế: `SET seat:{perf}:{seat} {holdId} NX PX 600000` (hoặc Lua cho nhiều ghế, all-or-nothing).
- Cache catalog/seat-map layout, rate limit (P4), hàng đợi phòng chờ (sorted set, P4).
- Redis **không** là nguồn sự thật cuối cùng: DB là sổ cái; Redis là cổng chặn tải.

**Kafka (Redpanda khi chạy local)** (từ P2 v3):
- Topic `inventory.reservations`: Redis trừ kho thành công → event → worker ghi DB theo batch.
- Topic sự kiện miền (`order.paid`, `ticket.issued`) cho dashboard (P7). Phát vé và notification không dùng Kafka (ADR-0018, 0019).
- Redpanda vì một binary, khởi động nhanh, tương thích Kafka API; code dùng client Kafka chuẩn.

**Trước P2 v3 không dùng hai thứ này** trên đường ghi: v0–v2 chỉ Postgres, để có baseline đo.

## Rủi ro đã biết và cách xử lý (HANDOFF §9)

| Rủi ro | Xử lý |
|---|---|
| Redis trừ OK, gửi Kafka lỗi → vé "mất" | Lua ghi hold vào Redis stream/hash `pending:{perf}`; relay đọc và gửi Kafka, xác nhận mới xoá; job đối soát Redis ↔ DB mỗi phút |
| Consumer nhận trùng | `hold.id` sinh ở API (UUIDv7) → `INSERT ... ON CONFLICT DO NOTHING` |
| Redis mất dữ liệu (failover) | AOF `everysec` + đối soát rebuild counter từ DB; chấp nhận cửa sổ ≤ 1s, kiểm bằng chaos test (kịch bản 5) |
| Lệch Redis vs DB | Invariant #5, endpoint đối soát |

## Phương án đã cân nhắc

| Phương án | Ghi chú |
|---|---|
| Chỉ Postgres + chia counter thành bucket | Sẽ làm như một bước đo riêng (v2b) để so với Redis — có thể đủ cho quy mô dự án |
| RabbitMQ | Không có replay/log; Kafka cần cho CDC/stream ở P7 |
| Hazelcast/in-memory grid | Ít phổ biến trong bài toán thực tế ở VN, ít tài liệu tham khảo |

## Kiểm chứng

So sánh v2 vs v3 trên cùng kịch bản k6: throughput, p99, số query DB/giây, và invariant sau test.
