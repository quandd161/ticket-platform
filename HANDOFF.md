# HANDOFF — Ticketing Platform (dự án học system design & performance)

> File này để tiếp tục công việc ở một phiên Claude mới. Đọc hết trước khi làm.
> Ngôn ngữ trao đổi với user: **tiếng Việt** (thuật ngữ kỹ thuật giữ tiếng Anh).

## 0. Mục tiêu dự án

User muốn một dự án cá nhân để **học thiết kế hệ thống, tối ưu performance, distributed systems**.
Nghiệp vụ phải đủ hoàn chỉnh/thực tế nhưng **giá trị chính là kỹ thuật**: mỗi bước phải
đo được (benchmark trước/sau) và ghi lại quyết định (ADR).

Đề bài đã chốt: **Nền tảng bán vé sự kiện (concert/thể thao) có cơ chế flash sale**,
tham khảo Ticketmaster, Ticketbox, BookMyShow, Queue-it, Taobao Double 11 / Shopee Flash Sale.

## 1. Quyết định đã chốt

| Quyết định | Giá trị |
|---|---|
| Domain | Bán vé sự kiện + flash sale (không làm e-commerce catalog/giỏ hàng/vận chuyển) |
| Vé có ghế (P3: seat map, seat hold TTL, best available) | **CÓ làm** |
| Kiến trúc khởi đầu | Modular monolith (Spring Modulith), tách service nóng ở P5 |
| Stack | Java 25 (virtual threads), Spring Boot, PostgreSQL, Redis, Kafka (Redpanda khi chạy local), Docker Compose |
| Đo lường | k6 (hoặc Gatling), Prometheus + Grafana, OpenTelemetry, async-profiler / JFR, toxiproxy cho chaos |
| Nguyên tắc | Tiến hoá có chủ đích: làm bản ngây thơ → đo thấy hỏng → sửa → đo lại; mỗi version có `docs/` ghi số liệu + lý do |

## 2. Đã chốt ở phiên 2026-12-21

| Mục | Quyết định |
|---|---|
| Tên repo / package | `ticketing-platform`, package `com.ticketing` |
| Build tool | Gradle Kotlin DSL (wrapper 9.9.4) |
| Java | **25** (thay cho 21 — có sẵn trên máy; ADR-0004) |
| Framework | Spring Boot 4.2.1, Spring Modulith 2.2.0, `JdbcClient` (không JPA), Flyway |
| UI | Không có ở P1; thử API bằng `http/*.http` + k6. Trang mua vé tối giản thêm ngày 2026-12-31 |
| Load test | Cùng máy, k6 chạy trong container; app/Postgres giới hạn CPU/RAM trong `compose.yaml` |
| Auth P1 | Header `X-User-Id` (Identity làm ở P4) |

Còn mở: chạy load test trên máy riêng hay không (máy hiện tại dùng chung với stack công việc → số đo dao động lớn).

## 3. Tham khảo từ hệ thống thật

| Hệ thống | Bài học |
|---|---|
| Ticketmaster – sự cố Taylor Swift Eras Tour (2022) | Theo số Ticketmaster công bố: ~3,5 tỉ request, ~14 triệu user (gồm bot). → virtual queue, Verified Fan (đăng ký + bốc thăm), kiểm soát tốc độ cho vào |
| Ticketmaster / BookMyShow | Seat map, giữ ghế có TTL (8–10 phút), best available, luật không để ghế lẻ |
| Queue-it | Ai đến trước giờ mở bán thì xếp ngẫu nhiên, sau đó FIFO; hiển thị vị trí/ETA; token vào cửa |
| Taobao Double 11 / Shopee | Seckill tách riêng hệ thống, trừ kho trước ở cache, giảm tải đỉnh bằng queue, giới hạn mua/user, voucher số lượng có hạn |
| VNPay / MoMo | Thanh toán bất đồng bộ: callback trễ / trùng / mất → idempotency + đối soát |

## 4. Bounded contexts

| # | Module | Nghiệp vụ | Bài học kỹ thuật |
|---|---|---|---|
| 1 | Identity & Anti-bot | Đăng ký, đăng nhập, xác minh SĐT, chấm điểm rủi ro theo thiết bị | JWT/session, rate limit user/IP, chặn bot |
| 2 | Event Catalog | Venue, seat map, event, suất diễn, hạng vé, khu giá | Read-heavy: cache nhiều tầng, CDN, Elasticsearch, cache invalidation |
| 3 | Sale Campaign | Presale (mã fan club), Verified Fan (đăng ký + bốc thăm), general sale, giới hạn vé/người | Bốc thăm công bằng quy mô lớn, state machine theo thời gian, đồng bộ đồng hồ |
| 4 | Virtual Waiting Room | Phòng chờ, vị trí, ETA, token vào cửa | Hàng đợi phân tán, admission control, SSE/WebSocket hàng triệu kết nối |
| 5 | **Inventory & Seat Hold** ⭐ | Vé không chỗ ngồi (theo số lượng) + vé có ghế (chọn ghế, hold TTL, best available) | Lõi performance: contention, Redis Lua, chia kho thành bucket, khoá theo ghế |
| 6 | Order & Checkout | Đếm ngược giữ ghế, áp voucher, state machine đơn | Idempotency, saga, outbox |
| 7 | Payment (mock gateway) | Giả lập cổng: độ trễ, lỗi, webhook trùng/trễ, timeout | Retry + backoff, circuit breaker, đối soát |
| 8 | Promotion | Voucher số lượng có hạn | Kho nóng thứ hai, chống dùng mã hai lần |
| 9 | Ticket Issuance & Check-in | Vé QR có chữ ký số, gửi email; quét ở cổng, chạy được khi offline | Ký số, check-in idempotent, tải đỉnh lúc vào cửa, đồng bộ offline |
| 10 | Notification | Nhắc giờ mở bán, xác nhận đơn, báo vé được trả lại | Gửi hàng loạt, priority queue, giới hạn tốc độ gửi tới provider |
| 11 | Resale / Transfer *(mở rộng)* | Chuyển nhượng, chợ bán lại có trần giá | Chuyển quyền sở hữu nguyên tử, chống gian lận |
| 12 | Organizer Dashboard | Doanh thu, vé bán real-time | Kafka Streams/Flink, CDC (Debezium), CQRS |

## 5. State machine cốt lõi

**Ghế:** `AVAILABLE → HELD (TTL 10') → SOLD`; `HELD → AVAILABLE` (hết hạn / huỷ); `SOLD → AVAILABLE` (hoàn vé / bán lại).

**Đơn:** `PENDING → RESERVED → PAYMENT_PROCESSING → CONFIRMING → PAID → TICKET_ISSUED` (`CONFIRMING`: tiền đã về, chờ inventory xác nhận, ADR-0016);
nhánh phụ: `EXPIRED`, `CANCELLED`, `PAYMENT_FAILED`, `REFUNDED`.

Mọi chuyển trạng thái phải idempotent và chịu được xử lý lặp lại.

## 6. Invariant bắt buộc (kiểm tra sau mỗi lần load test)

1. Không oversell: `số vé đã bán + số đang giữ + số còn lại == tổng kho ban đầu`; một ghế không bao giờ thuộc hai đơn.
2. Mỗi user không vượt giới hạn mua của đợt bán; request trùng không tạo đơn trùng (unique `(user_id, sale_id, ...)` + idempotency key).
3. Hold/đơn hết hạn thanh toán phải trả vé lại kho.
4. Không có đơn nào được ghi nhận thanh toán hai lần.
5. Redis và DB khớp nhau sau đối soát.

## 7. Lộ trình

| Giai đoạn | Nội dung | Ước lượng |
|---|---|---|
| **P1 Nghiệp vụ lõi** | Catalog, vé không chỗ ngồi, đơn, mock payment, UI tối giản | 3–4 tuần |
| **P2 Tiến hoá hiệu năng** | v0 ngây thơ (SELECT rồi UPDATE → tái hiện oversell) → v1 `SELECT … FOR UPDATE` → v2 `UPDATE … WHERE stock > 0` → v3 Redis Lua + Kafka + worker ghi DB; benchmark mỗi bước | 3–4 tuần |
| **P3 Vé có ghế** | Seat map, hold TTL, best available, cập nhật trạng thái ghế real-time cho người đang xem | 3 tuần |
| **P4 Đợt bán & phòng chờ** | Presale, Verified Fan bốc thăm, virtual queue, chống bot | 3 tuần |
| **P5 Tách service** | Tách Inventory + Queue, saga/outbox, Kafka, đối soát | 3 tuần |
| **P6 Sau khi bán** | Vé QR, check-in offline, notification, voucher | 3 tuần |
| **P7 Vận hành** | Dashboard real-time (CDC + stream), chaos test, tối ưu chi phí | 2–3 tuần |
| Mở rộng | Resale, dynamic pricing, multi-region | tuỳ chọn |

P1–P3 xong đã đủ làm dự án CV; phần sau là cộng thêm.

## 8. Kịch bản load test mục tiêu

1. **Mở bán tour lớn:** 50.000 vé có ghế, 500.000 user ảo vào phòng chờ trong 60 giây.
2. **Tranh ghế:** 10.000 user cùng giữ 200 ghế VIP.
3. **Bão callback thanh toán:** webhook trùng / trễ 30 giây → không đơn nào thanh toán hai lần.
4. **Giờ mở cổng:** 40.000 lượt quét trong 30 phút, 10% máy quét offline.
5. **Chaos:** tắt Redis primary, tắt worker giữa chừng → invariant vẫn đúng.

Số liệu cần ghi: throughput, p50/p95/p99, tỉ lệ lỗi, CPU, connection pool, số query DB/giây.
Mục tiêu tham khảo: p99 API giữ ghế/đặt chỗ < 200ms, không sập khi đỉnh, DB không bị dồn.

## 9. Các điểm dễ sai cần thiết kế từ đầu

- Redis trừ kho OK nhưng gửi Kafka lỗi → vé "mất". Cần outbox / bù trừ / job đối soát.
- Consumer nhận trùng message → unique constraint ở DB + consumer idempotent.
- Lệch đồng hồ giữa server → giờ mở bán lấy theo server, không tin client.
- Chia kho thành bucket → còn vé lẻ ở bucket này khi bucket khác hết → gom lại hoặc thử bucket khác.
- Seat hold hết hạn: dùng TTL Redis + sweeper ở DB, không dựa vào một cơ chế duy nhất.

## 10. Tiến độ

### Đã xong (phiên 2026-12-21)

1. Chốt §2.
2. Design doc: `docs/design/01-data-model.md`, `02-api.md`, `03-sequences.md`; ADR 0001–0004 trong `docs/adr/`.
3. Repo khung P1:
   - `compose.yaml`: Postgres 18 (pg_stat_statements), Redis 8, Redpanda, postgres-exporter, Prometheus, Grafana;
     profile `app` (app trong container 2 CPU/1 GB), profile `loadtest` (k6). Cổng host 5xxxx (6379 trên máy đã bị chiếm).
   - Flyway `V1__initial_schema.sql`: toàn bộ bảng theo data model.
   - Module `shared`, `catalog` (admin tạo venue/event/suất + khởi tạo kho; API đọc), `inventory`
     (hold vé đứng với chiến lược cắm được `GaReservationStrategy`, huỷ hold, sweeper theo lô, `GET /api/admin/invariants/{perfId}`).
   - Test: `ModularityTests` (Modulith verify), `GaHoldIntegrationTests` (idempotency, sold-out, sweeper) — 6/6 pass.
   - `k6/oversell-ga.js`, `scripts/check-invariants.sql`, dashboard Grafana "Ticketing — Overview".
4. **v0 tái hiện oversell**: 1.000 vé, 5.000 user, 200 VU → ~5.000 hold, oversold ~4.000 ở mọi lần chạy.
   Chi tiết + phân tích: `docs/benchmarks/2026-12-21-p1-v0-oversell.md`.

### Đã xong (phiên 2026-12-21, phần 2 — P2 v1/v2)

- `V1_SELECT_FOR_UPDATE`, `V2_CONDITIONAL_UPDATE` (mặc định mới), migration `V2__ga_available_non_negative.sql`.
- `GaReservationConcurrencyTests`: 300 luồng / 50 vé, v1 & v2 bán đúng 50. Tổng 10 test pass.
- `scripts/bench-ga.sh` (+ `bench_enrich.py`, `bench_summary.py`): restart app theo chiến lược, warm-up, 3 lần đo, gộp
  invariant / pg_stat_statements / checkpoint / Prometheus.
- Kết quả: `docs/benchmarks/2026-12-21-p2-v1-v2.md`, ADR-0005. Tóm tắt: v1, v2 đúng; khi còn vé v1 ≈ v2 ≈ 1.000 hold/s
  (trần do giữ lock dòng nóng tới commit); khi hết vé v2 nhanh hơn ~13%, chờ lock ít hơn ~2,7×.

### Đã xong (phiên 2026-12-21, phần 3 — P2 v2b)

- `V2B_LOCK_LATE` (INSERT hold trước, trừ kho là câu cuối trước COMMIT) và `V2B_LOCK_LATE_PRECHECK`
  (thêm `SELECT available` không lock ngoài transaction để từ chối nhanh) — **mặc định mới** (ADR-0006).
- `HoldServiceConcurrencyTests`: toàn luồng tạo hold dưới tranh chấp, không để lại hold rác khi rollback. Tổng 17 test pass.
- Kết quả: `docs/benchmarks/2026-12-21-p2-v2b-lock-late.md`. Median req/s — A (còn vé): v2 1.114, v2b 1.827, v2b+precheck 1.591;
  B (90% hết vé): v2 4.717, v2b 1.693, v2b+precheck 6.950.
- Hạ tầng: `restart: unless-stopped`; `bench-ga.sh` tự bật hạ tầng (máy từng khởi động lại giữa phiên làm mất Prometheus).

### Làm việc nhiều máy (2026-12-21)

- `CLAUDE.md` (Claude Code tự nạp mỗi session): quy trình đầu/cuối phiên, quy ước, bẫy đã gặp.
- `.env` riêng từng máy (cổng, `MACHINE_LABEL`), mẫu ở `.env.example`; app trên host, compose và bench script đều đọc.
- Gradle tự tải JDK 25 (foojay resolver). Mỗi batch benchmark có `machine.json`.

### Đã xong (phiên 2026-12-22 — P2 v2c)

- `V2C_BUCKETED` (migration `V3__ga_inventory_bucket.sql`): chọn bucket trước transaction, gom vé lẻ khi cần,
  trả kho về đúng bucket. Tổng 22 test pass.
- Kết quả: `docs/benchmarks/2026-12-22-p2-v2c-buckets.md`, ADR-0007 (cách làm; không đổi mặc định).
  Median req/s khi còn vé: Postgres 2 CPU — v2b 1.165, 16 bucket 1.139 (trần là CPU Postgres);
  Postgres 4 CPU — v2b 2.558, 4 bucket 4.461, 16 bucket 5.561.
- `bench-ga.sh`: nhận `V2C_BUCKETED:<số bucket>` và `POSTGRES_CPUS`; chờ sweeper dọn xong trước khi đo;
  sửa lỗi dừng khi `.env` có `UID`, và lỗi nhận nhầm container cũ.

### Đã xong (phiên 2026-12-22 — P2 v3, hết các bước v0 → v3)

- `V3_REDIS_KAFKA`: Lua trừ kho + ghi event → `EventRelay` → Kafka → `LedgerWriter` ghi DB theo lô → `StockReconciler`.
  ADR-0008. Tổng 29 test pass.
- Kết quả: `docs/benchmarks/2026-12-22-p2-v3-redis-kafka.md`. Median req/s — còn vé: v2b 1.129, v2c 1.222, v3 5.271;
  bán vượt cung: 6.755 / 5.097 / 10.663. v3 trả 201 trước khi hold vào Postgres.
- `kill -9` app giữa lúc bán: không mất hold. Chưa thử Redis/Redpanda chết và nhiều instance (kịch bản 5, P7).
- Chiến lược mặc định vẫn là `V2B_LOCK_LATE_PRECHECK`.

### Đã xong (phiên 2026-12-22 — P1 `campaign`)

- Module `campaign`: đợt bán `GENERAL`, giới hạn vé mỗi user, trả quota khi huỷ/hết hạn; chạy với mọi chiến lược v0–v3.
  Migration `V4__sale_phase_no_overlap.sql`, ADR-0009. Tổng 53 test pass.
- **Suất diễn phải có đợt bán đang mở mới giữ được vé** (`403 sale-not-open`). `k6/lib/setup.js` đã tự tạo đợt bán.
- v3: key Kafka đổi sang `performanceId`; event mang thêm `salePhaseId`.
- Chi phí (`docs/benchmarks/2026-12-22-p1-campaign-cost.md`), median req/s trước → sau: v2b 1.225 → 769 (−37%, chưa rõ
  hết nguyên nhân); v3 1.984 → 2.034 (trong mức nhiễu).

### Đã xong (phiên 2026-12-22 — P1 `order`)

- Module `order`: checkout từ hold, xem/huỷ đơn, hết hạn, ân hạn 2 phút khi đang trả tiền; chạy với v2b và v3.
  Migration `V5__hold_order_id.sql`, ADR-0010. Tổng 75 test pass.
- `OrderApi` (`startPayment`, `paymentSucceeded`, `paymentFailed`) đã có và đã test, nhưng **chưa có HTTP nào gọi tới**: qua API,
  đơn dừng ở `RESERVED` cho tới khi có `payment`.
- Invariant mới `orderMismatches` (vé đã bán ↔ đơn đã trả tiền).

### Đã xong (phiên 2026-12-22 — P1 `payment`)

- Module `payment`: mở giao dịch, webhook có chữ ký và chống trùng, đối soát webhook mất, hoàn tiền; cổng giả lập
  `payment.mockgateway`. Migration `V6__payment_refund_and_mock_gateway.sql`, ADR-0011. Tổng 96 test pass.
- Luồng P1 đã thông từ đầu tới cuối: giữ vé → checkout → trả tiền → đơn `PAID`.
- Kịch bản 3 (bão callback), 3.000 đơn, chạy với v2b và v3: tiền thu = đơn `PAID`, 0 vi phạm
  (`docs/benchmarks/2026-12-22-p1-payment-storm.md`, `scripts/bench-payment-storm.sh`).

### Đã xong (phiên 2026-12-22 — hết P1)

- `GET /api/events`: danh sách, phân trang bằng con trỏ.
- Đối soát thanh toán hỏi cổng song song (`job-concurrency: 8`): một vòng 600 giao dịch từ 33,4 s còn 4,3 s.
- **P1 và P2 đã xong.** Tổng 101 test pass. UI không nằm trong P1 (§2).

### Đã xong (phiên 2026-12-22 — P3)

- Giữ ghế (`seatIds`, được hết hoặc không được gì), chọn ghế tự động (`bestAvailable`), `/seat-map` tĩnh có `ETag`, `/availability`
  động, SSE cho người đang xem. Chạy với v2b và v3; ghế luôn ghi Postgres. Migration `V7__seat_position.sql`, ADR-0012. Tổng 135 test pass.
- **`/availability` đổi định dạng**: từ mảng sang object `{ ga, unavailableSeatIds, ... }`.
- Kịch bản 2 (`scripts/bench-seats.sh`, `docs/benchmarks/2026-12-22-p3-seats.md`): 0 ghế bán trùng. Ba cách khoá ngang nhau, ~1.000 req/s;
  có precheck thì 1.700–4.200 req/s. p99 < 200 ms chưa đạt. 2.000 người xem nhận thay đổi sau tối đa 1,5 giây.

### Đã xong (phiên 2026-12-22 — P4)

- `campaign`: presale và Verified Fan dùng chung một bảng quyền vào (`sale_phase_access`); bốc thăm có seed cam kết trước. Migration `V8`, ADR-0013.
- Module `waitingroom`: hàng đợi Redis, vé vào cửa ký HMAC (`X-Queue-Pass`). Migration `V9`, ADR-0014.
- Module `identity`: đăng ký/đăng nhập, JWT, rate limit theo user và IP. Migration `V10`, ADR-0015.
  **Compose để `TRUST_USER_HEADER=true`, `RATE_LIMIT_ENABLED=false` cho benchmark**; app in cảnh báo DEV MODE. Tổng 154 test pass.
- Kết quả (`docs/benchmarks/2026-12-22-p4-waiting-room.md`): ~495.000 người vào hàng trong 60 giây, 0 lỗi. Với 5.000 người tranh 200 ghế, phòng chờ
  hạ p99 giữ ghế (1.616–3.980 → 150–607 ms) nhưng tổng thời gian dài hơn và app tốn CPU hơn. Chi phí rate limit chưa kết luận được.
- Lỗi cũ lộ ra và đã sửa: mọi job `@Scheduled` chạy chung một luồng nên sweeper dọn lâu làm phòng chờ, bốc thăm, đối soát đứng (`SchedulingConfig`).
- Redis chết vì đầy RAM giữa lúc đo; hai lượt đếm được không mất hold. Đã thêm volume `redisdata`, `REDIS_MEMORY` (mặc định 1536m), trả 503 khi Redis đang nạp.
  **Máy khác: lần `docker compose up -d` đầu tiên sau khi pull sẽ tạo lại Redis và mất dữ liệu Redis cũ** (container cũ không có volume). Hold v3
  còn hiệu lực ở máy đó sẽ lệch; tạo suất diễn mới để đo.

### Đã xong (phiên 2026-12-22 → 23 — P5)

- Một image, ba vai `core` / `inventory` / `queue` sau gateway nginx (`docker compose --profile split up -d --build`), mỗi vai một DB. **Monolith vẫn là
  mặc định.** Saga "tiền về → bán vé" qua outbox + Kafka, có đối soát. ADR-0016, sơ đồ ở `docs/design/03-sequences.md` §4. Tổng 180 test pass.
- Monolith khởi động lần đầu sau khi pull sẽ chạy migration V11, V12.
- Kết quả (`docs/benchmarks/2026-12-23-p5-split.md`), cùng 2 CPU: v3 ~9.400 → ~3.200 hold/s (inventory thêm 1 CPU thì ~8.900), v2b ngang nhau. Người xem
  sự kiện trong bão: p50 93–380 → 1–2 ms (v2b). Giết inventory/core lúc tiền đang về: tiền = vé ở cả 4 lần.
- Lỗi lộ ra khi đo và đã sửa: hết RAM/heap, hai bản ghi đè Redis/topic của nhau, message hỏng làm kẹt partition, hai đồng hồ khi thu hồi vé, `queue` chết
  thì `inventory` không khởi động lại được.
- `docs/benchmarks/raw/20261222-split-discarded/`: không dùng để so sánh monolith với bản tách, chỉ là bằng chứng cho phần JIT.

### Đã xong (phiên 2026-12-23 — P6)

- Module `promotion` (voucher, ADR-0017), `ticketing` (vé QR ký Ed25519, soát vé online và offline, ADR-0018), `notification` (hàng đợi email có ưu tiên,
  nhắc giờ mở bán, báo có vé trả lại, ADR-0019). Email chỉ là giả lập (`/mock-mail`). Tổng 210 test pass. Migration `V13`.
- **Đơn đã trả tiền giờ đi tiếp `PAID → TICKET_ISSUED`** trong khoảng nửa giây; code và script hỏi "đã trả tiền chưa" phải tính cả hai.
- Kết quả (`docs/benchmarks/2026-12-23-p6-after-sale.md`): kịch bản 4 với 40.000 vé, quét p99 22 ms; 240 bản sao lọt qua máy offline, server tìm ra đủ.
  Thư báo vé p50 72 ms giữa đợt 10.000 thư (xếp chung hàng: 15 giây). Voucher nóng làm số đơn/giây giảm ~60% khi Postgres có 2 CPU.
- **Máy khác: lần đầu chạy bản này, job sẽ phát vé và gửi thư giả lập cho mọi đơn `PAID` cũ trong DB dev.** Đã thử trên bản sao DB dev
  của máy chính: 5.397 đơn có vé sau 7 giây, thư cần khoảng 30 giây ở tốc độ mặc định; tránh đo lúc đó.

### Đã xong (phiên 2026-12-23 — P7, hết lộ trình có số thứ tự)

- **Dashboard cho ban tổ chức** (ADR-0020): Debezium → Kafka Streams → service `dashboard`, không đọc Postgres. `scripts/dashboard.sh up`, rồi mở
  http://localhost:58081/dashboard. Migration `V14` (`orders.paid_at`, `cdc_heartbeat`). Tổng 220 test pass.
- **Kịch bản 5, chaos** (ADR-0021, `scripts/chaos.sh`): 14 kịch bản, invariant đúng ở tất cả. Tìm ra và đã sửa 5 lỗi thật, nặng nhất: v3 trả vé đã bán về kho khi Redis failover;
  máy Redis hoặc Postgres biến mất thì app hay job nền đứng mãi.
- **Chi phí** (`scripts/bench-cost.sh`): khoảng 18 giây CPU cho 1.000 đơn; gỡ phần chạy của Spring Modulith, bớt ~120 MB RAM mỗi JVM.
- Kết quả: `docs/benchmarks/2026-12-23-p7-dashboard.md`, `-chaos.md`, `-cost.md`. 10 người xem dashboard bằng SQL làm số đơn/giây giảm ~80%; qua CDC gần như không đổi, trễ ~1,5 giây.
- **DB dev ở máy chính vẫn ở V12**: chạy app một lần (V13–V20) rồi mới bật dashboard; lần đó job sẽ phát vé và gửi thư giả lập cho đơn cũ (xem P6).
- **Máy khác, sau khi pull:** `docker compose up -d` để Postgres nhận `max_slot_wal_keep_size` (thêm `docker compose restart postgres` nếu container không được tạo lại).

### Đã xong (phiên 2026-12-23 — mở rộng: bán lại vé)

- Module `resale` (ADR-0022), migration `V15`: đăng bán không quá số tiền đã trả, giữ vé rẻ nhất hoặc đúng một tin, trả tiền qua đúng đường webhook/đối soát/hoàn tiền của
  đơn thường (`PaymentTarget`), vé cũ `REISSUED` + vé mới trong một transaction, trả tiền người bán 24 giờ sau buổi diễn. Tổng 237 test pass.
- Người chờ vé (`restock-watch`) được báo cả khi có vé bán lại, kể cả sau khi đợt bán đã hết; danh sách chờ chỉ bị xoá khi buổi diễn bắt đầu.
- Invariant mới `resaleMismatches`. Dashboard bỏ qua vé `REISSUED`.
- Kết quả (`docs/benchmarks/2026-12-23-resale.md`): ai cũng bấm tin rẻ nhất thì mỗi người thử trung bình 32 lần; để server chọn thì một lần, ~1.100 vé/giây so với ~115.

### Đã xong (phiên 2026-12-23 — mở rộng: giá động)

- Module `pricing` + bảng giá theo thời gian ở `catalog` (ADR-0023), migration `V16`: giá chốt lúc **giữ vé**, trả giá thấp nhất trong 60 giây trước đó; giá mới có hiệu lực sau 2 giây
  nên giá của quá khứ không bao giờ đổi; thuật toán so tốc độ bán với tốc độ cần có để hết vé đúng hạn. Tổng 285 test pass.
- Giá đã ra khỏi `/seat-map`, sang `GET /api/performances/{id}/prices`. Invariant mới `priceMismatches`.
- Kết quả (`docs/benchmarks/2026-12-23-dynamic-pricing.md`, người mua là mô hình giả định): vé nóng thu +35%, vé ế thu −19%; không ai trả nhiều hơn giá đã thấy; không thấy chi phí thêm.

### Đã xong (phiên 2026-12-23 → 24 — mở rộng: nhiều vùng)

- Module `region` (ADR-0024), migration `V17`, stack hai vùng `compose.regions.yaml` + `scripts/region.sh`. Mỗi suất diễn thuộc một cụm có một vùng chủ và một bản sao; ID mang số cụm;
  đọc công khai tại chỗ; chỉ chờ vùng kia trước khi nhận tiền, cho xem QR, chuyển tiền ra. **Mặc định vẫn là một vùng** (`ticketing.region.cell=0`), không có gì đổi. Tổng 315 test pass.
- Kết quả (`docs/benchmarks/2026-12-24-multi-region.md`): vùng chủ chết hoặc mạng đứt, 0 khách mất tiền (sao chép kiểu thường: 26 và 119). Chờ ở mọi COMMIT thì dòng kho nóng còn
  ~5 vé/giây thay vì ~540. Vùng phụ chết thì ngừng nhận tiền cho tới khi người trực gõ `alone`.
- Năm lỗi thật tìm thấy nhờ phá cả hệ thống, nặng nhất: `rejoin` xoá nhầm vùng chủ mới; app không biết mình đã lên làm chủ.
- `@EnableScheduling` đã chuyển vào `region.internal.RegionConfig`: job chỉ chạy khi database là chủ.

### Đã xong (phiên 2026-12-24 — đối chiếu với sao kê của cổng thanh toán)

- Bù chỗ hở lớn nhất của nhiều vùng (ADR-0025, migration `V18`): mỗi giờ so sổ của ta với sao kê của cổng, cả hai chiều, cả tiền trả người bán lại. Khoản cổng đã thu mà ta chưa ghi thì tự
  ghi nhận; khoản lệch khác nằm ở `/api/admin/payment-issues`, **hoàn tiền phải do người trực duyệt**. Tổng 337 test pass.
- Kết quả (`docs/benchmarks/2026-12-24-gateway-statement.md`): phá vùng ở chế độ không chờ, tìm ra đúng 21 và 126 khách mất tiền mà k6 đếm được, hoàn hết; ở chế độ đang dùng thì 0 khoản lệch.
  1 triệu giao dịch: ~15 giây lúc máy rảnh; chạy giữa lúc bán thì p99 giữ vé tăng ~60 ms và đối chiếu chậm ~6 lần.
- Sau khi chuyển vùng thật: chạy `POST /api/admin/statement-checks` rồi mới xem danh sách và duyệt hoàn.

### Đã xong (phiên 2026-12-24 — huỷ, dời suất diễn và trả vé)

- Module `changes` (ADR-0026), migration `V19` (core), `V20` (inventory). Huỷ: một transaction nhỏ ngừng bán ngay, job hoàn tiền từng lô 500 đơn, giết app lúc nào cũng làm tiếp được, cả chợ bán lại.
  Dời: vé giữ nguyên, tự mở cửa sổ trả vé không mất phí. Trả vé: từng vé một, hoàn một phần, vé về kho bán lại được. Tổng 391 test pass.
- **Đơn đã phát vé giờ có thể thành `REFUNDED`**, và `payment` có thể hoàn một phần (`refund`, `refund_requested`, `refunded`). Invariant mới `changeMismatches`. Doanh thu là `total_amount - refunded_amount`.
- Kết quả (`docs/benchmarks/2026-12-24-cancel-and-returns.md`): huỷ 50.000 đơn, cổng nhận đủ lệnh hoàn sau ~93 giây; giết app hai lần giữa chừng, 0 khoản hoàn hai lần. Suất khác đang bán không mất đơn nào
  nhưng p99 từ ~27 lên 280–602 ms. Trả vé dồn dập: ~230 vé/giây, trần là CPU Postgres.
- **SSD của máy chính tự chậm từng đợt** (fsync 0,6 → 10–29 ms, cả khi không tải) làm mọi số đo ghi xấu đi nhiều lần. `scripts/bench_fsync.py` đo được chuyện này; `bench-cancel.sh` đợi ổ tốt rồi mới đo.
  Các script cũ chưa có bước đó.
- **Máy đang chạy dashboard, sau khi pull:** cột mới nằm trong `infra/debezium/connector.json`, nên chạy `scripts/dashboard.sh down` rồi `up`.

### Đã xong (phiên 2026-12-24 — Redis đầy)

- `maxmemory` = nửa RAM container, tính trong `infra/redis/start.sh` (ADR-0027). Đầy thì từ chối hold mới và người mới vào hàng đợi (503); checkout, trả tiền, trả vé, ghi sổ vẫn chạy
  nhờ cờ `allow-oom`. Tổng 395 test pass.
- Kết quả (`docs/benchmarks/2026-12-24-redis-full.md`): trước đây Redis bị giết và có lượt 25 khách trả tiền mà kẹt vé; giờ 0. Chỉ đặt `maxmemory` mà không sửa code thì không ai trả tiền được lúc đầy.
- Kịch bản mới `v3:redis-full` trong `scripts/chaos.sh`. **Máy khác sau khi pull:** `docker compose up -d redis` để nhận cấu hình mới (dữ liệu giữ nguyên).

### Đã xong (phiên 2026-12-24 — cảnh báo Redis sắp đầy)

- `redis-exporter`, luật cảnh báo `infra/prometheus/alerts.yml` (có test bằng promtool), hai panel mới trên dashboard Grafana. Không đổi code Java.
- Kết quả (`docs/benchmarks/2026-12-24-redis-alert.md`): ở 9.400 hold/giây, cảnh báo theo đà tăng đến trước lúc đầy 73 giây (ngưỡng 80%: 18 giây); nới RAM theo hướng dẫn trong cảnh báo thì
  không hold nào bị từ chối. **Máy khác sau khi pull:** `docker compose up -d`, rồi `docker compose restart grafana`.

### Đã xong (phiên 2026-12-28 — hold đã xong sớm rời Redis)

- v3: hold đã trả, hết hạn hay đã bán rời Redis 10 giây sau khi vào Postgres (ADR-0027 mục 7). Tổng 397 test pass.
- Kết quả (`docs/benchmarks/2026-12-28-redis-release.md`): Redis 64 MB trước đây đầy ở 130.000 hold và nghỉ 75 giây vẫn không bán lại được; giờ nhận 157.000 mà không đầy, nghỉ xong RAM còn 23 MB.
- **Có một lượt chaos xấu chưa giải thích được:** `v3:redis-failover-kafka-down` mất 612 hold và kho Redis lệch mãi (không ai mất tiền). Lặp 15 lần sau đó đều đúng. `chaos.sh` giờ lưu log
  khi hệ thống không yên lại; gặp lại thì xem file `.log` trong batch.

### Đã xong (phiên 2026-12-28 — 500.000 người cùng hỏi tiến độ hàng đợi)

- Quanh giờ mở, app hẹn giờ hỏi lại theo chỗ đứng trong hàng (`ticketing.waiting-room.asks-per-second`); gateway cache `/queue/progress` 1 giây (ADR-0014 mục 7, 8). Tổng 398 test pass.
- Kết quả (`docs/benchmarks/2026-12-28-queue-crowd.md`): chờ câu trả lời lúc mở bán p50 7–9 giây → dưới 0,1 giây. Đổi lại, người cuối hàng biết số thứ tự sau 100 giây thay vì 33 giây.
- Gateway và `edge` (nhiều vùng) từng chạy 8 worker nginx trên 1 CPU, chỉ đạt ~1/3 khả năng; đã sửa cả hai. Đo lại bản tách với v3: chỉ nhanh thêm 3–6%, kết luận P5 giữ nguyên.
- 500.000 người tự vào hàng trong 60 giây trước giờ mở (kịch bản 1 của §8, phần phòng chờ): chờ câu trả lời p99 ~0,3 giây, còn dư ~30% CPU. Dồn vào 30 giây thì sát trần 2 CPU, p99 ~3 giây, không lỗi.

### Đã xong (phiên 2026-12-28 → 29 — nhiều instance cho `queue`)

- `QUEUE_REPLICAS=3 QUEUE_ASKS_PER_SECOND=... docker compose --profile split up -d`. Code Java không đổi; sửa ở gateway (`least_conn`, hỏi instance khác khi không trả lời) và Prometheus (mỗi instance một target). 398 test pass.
- Kết quả (`docs/benchmarks/2026-12-29-queue-instances.md`): dừng, giết, treo từng instance giữa giờ mở với 3 instance: 0 lỗi, chờ lâu nhất 7 giây (gateway cũ: 3.432 lỗi, 103 giây).
- **Sửa một lỗi do `3296bb4` gây ra:** gateway và `edge` còn 1 worker nên chỉ mở được 1.024 file; đã nâng. **Máy khác sau khi pull:** `docker compose restart prometheus`, tạo lại gateway nếu đang chạy bản tách.

### Đã xong (phiên 2026-12-29 — nhiều instance cho `inventory`)

- `INVENTORY_REPLICAS=3 INVENTORY_DB_POOL=7 GA_STRATEGY=V3_REDIS_KAFKA docker compose --profile split up -d`. Lúc đó chỉ dùng được với v3; v2b xem mục dưới. Tổng 400 test pass.
- Kết quả (`docs/benchmarks/2026-12-29-inventory-instances.md`), v3, dừng/giết/treo từng instance: 58.233 lần giữ vé lỗi và có lúc đứng hẳn → 6–57 lỗi, tốc độ gần như không đổi. Tiền, đơn, vé khớp ở mọi lượt.
- v2b: 3 instance × 20 kết nối chậm đi một nửa so với 1 instance; một instance treo là không ai giữ được vé.
- Mọi kết nối Postgres có `idle_in_transaction_session_timeout` 3 giây (ADR-0021 mục 7), cả monolith. Mất phiên DB giữa transaction giờ trả 503 thay vì 500.
- **Có một lượt v3 sập chưa rõ vì sao** (báo cáo mục 4), nghi ổ đĩa.
- **Máy khác sau khi pull:** `docker compose restart prometheus`; đang chạy bản tách thì tạo lại cả `core`, `queue`, `inventory` và gateway (địa chỉ `inventory` đã đổi).

### Đã xong (phiên 2026-12-29 — tài liệu hướng dẫn)

- `docs/huong-dan.md`: giải thích toàn bộ hệ thống cho người mới, kèm phần mua thử một tấm vé (đã chạy thật trên stack tạm). Đổi hành vi, API hay mặc định nào có nhắc ở đó thì sửa cả file này.

### Đã xong (phiên 2026-12-29 — v2b gửi `UPDATE` và `COMMIT` chung một lượt)

- Chiến lược mới `V2B_COMMIT_TOGETHER` (ADR-0006, phần bổ sung), **từ nay là mặc định**; các script đo dùng nó thay cho `V2B_LOCK_LATE_PRECHECK`. Không cần migration. Tổng 410 test pass.
- Kết quả (`docs/benchmarks/2026-12-29-v2b-commit-together.md`), 3 instance, dừng/giết/treo từng cái: 10.486 và 34.738 lần giữ vé lỗi → 4 và 4. Database cách app 1 ms: ~390–460 → ~1.400 vé/giây; cùng máy thì ngang nhau.
- `DB_RTT_MS=1 scripts/bench-ga.sh` đo với database ở xa.
- 5/12 lượt cùng máy chậm hẳn, ở cả hai bản: rất có thể do SSD (xem phiên 30/12).

### Đã xong (phiên 2026-12-29 — nhiều instance cho `core`)

- `CORE_REPLICAS=3 CORE_DB_POOL=7 docker compose --profile split up -d` (ADR-0016 mục 9). Code Java không đổi; sửa gateway, địa chỉ nội bộ của `core` (cổng 8082 của gateway) và Prometheus. 410 test pass.
- Kết quả (`docs/benchmarks/2026-12-29-core-instances.md`), dừng/giết/treo từng instance: 3.457 và 4.840 lần gọi lỗi → 13 và 21. Tiền, đơn, vé khớp ở mọi lượt. Bản cũ sập lúc instance **quay lại** với JVM nguội, không phải lúc mất nó.
- 2 instance bán nhanh gấp 2–3 lần 1 instance; instance thứ ba không nhanh thêm vì Postgres 2 CPU chạm trần. Lúc một instance bị treo, tốc độ có lúc còn ~70%, có người chờ 12 giây.
- **Máy khác sau khi pull:** `docker compose restart prometheus`; đang chạy bản tách thì tạo lại cả `core`, `queue`, `inventory` và gateway (địa chỉ `core` đã đổi).

### Đã xong (phiên 2026-12-29 — mất nguyên một máy, nhiều instance cho cả ba service)

- `CORE_REPLICAS=3 INVENTORY_REPLICAS=3 QUEUE_REPLICAS=3 CORE_DB_POOL=7 INVENTORY_DB_POOL=7 docker compose --profile split up -d` (ADR-0016 mục 10). Code Java không đổi.
- Kết quả (`docs/benchmarks/2026-12-29-all-instances.md`), dừng/giết/treo cả máy, v2b và v3: 7–80 lần gọi lỗi mỗi lượt, không ai bỏ cuộc, tiền, đơn, vé khớp. 3 máy bán nhanh gấp ~3 lần 1 máy (151–186 so với 47–70 đơn/giây); v3 không nhanh hơn v2b.
- Đã sửa: `inventory` vừa bật lại có lúc từ chối giữ vé tới 12 giây vì hỏi trúng `queue` cũng đang bật. Giờ đi qua cổng 8083 của gateway.
- Hai container `pixel-canvas` khởi động lại vô tận ngày 29/12 (tới 17:03) làm sai bài đo dùng gần hết CPU (781 lỗi so với 48 khi đã dừng chúng). Chúng không phải lý do của các lượt chậm khác, xem phiên 30/12.
- **Máy khác sau khi pull:** đang chạy bản tách thì tạo lại `inventory` và gateway.

### Đã xong (phiên 2026-12-30 — vì sao có lượt đo chậm hẳn)

- **SSD của máy chính ghi nhanh được vài GB rồi sụp** (~4.200 → ~80 lần ghi/giây, không cần Postgres), rồi chập chờn vài phút. Báo cáo: `docs/benchmarks/2026-12-30-slow-disk.md`. `pixel-canvas` không phải thủ phạm: dừng nó rồi vẫn 2/6 lượt chậm.
- `bench-ga.sh` đánh dấu lượt trúng lúc ổ chậm và bỏ khỏi median; `bench-inventory-instances.sh` đợi ổ khoẻ rồi mới đo. Các script khác chưa có, trừ `bench-cancel.sh`. `scripts/bench_disk.py` đo riêng ổ đĩa.
- Batch cũ không ghi fsync nên không biết lượt nào đã dính.

### Đã xong (phiên 2026-12-30 — `queue` lúc quá tải)

- Quá tải làm phòng chờ gần như đứng: gateway gạch tên mọi instance `queue` trong khi chúng ngồi không. Đã thêm `max_conns=300` cho `queue` ở `infra/gateway/nginx.conf` (ADR-0014 mục 10).
- Kết quả (`docs/benchmarks/2026-12-30-queue-overload.md`): số người vào được hàng mỗi giây 358 → 3.498 với 2 instance, 355 → 1.748 với 1 instance. Mất từng instance vẫn 0 lỗi. Code Java không đổi.
- Giữ chỗ cho người lấy pass (`docs/benchmarks/2026-12-30-queue-reserve.md`): `max_conns` chia thành 100 cho người xin vào hàng và 200 cho người đã ở trong hàng, `QUEUE_ASKS_PER_SECOND` mặc định 1.500 → 750. Số người cầm pass trong
  30 giây đầu (~16.000 lượt): 7.159 → 12.843–14.393 với 1 instance, ~10.600 → ~14.400 với 2 instance. Đổi lại, người cuối hàng biết số thứ tự muộn gấp đôi, và lúc mất một instance có ~3% lượt bị bảo quay lại.
- Đã đính chính báo cáo quá tải: con số "chỉ 30% cầm được pass" là do k6 bắt người tới lượt chờ người khác, đo đúng thì ~63%.
- `bench-queue-crowd.sh` có thêm `VUS=` (số kết nối cùng lúc) và làm nóng JVM với 2 CPU, nên số của nó không so được với các batch trước.
- Log của gateway: quá tải ~80 giây từng ghi 1,32 triệu dòng (327 MB), giờ 1.841 dòng (0,26 MB), trần 100 MB. Lượt từ chối của `queue` chỉ ghi 1/1000, lỗi thật ghi đủ (báo cáo quá tải, mục 5). Container khác vẫn chưa có trần.
- **Máy khác sau khi pull:** đang chạy bản tách thì tạo lại gateway và queue.

### Đã xong (phiên 2026-12-30 — `inventory` và `core` với hàng nghìn kết nối)

- 2.000 kết nối làm cả hai service hết heap và chết giữa lúc bán. Đã sửa ở gateway (ADR-0016 mục 11): `max_conns` cho mỗi instance, và cửa riêng cho người đã giữ được vé. Code Java không đổi.
- Kết quả (`docs/benchmarks/2026-12-30-many-connections.md`): 5.000 kết nối thì không service nào chết, mọi người mua đều mua xong (trước: 0/600 và 181/599).
- Chưa rõ: mất một instance `core` lúc hết CPU thì số lượt phải gửi lại nhảy từ 5 tới 518 giữa các lần đo, nên chưa kết luận được giới hạn mới có làm nó kém đi không.
- Bài đo mới: `PART=crowd scripts/bench-inventory-instances.sh` (`SERVICE=core` cho đám đông xem sự kiện). `PART=scale` giữ vé với 400 kết nối nên một instance giờ có lượt bị từ chối: không so với số cũ.

### Đã xong (phiên 2026-12-30 — monolith với hàng nghìn kết nối, chỉ đo)

- `docs/benchmarks/2026-12-30-monolith-crowd.md`, `scripts/bench-monolith-crowd.sh`. Chịu được 5.000 kết nối, chết vì hết heap ở 10.000 và không tự bật lại (`app` không có `restart` trong `compose.yaml`).
- Với 2.000 người cùng giữ vé, một lượt mua mất 12,6 giây (p50) vì chung 20 kết nối Postgres. `max-connections` của Tomcat không giúp: người mua không vào được. **Chưa sửa.**

### Đã xong (phiên 2026-12-30 — monolith tự từ chối bớt)

- `shared/InFlightLimit` (ADR-0016 mục 12): đám đông 200, người đã giữ được vé 300 request cùng lúc, quá thì `503 too-busy`. Chỉ có ở monolith. `app` có `restart: unless-stopped`, heap 70% → 60%. Tổng 414 test pass.
- Kết quả (`docs/benchmarks/2026-12-30-monolith-limit.md`): 10.000 kết nối app sống cả năm lượt; 5.000 người cùng giữ vé thì một lượt mua (p50) từ 22,5 còn 3,6 giây.
- Heap 70% bị giết vì hết RAM của container, cả v2b (10.000 người xem) lẫn v3 (2.000 người giữ vé). Heap 60% thì không, nhưng v3 vẫn lên tới 976/1.024 MB.
- `bench-seats.sh`, `bench-waiting-room.sh` chạy với `CROWD_LIMIT=0`. Heap đổi nên số tuyệt đối của mọi bài đo monolith không so được với batch cũ.
- **Máy khác sau khi pull:** chạy lại `./gradlew bootJar && docker compose --profile app up -d --build app`.

### Đã xong (phiên 2026-12-31 — bản nhiều vùng với hàng nghìn kết nối)

- Cửa vào (`infra/region/edge.conf.template`) từ chối bớt đám đông: 200 request cùng lúc cho mỗi app (ADR-0024 mục 13). Code Java của app không đổi.
- Kết quả (`docs/benchmarks/2026-12-31-region-crowd.md`): 2.000–5.000 kết nối, trước đó app chết ở 3/4 lượt, giờ sống cả bốn; đám đông không còn tràn sang vùng kia.
- Bài đo mới: `PART=crowd scripts/bench-regions.sh`.

### Đã xong (phiên 2026-12-31 — những phần còn thiếu so với kế hoạch ban đầu)

Không đo hiệu năng ở phiên này, theo yêu cầu của user. Migration `V21`–`V24`. Tổng 441 test pass.

- **Trang mua vé** (`src/main/resources/static/`, app tự phục vụ ở `/`): đăng ký, phòng chờ, sơ đồ ghế cập nhật trực tiếp, trả tiền ở cổng giả lập, vé QR, tặng, bán lại, trả vé.
  Dữ liệu mẫu: `scripts/demo-data.py`. API mới `GET /api/tickets/mine`. Đã đi hết các luồng này bằng Chrome với hai người mua, cả khổ máy tính lẫn điện thoại; kịch bản đó chưa nằm trong repo.
- **Tặng vé** (module `transfer`, ADR-0028), **không để lại ghế lẻ** (ADR-0012 mục 9), **xác minh email** (ADR-0015 mục 6; tài khoản cũ coi như đã xác minh).
- **Circuit breaker cho cổng thanh toán** (ADR-0011) và cảnh báo `PaymentGatewayDown`.
- **Tracing** (ADR-0029): OpenTelemetry + Jaeger, mặc định tắt, nối liền qua outbox và Kafka.
- Sửa test lúc đỏ lúc xanh có từ trước: `ShowChangeFlowTests` (best available chọn ngẫu nhiên trúng ghế mà test khác cần).

### Đã xong (phiên 2026-12-31, phần 2 — các chỗ hở khi dùng thật)

Không đo, theo yêu cầu của user. Migration `V25`. Tổng 449 test pass.

- **Trang ban tổ chức** (`/admin.html`, cần quyền `ADMIN`): địa điểm, sự kiện, suất diễn, đợt bán, phòng chờ, giá và giá động, hạn trả vé, dời và huỷ, mã giảm giá, đối soát tiền, tài khoản.
  API mới `GET /api/admin/venues` và `GET .../waiting-room`; thiếu trường khi tạo thì trả 400 thay vì 500. Đã đi hết bằng Chrome, gồm huỷ suất diễn trong lúc app bị giết rồi mở lại.
- **Tài khoản** (ADR-0015 mục 7–9): đổi và quên mật khẩu, đăng xuất mọi thiết bị, khoá, cấp quyền; token bị thu hồi ở mọi service sau khoảng 2 giây. Admin đầu tiên lấy từ `ADMIN_EMAIL`.
- **Cảnh báo gửi qua email**: Alertmanager + Mailpit chạy cùng `docker compose up -d`. Luật mới `AppDown`, `PaymentIssuesOpen`. Thử giết app thật: 19 giây sau có thư.
- Đơn 0 đồng không qua cổng; huỷ suất thì đóng phòng chờ; thư cũ xoá sau 60 ngày; gateway bỏ `traceparent` của client; `PAYMENT_WEBHOOK_SECRET` vào được container.
- **Máy khác sau khi pull:** `docker compose up -d` để có thêm hai container, rồi `docker compose restart prometheus`.

### Đã xong (phiên 2026-12-31, phần 3 — sửa và xoá đợt bán)

Không đo, không có migration. Tổng 459 test pass.

- `PUT` và `DELETE /api/admin/performances/{id}/sale-phases/{id}`, chỉ khi còn hơn 10 giây mới mở (ADR-0009 mục 8–9). Bốc thăm: seed không đổi, đã có người đăng ký thì không xoá được (ADR-0013 mục 7).
- Dời đợt thì lời nhắc theo giờ mới, xoá đợt thì bỏ lời nhắc. Trang mua vé đang mở mà đợt bị dời thì vẽ lại đồng hồ khi server báo chưa mở bán.
- Sửa hai lỗi có từ trước, lộ ra vì test lúc đỏ lúc xanh:
  - Trả vé bấm hai lần đúng lúc job ghi nhận lệnh hoàn thì deadlock và trả 500. Job khoá ngược thứ tự; giờ khoá `payment` trước (`RefundLockTests`). Tiền và vé không sai, vì bản kia vẫn xong.
  - v3: đơn 0 đồng thanh toán ngay khi hold chưa vào Postgres thì nhận `503 hold-not-settled`; trang mua vé giờ tự gửi lại.
- Đã thử bằng Chrome. Còn hở: giờ mở của phòng chờ phải tự sửa theo; đợt bị xoá thì người đã đặt nhắc không được báo.

### Đã xong (phiên 2026-12-31, phần 4 — cảnh báo khi service hoặc người canh chết)

Không đo hiệu năng, không đổi code Java, không có migration.

- **Từng service chết đều có thư** (ADR-0030): `core`, `inventory`, `queue`, `gateway`, dashboard, một trong nhiều instance, Postgres, Redpanda. Cả bản tách chết thì một thư.
- **Container mới `watchdog`** (`infra/watchdog/`): Prometheus hoặc Alertmanager chết, hay cảnh báo không đi hết đường, thì gửi thư thẳng qua SMTP. Đặt `HEARTBEAT_URL` để được báo cả khi cả máy chết.
- `scripts/check-alerts.sh` giết từng thứ ở stack riêng: thư tới sau 21–40 giây, riêng `watchdog` chết 70 giây, mất nhịp tim khoảng 3 phút.
- Đổi hành vi: `AppDown` giờ nhắc trong 12 giờ (trước là 10 phút rồi báo "đã hết" dù app vẫn chết), và dashboard còn sống không che mất app đã chết.
- **Máy khác sau khi pull:** `docker compose up -d --force-recreate alertmanager watchdog && docker compose restart prometheus`. Đang chạy bản tách thì thêm `docker compose --profile split restart gateway`.

### Đã xong (phiên 2026-12-31, phần 5 — kết thúc sớm hoặc kéo dài đợt đang mở)

Không đo, theo yêu cầu của user. Migration `V26` (thêm một cột, tự chạy khi app khởi động). Tổng 464 test pass.

- `PUT` sẵn có nhận thêm đợt đang mở, nhưng chỉ `endsAt` được khác; giờ đã qua là đóng ngay. Đợt đã đóng thì không mở lại (`409 sale-phase-ended`). Trang ban tổ chức có ô giờ đóng và nút "Kết thúc ngay".
- v3: bộ đếm giới hạn mỗi người trong Redis hết hạn theo giờ đóng cũ, nên đợt được kéo dài thì người mua sớm nhận 201 cho vé vượt giới hạn rồi bị thu lại sau đó. Giờ từ 70 phút sau giờ đóng cũ,
  mỗi lần giữ vé hỏi thêm Postgres (ADR-0009 mục 11). Đợt không đổi giờ thì không hỏi. Chi phí của câu hỏi thêm này chưa đo.
- Trang mua vé đang mở sẵn thì thấy đợt vừa được kéo dài hoặc vừa đóng khi người mua bấm giữ vé. Đã thử bằng Chrome.
- Còn hở: kết thúc đợt không tắt phòng chờ; người đang mở trang chỉ biết giờ mới khi bấm.

### Đã xong (phiên 2026-12-31, phần 6 — mỗi ban tổ chức chỉ quản lý sự kiện của mình)

Không đo, theo yêu cầu của user. ADR-0031, migration `V27`. Tổng 477 test pass.

- Role `ORGANIZER` gắn với một ban (`organizer`), sự kiện thuộc về một ban qua `event.organizer_id`. Sự kiện có từ trước chưa thuộc ban nào nên chỉ admin quản lý, tới khi admin giao ở trang sự kiện.
- `/api/admin/**` mặc định chỉ admin; `@ForOrganizers` mở cho ban tổ chức, và interceptor so chủ của `eventId`/`performanceId`/`priceZoneId`. `OrganizerAccessTests` gọi thử mọi API từ danh sách của Spring.
- Chỉ admin: tài khoản, ban tổ chức, giao sự kiện, đối chiếu sao kê, duyệt hoàn khoản lệch, duyệt khoản trả người bán lại. Ban tổ chức tự huỷ được suất của mình.
- Giao hay thu lại sự kiện có tác dụng ngay; đổi quyền thì phiên cũ kết thúc sau khoảng 2 giây. Tài khoản `GATE` cũ vẫn quét mọi sự kiện, gắn với ban thì chỉ quét vé của ban đó.
- Đã thử bằng Chrome ở chế độ thật (`TRUST_USER_HEADER=false`), và dashboard với Debezium thật. Chế độ dev không kiểm tra quyền.
- **Máy khác sau khi pull:** đang chạy dashboard thì chạy `scripts/dashboard.sh down` rồi `up`; chỉ `up` thì sự kiện đã giao trước đó không có chủ ở dashboard.
- Còn hở: chưa đổi tên hay xoá được ban; bản nhiều vùng thì mỗi cụm có danh sách ban riêng.

### Đã xong (phiên 2026-12-31, phần 7 — đăng nhập hai lớp)

Không đo, theo yêu cầu của user. ADR-0032, migration `V28`. Tổng 488 test pass.

- Mã 6 số từ ứng dụng xác thực, bắt buộc với admin, tuỳ ý với người khác. Admin chưa bật thì API quản lý trả `403 two-factor-not-set-up`, và trang quản lý đưa thẳng tới chỗ cài.
- Mã dùng một lần, sai 5 lần thì chặn 15 phút và gửi thư. Mười mã dự phòng; hết thì admin khác gỡ. Đặt lại mật khẩu qua email vẫn cần mã.
- Khoá trong DB mã hoá bằng `TWO_FACTOR_KEY` (chạy thật phải đặt và cất). Đã thử cả luồng bằng Chrome ở chế độ thật; **chưa quét bằng ứng dụng thật trên điện thoại**.
- **Máy khác sau khi pull:** không phải làm gì ở chế độ dev. Ở chế độ thật thì admin phải cài hai lớp trước khi vào lại trang quản lý.
- Sửa `EdgeRoutingTests` hay đỏ ngẫu nhiên: lượt hỏi dò của test tự chiếm mất chỗ của đám đông giả. nginx không sai.
- Còn hở: không chống được trang giả mạo (cần passkey); token admin vẫn sống 12 giờ; chưa thử ở bản nhiều vùng.

### Đã xong (phiên 2026-12-31, phần 8 — ban tổ chức tự thêm người và máy quét)

Không đo, theo yêu cầu của user. ADR-0033, migration `V29`. Tổng 495 test pass.

- Trang quản lý có mục Nhân sự: mời người bằng email (quản lý hoặc soát vé), rút lời mời, gỡ người, thêm và tắt máy quét. Admin vào từ danh sách ban ở mục Tài khoản.
- Người được mời tự nhận ở trang Tài khoản; email chưa có tài khoản cũng mời được. Lời mời hết 7 ngày, và chết theo người mời khi người đó mất quyền.
- Máy quét không cần email: nhận tên đăng nhập và khoá một lần, chỉ quét vé của ban, không lấy được vé. Tắt là khoá hẳn.
- Đã thử bằng Chrome ở chế độ thật. Ai của ban tổ chức đang đăng nhập sẵn thì đăng nhập lại mới thấy mục Nhân sự.
- Chưa giải thích được: một lần trong các lượt thử bằng Chrome, bấm "Thêm máy" mà không ra kết quả; log app không có dòng `ERROR`, script lúc đó không ghi mã trả về. Khoảng 30 lần tạo khác đều được.
- Còn hở: ai quản lý được ban cũng gỡ được người khác, tranh chấp thì nhờ admin; gỡ người không tắt máy quét họ đã tạo.

### Đã xong (phiên 2026-12-31, phần 9 — trang soát vé trên điện thoại)

Không đo, theo yêu cầu của user. ADR-0034, không có migration. Tổng 497 test pass.

- `/gate.html`: đăng nhập bằng tài khoản máy quét, chọn suất diễn, quét QR bằng camera, hiện kết quả thật to kèm chỗ ngồi. Trang quản lý có đường dẫn sang (mục Soát vé và Nhân sự).
- Mất mạng vẫn mở được trang và soát tiếp; lượt quét nằm trong máy tới khi server nhận. Server treo quá 2,5 giây thì trang tự quyết, gửi bù không bị tính hai lần.
- API mới `GET /api/gate/performances`. Thư viện jsQR 1.4.0 để sẵn trong `static/vendor`.
- Đã thử bằng Chrome ở chế độ thật với camera giả lập, tắt và treo server giữa chừng; DB khớp với những gì trang hiện.
- Sửa kèm: nút "Thu hồi vé" ở trang quản lý báo lỗi dù đã thu hồi xong (API trả thân rỗng); `SplitFlowTests` lấy cổng dưới 32768 vì có lượt cổng vừa chọn bị kết nối khác chiếm mất.
- **Chưa thử trên điện thoại thật**, nhất là Safari trên iPhone. Cần HTTPS, xem phần 10.

### Đã xong (phiên 2026-12-31, phần 10 — HTTPS cho gateway)

Không đo hiệu năng, theo yêu cầu của user. ADR-0035, không có migration. Tổng 501 test pass.

- `scripts/https.sh up`: gateway của bản tách mở thêm cổng HTTPS (HTTP/2) và một cổng HTTP chỉ để chuyển hướng. Stack thường và các bài đo không đổi.
- Không có tên miền thì dùng CA của riêng máy; có `HTTPS_DOMAIN` thì nginx tự xin và tự gia hạn (module ACME có sẵn trong image).
- Cho máy khác vào mà còn khoá dev thì cổng không mở. `scripts/https.sh secrets` in các khoá còn thiếu.
- Hai cảnh báo mới: `CertificateExpiring`, `HttpsDown`. Prometheus đang chạy phải `docker compose restart prometheus` mới thấy.
- Đã thử: cả stack qua HTTPS bằng Chrome (đăng nhập, soát vé bằng camera giả lập), thay chứng chỉ lúc đang có request (500/500 lượt thành công), xin và gia hạn với Pebble.
- 4.000 kết nối HTTPS tốn 115 MB RAM ở gateway, HTTP chỉ 18 MB; `compose.https.yaml` nâng giới hạn lên 512 MB. Chưa đo CPU cho việc bắt tay TLS lúc mở bán.

### Đã xong (phiên 2026-12-31, phần 11 — máy quét biết vé đã dùng ở cổng khác)

Không đo, theo yêu cầu của user. ADR-0034 mục 10, migration `V30`. Tổng 503 test pass.

- Có mạng thì cứ 5 giây trang soát vé tải các vé vừa dùng ở cổng khác và vé vừa chết. Mất mạng rồi vẫn từ chối được chúng, cả khi đóng trang mở lại, và trang ghi rõ nó biết tới lúc nào.
- `GET /api/gate/performances/{id}/bundle` nhận thêm `since`, trả thêm `used`, `cursor`, `complete`. Mốc là mã transaction (`ticket.closed_in`, trigger ghi), nên không sót lượt gửi bù mang giờ cũ hay transaction COMMIT muộn.
- Xem thử một suất 40.000 vé đã vào (không phải bài đo): lần đầu tải 2,1 MB, trang mở sau 1,8 giây bằng Chrome cùng máy; các lần sau khoảng 240 byte.
- Đã thử bằng Chrome với hai cổng, tắt server giữa chừng. Còn lọt: vé vào ở cổng khác sau lúc máy mất mạng, chỉ biết khi đồng bộ.

### Đã xong (phiên 2026-12-31, phần 12 — kênh cảnh báo thứ hai)

ADR-0030 mục 9–10. Không đổi code Java, không có migration.

- Đặt `ALERT_CHAT_URL` (webhook của Slack, hoặc của Discord thêm `/slack`) thì mọi cảnh báo đi cả thư lẫn kênh chat. Luật mới `AlertsNotDelivered` báo kênh nào không gửi được. Không đặt thì như cũ.
- Đã thử bằng `PARTS=mail scripts/check-alerts.sh` (kênh chat giả lập): giết hòm thư cùng inventory, hai tin tới kênh chat sau 35 và 99 giây. **Chưa thử với Slack hay Discord thật.**
- Các phần cũ của `check-alerts.sh` chạy lại vẫn đúng, trừ một ý chưa thấy kết quả vì bị dừng giữa chừng: nhịp tim bị chặn trong lúc cả bản tách chết (phần `all`).
- **Máy khác sau khi pull:** `docker compose up -d alertmanager watchdog && docker compose restart prometheus`. Máy chính cũng chưa làm.

### Đang dở (phiên 2026-12-31 — đo lại đường chính)

- User đã đồng ý đo lại, rồi cho dừng trước khi đo. Chưa có số nào.
- `OLD=ea78156 scripts/bench-versions.sh` so bản đang có với bản được đo lần cuối, chạy xen kẽ: giữ vé (token thật), tranh ghế, trả tiền, giờ mở cổng, vào phòng chờ. **Script mới viết, chưa chạy lần nào**: thử `ROUNDS=1` trước.
- Còn lại của §8 là chaos: `scripts/chaos.sh` (~20 phút).

### Việc tiếp theo

1. **Các phần chức năng ở §7 đã xong**, kể cả ba phần mở rộng và UI tối giản. Việc hoãn lại là đo: chi phí của tracing khi bật, của luật ghế lẻ và của `ticket_user_idx` lúc phát vé;
   cảnh báo và breaker lúc cổng chết giữa bão. Việc tiếp theo do user chọn; dưới đây là thí nghiệm tuỳ chọn và những chỗ còn hở.
2. Thí nghiệm tuỳ chọn (không làm mặc định): `synchronous_commit=off` để thấy sàn fsync; `POSTGRES_CPUS=4` để tìm nguyên nhân −37% của `campaign` trên v2b
   (P5 đã bỏ khoá ngoại `user_purchase → sale_phase`, một trong các nghi phạm).
3. Còn hở, chưa làm: trang soát vé và việc cài CA chưa thử trên điện thoại thật (ADR-0034, 0035); chưa xin chứng chỉ ở Let's Encrypt thật; monolith và bản nhiều vùng chưa có HTTPS; chưa biết vì sao có lượt `redis-failover-kafka-down` event không qua Kafka suốt 90 giây (xem trên).
4. Còn hở từ P5: nhiều instance thì chưa đo ghế ngồi, và chưa biết máy thứ ba giúp thêm bao nhiêu so với hai; bản nhiều vùng chưa đo đông đúng lúc chuyển vùng, và `app` ở đó chết thì không tự bật lại;
   ghế và v2c vẫn giữ khoá trong lúc chờ client gửi `COMMIT`; chưa đo 5.000 người xem SSE trên inventory 640 MB; thời gian hồi phục mới
   đo khi service được bật lại với 2 CPU; chưa rõ vì sao vòng 1
   của v2b chậm 4–5 lần ở cả hai bản.
5. Còn hở từ P6: tốc độ gửi thư tính theo từng instance; dashboard Grafana chưa có panel cho P6; chưa đo voucher khi Postgres có hơn 2 CPU.
6. Còn hở từ P7: v3 vẫn mất hold khi Redis failover (sao chép bất đồng bộ); chuyển sang replica là do script, chưa có Sentinel/Patroni; vết request đứt ở đường ghi sổ v3 và ở job nền;
   dashboard chưa có panel Grafana; bản tách tốn CPU Postgres nhiều hơn mà chưa rõ vì sao; job gửi thư hỏi DB 20 lần/giây lúc không có thư.
7. Còn hở từ resale: chưa giới hạn số vé một người được tặng; giới hạn vé mua lại tính riêng với đợt bán chính;
   chưa đo chợ trăm nghìn tin.
8. Còn hở từ giá động: chu kỳ đầu sau khi mở bán giá bị hạ oan vì đếm vé từ lúc checkout chứ không từ lúc giữ; chưa đo khi tách service hay nhiều instance.
9. Còn hở từ nhiều vùng: tài khoản và voucher theo từng cụm; hàng đợi phòng chờ mất khi chuyển vùng; chỉ chạy với monolith
   và kho trong Postgres; chuyển vùng do người ra lệnh; chưa có dashboard ở chế độ này.
10. Còn hở từ đối chiếu sao kê: khách được hoàn mà ta không biết là ai thì không nhận được thư; khoản cũ hơn 24 giờ mới đổi thì phải chạy tay với khoảng dài hơn; chưa có panel Grafana cho `ticketing.payment.issues`.
11. Còn hở từ huỷ/dời/trả vé: dời giờ không dời đợt bán; thư báo hoàn tiền có thể đến sau tiền nhiều phút (200 thư/giây); vé trả lại làm giá động thấy bán chậm đi;
   chưa đo huỷ ở bản tách, v3 hay nhiều suất cùng lúc.
12. SSD máy chính sụp sau vài GB ghi (đã biết, phiên 30/12). Chưa biết nó đã làm lệch các benchmark cũ bao nhiêu; kết luận nào dựa trên một lượt duy nhất thì đo lại trước khi tin.
