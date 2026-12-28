# P4: phòng chờ, bốc thăm, và chi phí của rate limit

- Ngày: 2026-12-22, máy `may-chinh` (i3-13100, 8 CPU; Postgres 2 CPU, app 2 CPU, Redis 1 CPU). Máy có container khác đang chạy.
- Thiết kế: [ADR-0013](../adr/0013-presale-and-verified-fan.md), [ADR-0014](../adr/0014-waiting-room.md),
  [ADR-0015](../adr/0015-identity-and-rate-limit.md).
- Dữ liệu: [`raw/20261222-waiting-room-2`](raw/20261222-waiting-room-2), [`raw/20261222-rate-limit`](raw/20261222-rate-limit).

## 1. 5.000 người cùng lúc tranh 200 ghế

`scripts/bench-waiting-room.sh`: vào thẳng so với qua phòng chờ (cho vào 500 người/giây), xen kẽ, ba vòng.

| | vòng 1 | vòng 2 | vòng 3 |
|---|---|---|---|
| Giữ ghế p50 / p99, vào thẳng (ms) | 2.231 / 3.980 | 1.339 / 2.228 | 714 / 1.616 |
| Giữ ghế p50 / p99, qua phòng chờ (ms) | 2,5 / 605 | 2,0 / 607 | 1,7 / 150 |
| Tổng thời gian p50 / p99, vào thẳng (s) | 2,7 / 4,5 | 1,7 / 2,5 | 1,0 / 2,0 |
| Tổng thời gian p50 / p99, qua phòng chờ (s) | 5,7 / 10,2 | 5,2 / 11,3 | 6,1 / 11,6 |
| CPU app, vào thẳng / phòng chờ (s) | 9,2 / 17,5 | 3,9 / 11,7 | 3,2 / 9,9 |

Không request nào lỗi.

- **Phòng chờ làm bước giữ ghế nhanh hơn hẳn, nhưng không làm người dùng xong sớm hơn.** Nó đổi thời gian chờ mù lấy thời gian chờ có số
  thứ tự: tổng thời gian p50 dài hơn 2–6 lần.
- **App tốn CPU gấp 1,9–3,1 lần** vì phải phục vụ vào hàng và hỏi tiến độ. Với 5.000 người thì phòng chờ không tiết kiệm gì cho app; thứ nó
  bảo vệ là đường ghi Postgres.
- p99 giữ ghế < 200 ms chỉ đạt ở 1/3 vòng.
- Vào thẳng nhanh dần qua ba vòng; vòng đầu chậm nhất, giống các batch trước.

Đây là batch thứ hai. Batch đầu ([`raw/20261222-waiting-room`](raw/20261222-waiting-room)) chạy khi sweeper còn dọn hold cũ và trước khi sửa lỗi ở mục 6.
Nó cho cùng kết luận: p99 giữ ghế 3.069 / 1.036 / 1.760 ms khi vào thẳng, 683 / 289 / 198 ms qua phòng chờ; tổng p50 qua phòng chờ ~6 giây.

## 2. 500.000 người vào hàng trong 60 giây

Đích 8.334 người/giây, mỗi batch một lần chạy.

| | Vào được | k6 bỏ | Lỗi | p50 / p95 / p99 / max (ms) | CPU app | CPU Redis | Redis thêm |
|---|---|---|---|---|---|---|---|
| Batch 2 | 493.176 | 6.867 (1,4%) | 0 | 0,63 / 58 / 119 / 244 | 86 s | 36 s | 28 MB |
| Batch 1 | 498.113 | 2.096 (0,4%) | 0 | 0,33 / 33 / 60 / 253 | 82 s | 26 s | 28 MB |

App dùng ~1,4 trên 2 CPU, Redis ~0,4–0,6 trên 1 CPU. Phép đo chỉ có bước vào hàng: 500.000 người cùng hỏi
tiến độ sau đó được đo ở [báo cáo 2026-12-28](2026-12-28-queue-crowd.md).

## 3. Bốc thăm

500.000 đăng ký (2 tài khoản mỗi thiết bị), lấy 50.000 người trúng: câu bốc thăm mất 1.481 ms (batch 1: 1.309 ms).

## 4. Chi phí rate limit trên đường giữ vé (v3)

60.000 vé, 50.000 request, 200 VU, giới hạn đặt cao để không chặn ai. Mỗi ô: lượt 1 / lượt 2 sau khi khởi động lại app, req/s.

| | vòng 1 | vòng 2 | vòng 3 | vòng 4 | median |
|---|---|---|---|---|---|
| Tắt | 2.036 / 5.352 | 2.434 / 4.561 | 2.320 / 4.286 | 3.078 / 5.341 | 2.377 / 4.951 |
| Bật | 2.019 / 3.633 | 2.562 / 5.630 | 2.012 / 3.834 | 2.045 / 4.744 | 2.032 / 4.289 |

**Chưa kết luận được.** Median khi bật thấp hơn ~14%, thấp hơn ở 6/8 cặp, nhưng hai dải số chồng lên nhau và cùng một cấu hình đã dao động
hơn 1,5 lần. Vòng 3–4 chạy sau sự cố dưới đây, với bản app đã sửa lỗi 503 và Redis có thêm RAM và volume.

## 5. Sự cố: Redis chết giữa lúc đo

Vòng 3 ban đầu phải bỏ (giữ lại ở `raw/20261222-rate-limit/hong-redis-chet`): Redis khởi động lại 8 lần, hai lượt đo có 48.929 và 49.153 lỗi.

- **Nguyên nhân gần như chắc chắn là hết RAM.** Các lượt benchmark v3 trong ngày để lại ~1 triệu hold (2,9 triệu key, 543 MB), còn container bị giới
  hạn 512 MB. Nâng giới hạn lên 1,5 GB thì Redis nạp xong và chạy ổn. Không có log của kernel để chứng minh hẳn.
- **Mỗi hold v3 tốn ~0,5–0,7 KB Redis** (hold + idempotency key + quota), và chỉ được giải phóng khi key hết hạn. Redis không đặt
  `maxmemory`, nên khi đầy nó bị giết thay vì từ chối ghi.
- **Không mất hold nào đã xác nhận ở hai lượt đếm được:** client nhận 1.071 và 647 lần `201`; sau khi event rút hết, DB có đúng 1.071 và 647
  hold, Redis khớp DB. Bốn suất còn lại trong lúc đó cũng đúng invariant. Đây là tiến trình bị giết, không phải máy mất điện: với
  `appendfsync everysec`, mất điện vẫn có thể mất ~1 giây cuối.
- **Hai lỗi lộ ra, đã sửa:**
  - Lúc Redis đang nạp dữ liệu, app trả `500`; giờ trả `503 overloaded`.
  - Redis không có volume: tạo lại container là mất kho v3. Giờ có volume `redisdata`.

## 6. Lỗi tìm được: một job chậm làm phòng chờ đứng

Chạy lại script khi còn ~1,17 triệu hold quá hạn: phòng chờ mở hơn 10 phút mà **không cho ai vào**, không có dòng log lỗi nào.

- **Nguyên nhân:** khi bật virtual threads, Spring chạy mọi `@Scheduled(fixedDelay)` trên cùng một luồng. Sweeper lặp tới khi hết hold quá hạn nên chiếm
  luồng đó. Bốc thăm, hết hạn đơn, đối soát và hoàn tiền dùng chung luồng nên cũng bị chặn. Lỗi có từ trước P4, phòng chờ chỉ làm nó lộ ra.
- **Sửa:** mỗi job một luồng (`SchedulingConfig`), có test; bỏ bản sửa thì test đỏ. Chạy lại với 265.000 hold quá hạn: phòng chờ cho người vào
  bình thường trong lúc sweeper vẫn dọn.
- **Dọn backlog lớn vẫn làm cả hệ thống chậm.** Sweeper, autovacuum bảng `hold` (7,4 triệu dòng) và Redis ghi đĩa cùng lúc làm đĩa nghẽn
  (iowait ~70%), Redis bị timeout và bước 500.000 người không chạy xong. App cũng từng dừng GC tới 30 giây trong lúc swap của máy đầy; chưa
  tách được phần nào do cái nào. Script giờ chờ dọn xong rồi mới đo.

## Giới hạn

- Một instance app, k6 cùng máy với hệ thống được đo.
- Người dùng giả lập không bỏ hàng giữa chừng, không mở nhiều tab.
- Chống bot mới test bằng logic (giới hạn theo user/IP, theo thiết bị). Chưa có kịch bản bot thật nhiều IP.
