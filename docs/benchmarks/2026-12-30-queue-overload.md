# Service `queue` lúc quá tải: từ chối sớm thì phục vụ được nhiều hơn

- Ngày đo: 2026-12-30, batch `raw/20261230-queue-overload/` (máy: `machine.json`)
- Chạy lại: `USERS=300000 VUS=3000 REPLICAS=2 QUEUE_CPUS=0.25 QUEUE_JVM_CPUS=1 ARRIVE="-20:0" SECONDS_=30 scripts/bench-queue-crowd.sh` (~4 phút; `REPLICAS=1` cho cấu hình mặc định) và
  `QUEUE_CPUS=1 FAULTS=1 REPLICAS=3 ARRIVE="-60:0" SECONDS_=75 scripts/bench-queue-crowd.sh` (~4 phút)
- Quyết định liên quan: [ADR-0014](../adr/0014-waiting-room.md) mục 10

## Tóm tắt

- **Trước khi sửa, quá tải làm phòng chờ gần như đứng.** Hai instance có sức cho ~3.500 người vào hàng mỗi giây mà chỉ nhận được ~360.
- **Sửa một dòng ở gateway:** mỗi instance chỉ nhận 300 request cùng lúc (`max_conns=300`), phần dư bị từ chối ngay. Số người vào được hàng tăng **gấp ~10 lần** với 2 instance, **gấp ~5 lần** với 1 instance (cấu hình mặc định).
- **Lấy pass vẫn chậm** ở bài đo này (mục 3). Số ở mục đó quá xấu vì lỗi của bài đo; đã đo lại và cải thiện ở [báo cáo sau](2026-12-30-queue-reserve.md), cấu hình 300 ở đây cũng đã đổi thành 100 + 200.
- Dừng, giết, treo từng instance: vẫn 0 lỗi như trước.
- `max_fails=0`, cách đã dùng cho `inventory`, **không phải lời giải** ở đây.

## Cách đo

300.000 người vào hàng trong 20 giây (15.000 người/giây) qua 3.000 kết nối cùng lúc. Các bài trước chỉ có 500 kết nối nên chưa bao giờ chạm tới giới hạn. `queue` có 0,25 CPU mỗi instance, như mặc định. Ai bị từ chối thì hỏi lại sau 2 giây.
JVM được làm nóng với 2 CPU rồi mới hạ xuống. Mỗi cấu hình một lượt.

Vì tải vượt sức hệ thống nên **phải có người bị từ chối**. Số cần nhìn là bao nhiêu người vào được, không phải bao nhiêu lỗi.

## 1. Bốn cách xử lý quá tải, 2 instance

| Gateway | Vào được hàng (người/giây, trung bình 50 giây) | CPU của `queue` (trần 0,5) | Vào hàng, gồm cả hỏi lại: p50 / p99 (giây) |
|---|---|---|---|
| `max_fails=1` (cũ) | 358 | 0,1–0,3 | 7,7 / 12,3 |
| `max_fails=0` | 767 | hết | 25,5 / 47,6 |
| `max_fails=0 max_conns=500` | 2.718 | hết | 4,7 / 8,8 |
| `max_fails=0 max_conns=200` | 3.875 | hết | 4,3 / 7,3 |
| `max_fails=1 max_conns=200` | 3.927 | hết | 4,0 / 6,9 |
| **`max_fails=1 max_conns=300` (mới)** | **3.498** | hết | 4,6 / 7,5 |

Cột chờ chỉ tính tới lần hỏi gần nhất của mỗi người, nên dùng để so các dòng với nhau, đừng đọc là thời gian thật người ta phải chờ.

**Hai kiểu sụp khác nhau:**
- **`max_fails=1`:** một request quá giờ là instance bị nghỉ 5 giây. Lúc quá tải thì instance nào cũng có request quá giờ, nên cả hai cùng bị nghỉ. Gateway từ chối 17.000–29.000 lượt mỗi giây trong khi `queue` ngồi không.
- **`max_fails=0`:** không ai bị nghỉ, nhưng request dồn vào nhiều hơn mức xử lý kịp. CPU chạy hết, mà phần lớn là cho những request gateway đã bỏ cuộc.

**Vì sao giới hạn số request thì hết cả hai:** instance luôn chỉ ôm phần việc làm xong được trong thời hạn. Không còn request quá giờ (0–65 lần kết nối quá giờ, so với 27.000), nên `max_fails=1` cũng không còn gạch oan ai, và giữ được nó để né instance chết thật.

## 2. Một instance (mặc định)

| | Cũ | Mới |
|---|---|---|
| Vào được hàng (người/giây) | 355 | **1.748** |
| Vào hàng, gồm cả hỏi lại: p50 / p99 (giây) | 21,9 / 45,2 | 5,4 / 7,6 |

Chỉ có một instance thì nginx không áp dụng `max_fails`, nên bản cũ sụp theo kiểu thứ hai.

## 3. Tới lượt rồi có cầm được pass không?

Phòng chờ cho vào 500 người mỗi giây, nên 30 giây đầu sau giờ mở có khoảng 15.000 lượt. Số người thật sự cầm được pass:

| Gateway | 2 instance | 1 instance |
|---|---|---|
| `max_fails=1` (cũ) | 416 | 1 |
| `max_fails=0` | 0 | – |
| `max_fails=0 max_conns=500` | 3.191 | – |
| `max_fails=0 max_conns=200` | 5.341 | – |
| `max_fails=1 max_conns=200` | 5.507 | – |
| **`max_fails=1 max_conns=300` (mới)** | **4.227** | **1.443** |

Tốt hơn trước nhiều, nhưng phần lớn số lượt vẫn chưa có người dùng.

**Đính chính (cùng ngày):** số tuyệt đối trong bảng này thấp hơn thực tế, vì k6 bắt người đã tới lượt chờ sau lượt hỏi của người khác và script hẹn hỏi lại quá dày. So các dòng với nhau thì vẫn được.
Nguyên nhân thật và cách sửa: [giữ chỗ cho người lấy pass](2026-12-30-queue-reserve.md).

## 4. Mất từng instance có tệ đi không?

3 instance × 1 CPU, 500.000 người, 500 kết nối, dừng / giết / treo lần lượt từng instance (như [báo cáo trước](2026-12-29-queue-instances.md)):

| | Lỗi (trên ~2 triệu lượt) | 60 giây đầu sau giờ mở: chờ lâu nhất | Tới lượt mà chưa cầm được pass, lâu nhất |
|---|---|---|---|
| `max_fails=1` (cũ) | 0 | 5,5 giây | 8 giây |
| `max_fails=0 max_conns=500` | 141 | 10,0 giây | 12 giây |
| `max_fails=0 max_conns=200` | 1.385 | 10,6 giây | 11 giây |
| `max_fails=1 max_conns=200` | 10.353 | 5,5 giây | 8 giây |
| **`max_fails=1 max_conns=300` (mới)** | **0** | 5,5 giây | 8 giây |

- `max_fails=0` thử cả instance đang bật dở (100.000–174.000 lần bị từ chối kết nối), nên chậm và lỗi hơn.
- Mức 200 nhanh hơn chút lúc quá tải nhưng từ chối oan khi còn hai instance: 2 × 200 < 500 kết nối của bài đo. **Mức 300 qua được bài này một phần vì 2 × 300 > 500**; với nhiều kết nối hơn thì nó cũng sẽ từ chối bớt.

## 5. Log của gateway lúc quá tải

Mỗi lượt từ chối là một dòng lỗi giống hệt nhau, nên quá tải làm log phình rất nhanh, mà Docker mặc định không giới hạn dung lượng. Đã sửa hai chỗ (batch `raw/20261230-gateway-log/`, 1 instance, 1 lượt mỗi bản):

| Trong ~80 giây của bài quá tải | Cũ | Mới |
|---|---|---|
| Số dòng log | 1.319.786 | **1.841** |
| Dung lượng (chưa tính phần Docker thêm vào) | 327 MB | **0,26 MB** |
| Lượt bị từ chối | 1.319.350 | 1.465.697 |
| CPU của gateway | 0,64 | 0,69 |

- **Từ chối vì hết chỗ chỉ ghi 1/1000** (`$log_failure` trong `nginx.conf`). Muốn biết số lượt thật thì nhân với 1.000.
- **Lỗi thật vẫn ghi đủ**, kể cả lượt hỏng được instance khác cứu. Bài dừng / giết / treo từng instance vẫn thấy rõ: ví dụ 146 dòng `504, 200` là instance đầu quá giờ, instance sau trả lời được.
- **Trần 5 file × 20 MB** cho container gateway (`compose.yaml`), phòng khi thứ khác ghi nhiều, ví dụ `inventory` và `core` quá tải: lỗi của hai service này vẫn ghi đủ từng dòng. Thử ghi 2,5 triệu dòng thì chỉ giữ 450.000 dòng cuối.

Không vì lý do CPU: ghi ít đi không làm gateway nhẹ hơn thấy được. Chỉ đặt trần mà không giảm số dòng thì log cũng vô dụng, vì 100 MB chỉ giữ được khoảng 20 giây cuối của đợt quá tải.

## Còn hở

- Log của gateway đã được giới hạn (mục 5). Container khác, kể cả `edge` của bản nhiều vùng, vẫn dùng mặc định của Docker là không giới hạn.
- Từ chối ~30.000 lượt mỗi giây tốn 0,5–0,7 CPU của gateway (trần 1). Đông hơn khoảng 1,5–2 lần nữa thì gateway thành chỗ nghẽn.
- `inventory` và `core` đang để `max_fails=0` mà không có `max_conns`, tức có thể sụp theo kiểu thứ hai. Chưa đo với nhiều kết nối như ở đây.
- Mức 300 chỉ thử với 0,25 và 1 CPU.
- Hai lượt đầu (`over2-*`) có JVM còn nguội: cũng kết luận như vậy nhưng số thấp hơn nhiều, không dùng trong bảng nào.
- Mỗi cấu hình một lượt, k6 cùng máy với hệ thống. Chênh lệch 5–10 lần thì không phải do nhiễu; chênh lệch giữa mức 200 và 300 thì có thể.
