# Benchmark 2026-12-21 — P2 v2b: khoá muộn (lock late) và precheck

## Câu hỏi

[Benchmark v1/v2](2026-12-21-p2-v1-v2.md) cho thấy trần ~1.000 hold/s trên một dòng kho, do lock giữ từ `UPDATE`
tới `COMMIT`. Nếu rút ngắn đoạn giữ lock thì trần tăng bao nhiêu, và phải đánh đổi gì?

## Chiến lược

Cả ba dùng **cùng một câu** trừ kho: `UPDATE ga_inventory SET available = available - :q WHERE id = :id AND available >= :q`.
Chỉ khác thứ tự trong transaction tạo hold:

| | Thứ tự | Lock dòng kho bao trùm |
|---|---|---|
| v2 `V2_CONDITIONAL_UPDATE` | `UPDATE kho` → `INSERT hold` → `INSERT hold_item` → `COMMIT` | UPDATE + 2 INSERT + các round-trip + COMMIT |
| v2b `V2B_LOCK_LATE` | `INSERT hold` → `INSERT hold_item` → `UPDATE kho` → `COMMIT` | UPDATE + COMMIT |
| v2b+precheck `V2B_LOCK_LATE_PRECHECK` | *(ngoài transaction)* `SELECT available` → hết thì từ chối ngay; còn thì như v2b | UPDATE + COMMIT |

Precheck đọc không lock nên có thể đọc số cũ. Điều đó an toàn: quyết định cuối vẫn là conditional `UPDATE`.
Tệ nhất là báo hết vé hơi sớm khi kho đang về 0 hoặc vừa được trả lại; không bao giờ oversell.

Test: `HoldServiceConcurrencyTests` chạy toàn bộ luồng tạo hold, 300 user tranh 50 vé, cho cả 3 chiến lược:
đúng 50 hold, 250 `sold-out`, và **không còn dòng `hold` rác** từ các transaction bị rollback.

## Phương pháp

Như benchmark v1/v2 (`scripts/bench-ga.sh`: restart app, warm-up 10.000 request, 3 lần đo). Cả ba chiến lược
được đo **trong cùng một batch** để so với nhau, không so với số của phiên trước.

- **A — tranh ghi thuần**: 60.000 vé, 50.000 request.
- **B — bán vượt cung**: 5.000 vé, 50.000 request (90% bị từ chối).

Dữ liệu thô: `docs/benchmarks/raw/p2b-A-contention/`, `p2b-B-oversubscribed/`.

## Kết quả

Invariant OK ở cả 18 lần đo, không có oversell và không có 503.

### A — tranh ghi thuần (60.000 vé / 50.000 request)

| Chiến lược | req/s (3 lần) | **Median req/s** | p50 ms | p95 ms | p99 ms | `UPDATE` mean (gồm chờ lock) | Hikari acquire avg |
|---|---|---|---|---|---|---|---|
| v2 | 1.148 / 1.113 / 1.115 | **1.114** | 160 | 365 | 485 | 16,1–16,6 ms | 53 ms |
| v2b | 1.827 / 2.268 / 1.655 | **1.827 (+64%)** | 80 | 297 | 568 | 7,7–10,4 ms | 26–37 ms |
| v2b+precheck | 1.271 / 1.591 / 1.652 | **1.591 (+43%)** | 88 | 363 | 620 | 10,4–13,1 ms | 27–34 ms |

### B — bán vượt cung (5.000 vé / 50.000 request)

| Chiến lược | req/s (3 lần) | **Median req/s** | p50 ms | p95 ms | p99 ms | Rollback/s (Postgres) |
|---|---|---|---|---|---|---|
| v2 | 3.200 / 4.717 / 4.837 | **4.717** | 24 | 159 | 326 | 1.850–5.445 |
| v2b | 1.508 / 1.693 / 2.050 | **1.693 (−64%)** | 88 | 333 | 538 | 1.338–1.955 |
| v2b+precheck | 2.100 / 6.951 / 7.106 | **6.950 (+47%)** | 17 | 90 | 267 | 3–10 |

Lưu ý: lần 2 và 3 của v2b+precheck ở B chỉ kéo dài 8 giây, ngắn hơn ngưỡng 15 giây để số Prometheus đáng tin.
Số k6 (req/s, độ trễ) vẫn dùng được; cột rollback/s của hai lần này chỉ mang tính tham khảo.

## Phân tích

1. **Khoá muộn nâng trần dòng nóng ~64%** (1.114 → 1.827 hold/s). Thời gian giữ lock mỗi transaction giảm từ
   khoảng 0,9 ms xuống khoảng 0,55 ms (≈ 1 / throughput). Phần còn lại gần như chỉ là `UPDATE` + `COMMIT` (fsync WAL).
   Thứ tự câu lệnh trong transaction quan trọng không kém câu lệnh nào được dùng.
2. **Nhưng v2b làm pha hết vé tệ đi ~64%**: request bị từ chối phải `INSERT` hai dòng, rồi mới chạm `UPDATE`, rồi rollback.
   Với v2 thì request bị từ chối gần như miễn phí (WHERE sai, không lock, không ghi gì).
3. **Precheck lấy được cả hai**: ở B nó nhanh nhất (+47% so với v2) vì 45.000 request hết vé bị chặn bằng một `SELECT`
   không lock, thậm chí không mở transaction (rollback/s gần 0). Ở A nó tốn thêm một round-trip mỗi request,
   nên chậm hơn v2b thuần khoảng 13% theo median. Chênh lệch này nằm gần mức nhiễu (các lần đo chồng nhau quanh 1.650).
4. **Sàn mới là fsync của commit.** Lock dòng nóng giờ chỉ còn bao trùm `UPDATE` + `COMMIT`, nên muốn vượt
   ~1.800 hold/s thì phải bỏ dòng nóng duy nhất (bucket) hoặc đưa việc trừ kho ra khỏi Postgres (Redis).
   Group commit của Postgres không giúp được ở đây: transaction sau chỉ lấy được lock khi transaction trước đã flush xong.
5. **Độ ổn định**: lần này v2 dao động rất ít (1.113–1.148 ở A), khác hẳn phiên trước (±20–30%). Stack công việc
   trên máy vẫn chạy, nên đó không phải lý do. Nguyên nhân chưa rõ. Lần đo đầu vẫn thường là lần chậm nhất.

## Kết luận & quyết định

- **Mặc định mới: `V2B_LOCK_LATE_PRECHECK`** (ADR-0006). Flash sale thật có cả hai pha, và pha hết vé chiếm đa số
  request. Precheck thắng rõ ở B, và ở A vẫn hơn v2 đáng kể.
- v2 và v2b giữ lại sau `GaReservationStrategy` để đối chiếu.

## Bước tiếp theo

1. **v2c — chia kho thành bucket**: N dòng thay vì một, kỳ vọng trần ≈ N × 1.800/s; xử lý vé lẻ còn sót ở bucket
   (HANDOFF §9). Áp dụng trên nền v2b+precheck.
2. **v3 — Redis Lua + Kafka + worker ghi DB** (ADR-0002); so với v2c.
3. Tuỳ chọn để hiểu sàn fsync: đo `synchronous_commit=off` (chấp nhận mất ≤ vài trăm ms giao dịch khi crash) chỉ như một thí nghiệm, không làm mặc định.

## Sự cố trong lúc đo

Máy khởi động lại giữa phiên. Các container không có restart policy nên Prometheus, Grafana, Redis và Redpanda tắt.
Postgres chạy lại chỉ vì app có `depends_on`. Batch đầu của v2/v2b vì vậy thiếu số Prometheus. Số k6 của batch đó
khớp với batch chính (v2b +67% ở A, −60% ở B), dữ liệu lưu ở `raw/p2b-*-noprom/`. Đã sửa:
`restart: unless-stopped` cho các dịch vụ hạ tầng, và `bench-ga.sh` tự `docker compose up -d --wait` trước khi đo.
