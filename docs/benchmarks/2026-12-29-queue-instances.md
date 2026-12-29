# Nhiều instance cho service `queue`

- Ngày đo: 2026-12-29, batch `raw/20261229-queue-instances/` (máy: `machine.json`). Dòng "1 instance" lấy từ batch hôm trước, `raw/20261228-queue-instances/`
- Chạy lại: `QUEUE_CPUS=1 REPLICAS="3 2 1" ARRIVE="-30:0" scripts/bench-queue-crowd.sh` (~2,5 phút mỗi mức) và
  `QUEUE_CPUS=1 FAULTS=1 REPLICAS=3 ARRIVE="-60:0" SECONDS_=75 scripts/bench-queue-crowd.sh` (~4 phút)
- Quyết định liên quan: [ADR-0014](../adr/0014-waiting-room.md) mục 9

## Tóm tắt

- **Code `queue` chạy nhiều instance được ngay, không phải sửa**: hàng đợi và tốc độ cho vào nằm ở Redis. Phải sửa là gateway.
- **Mất một trong ba instance giữa giờ mở: không request nào lỗi**, người chờ lâu nhất 7 giây. Gateway cũ: 3.432 lỗi, có người chờ 103 giây.
- **2 instance 1 CPU chịu được đám đông mà 1 instance 1 CPU không chịu nổi.** Instance thứ ba chưa cho thấy lợi ích về tốc độ trên máy này.
- **Gateway cũ có một lỗi do chính bản sửa ngày 28/12 gây ra** (`3296bb4`): hết file descriptor khi có khoảng 500 request cùng lúc và nhiều instance.

## Cách đo

500.000 người tự vào hàng qua HTTP quanh giờ mở, như [báo cáo trước](2026-12-28-queue-crowd.md). Mỗi instance `queue` 1 CPU, gateway 1 CPU, Redis 1 CPU, cho vào 500 người/giây.
"Cũ" là `nginx.conf` ở commit `90f00a6`. Mỗi ô một lượt chạy.

## 1. Dừng, giết và treo từng instance

3 instance, mọi người vào trong 60 giây trước giờ mở. Giây −40: dừng hẳn hoi rồi bật lại instance 1. Giây 5: `kill -9` instance 2, bật lại ở giây 12. Giây 45: treo instance 3 trong 15 giây.

| | Gateway cũ | Gateway mới |
|---|---|---|
| Request lỗi | 3.432 | **0** |
| Vào hàng: chờ p99 / lâu nhất | 46 / 103 giây | 2,6 / 4,6 giây |
| 60 giây đầu sau giờ mở: chờ p50 / p99 / lâu nhất | 29 / 44 / 55 giây | 0,3 / 5,3 / 7,2 giây |
| Tới lượt mà chưa cầm được pass, lâu nhất | 89 giây | 9 giây |
| Cầm được pass trong 75 giây đầu | 18.272 người | 36.719 người |

Lượt hôm trước với gateway cũ cũng vậy: 2.656 lỗi, chờ tới 112 giây.

**Vì sao gateway cũ sụp dù còn hai instance sống:**
1. **Chia đều theo lượt.** Instance vừa bật lại có JVM nguội, nhưng vẫn nhận 1/3 số request. Mọi kết nối dồn lại chờ nó, hai instance kia ngồi không: từ 8.300 còn dưới 2.000 lượt/giây.
2. **Hết file descriptor.** Container cho mỗi worker 1.024 file. Hôm 28/12 tôi hạ từ 8 xuống 1 worker, tức còn 1/8 tổng số file. Với một instance thì vừa đủ nên các lần đo hôm đó không thấy.
3. **Không hỏi instance khác, và chờ tới 60 giây** nếu instance bị treo.

**Đã sửa:** chia cho instance đang ít việc nhất (`least_conn`), 65.536 file, chờ tối đa 5 giây rồi hỏi instance khác đúng một lần. Gửi lại được vì vào hàng hay hỏi chỗ hai lần đều cho cùng kết quả;
các đường khác (giữ vé, checkout) vẫn không tự gửi lại. `edge` của bản nhiều vùng cũng được nâng số file.

## 2. Thêm instance thì nhanh hơn bao nhiêu

500.000 người dồn vào 30 giây cuối (16.700 người/giây).

| | 1 instance (gateway cũ) | 2 instance, cũ | 2 instance, mới | 3 instance, cũ | 3 instance, mới |
|---|---|---|---|---|---|
| Vào hàng: chờ p99 (giây) | 45,6 | 6,8 | **0,7** | 16,8 | 4,0 |
| 60 giây đầu: chờ p50 / p99 (giây) | 50,4 / 53,8 | 0,1 / 5,5 | **0,08 / 1,5** | 0,4 / 14,2 | 0,1 / 3,9 |
| Request lỗi | 0 | 2.791 | **0** | 3.365 | **0** |
| Người được vào sau 60 giây | 30.737 | 30.910 | 30.838 | 31.097 | 30.815 |

- **1 → 2 instance:** một instance 1 CPU chỉ nhận ~6.700 lượt/giây nên hàng dồn lại 50 giây. Hai instance theo kịp 16.700 người/giây.
- **Số người được vào không đổi theo số instance** (500/giây cộng phần dồn lúc mở): job cho vào chạy ở mọi instance nhưng đếm chung ở Redis.
- **3 instance chậm hơn 2, chưa giải thích được hẳn.** Tải này chỉ cần khoảng 1,8 CPU, nên instance thứ ba không có việc để giúp. Những lúc chậm thì `queue` lại dùng ít CPU hơn mức được cấp, nên nghi là máy đo
  (8 CPU cho cả k6, gateway, Redis và các dự án khác) hết CPU, chứ chưa có bằng chứng. Vì vậy **chưa biết** 3 instance chịu được bao nhiêu; lợi ích đã đo được của nó là mục 1.

## Giới hạn

- Mỗi tình huống một lượt, k6 cùng máy với hệ thống. Lượt "1 instance" ở batch khác, chỉ để thấy nó không kham nổi.
- Redis và gateway vẫn chỉ có một. Redis chết thì xem ADR-0021.
- Bật hay tắt phòng chờ có hiệu lực ở instance khác sau tối đa 2 giây.
- Chưa làm nhiều instance cho `core` và `inventory`.
