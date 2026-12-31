# Architecture Decision Records

Mẫu: Bối cảnh → Quyết định → Phương án đã cân nhắc → Hệ quả → Cách kiểm chứng (đo gì).
Trạng thái: `Proposed` → `Accepted` → (`Superseded by ADR-xxxx`).

| ADR | Tiêu đề | Trạng thái |
|---|---|---|
| [0001](0001-modular-monolith.md) | Modular monolith với Spring Modulith | Accepted |
| [0002](0002-redis-and-kafka.md) | Redis và Kafka (Redpanda): dùng vào lúc nào, cho việc gì | Accepted |
| [0003](0003-seat-hold-strategy.md) | Cách giữ ghế (seat hold) | Accepted |
| [0004](0004-stack-java25-gradle-jdbc.md) | Java 25, Gradle Kotlin DSL, JdbcClient thay vì JPA | Accepted |
| [0005](0005-ga-stock-conditional-update.md) | Trừ kho vé đứng bằng conditional UPDATE (v2) | Accepted (mặc định thay bởi 0006) |
| [0006](0006-ga-lock-late-precheck.md) | Khoá muộn + precheck khi trừ kho vé đứng | Accepted |
| [0007](0007-ga-stock-buckets.md) | Chia kho vé đứng thành bucket (v2c) | Accepted |
| [0008](0008-ga-redis-kafka-pipeline.md) | Đường ống v3: Redis Lua → Kafka → Postgres | Accepted |
| [0009](0009-sale-phase-and-user-quota.md) | Đợt bán và giới hạn vé mỗi user | Accepted |
| [0010](0010-order-state-machine.md) | Đơn hàng và quan hệ đơn ↔ hold | Accepted |
| [0011](0011-payment-webhook-and-reconciliation.md) | Thanh toán: webhook, đối soát và hoàn tiền | Accepted |
| [0012](0012-seated-tickets.md) | Vé có ghế: giữ ghế, chọn ghế tự động, cập nhật trực tiếp | Accepted |
| [0013](0013-presale-and-verified-fan.md) | Presale và Verified Fan | Accepted |
| [0014](0014-waiting-room.md) | Phòng chờ ảo | Accepted |
| [0015](0015-identity-and-rate-limit.md) | Tài khoản, JWT và rate limit | Accepted |
| [0016](0016-split-services.md) | Tách service core / inventory / queue, saga và outbox | Accepted |
| [0017](0017-voucher.md) | Voucher số lượng có hạn | Accepted |
| [0018](0018-qr-tickets-and-gate.md) | Vé QR và soát vé, kể cả khi mất mạng | Accepted |
| [0019](0019-notifications.md) | Hàng đợi thông báo | Accepted |
| [0020](0020-organizer-dashboard-cdc.md) | Dashboard cho ban tổ chức qua CDC | Accepted |
| [0021](0021-failure-handling.md) | Khi một phần hạ tầng chết | Accepted |
| [0022](0022-resale.md) | Bán lại vé | Accepted |
| [0023](0023-dynamic-pricing.md) | Giá động | Accepted |
| [0024](0024-multi-region.md) | Nhiều vùng: chia theo suất diễn, chỉ chờ vùng kia trước khi nhận tiền | Accepted |
| [0025](0025-gateway-statement.md) | Đối chiếu với sao kê của cổng thanh toán | Accepted |
| [0026](0026-cancel-reschedule-return.md) | Huỷ, dời suất diễn và trả vé | Accepted |
| [0027](0027-redis-memory-limit.md) | Khi Redis đầy | Accepted |
| [0028](0028-ticket-transfer.md) | Tặng vé | Accepted |
| [0029](0029-tracing.md) | Theo vết request (tracing) | Accepted |
| [0030](0030-alert-delivery.md) | Cảnh báo phải tới nơi, kể cả khi người canh chết | Accepted |
| [0031](0031-organizer-permissions.md) | Mỗi ban tổ chức chỉ quản lý sự kiện của mình | Accepted |
| [0032](0032-two-factor.md) | Đăng nhập hai lớp, bắt buộc với admin | Accepted |
| [0033](0033-organizer-staff.md) | Ban tổ chức tự thêm người và máy quét | Accepted |
| [0034](0034-gate-page.md) | Trang soát vé trên điện thoại | Accepted |
| [0035](0035-https.md) | HTTPS ở gateway | Accepted |
