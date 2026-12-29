# Nhiều instance cho service `inventory`

- Ngày đo: 2026-12-29, batch `raw/20261229-inventory-instances/` (máy: `machine.json`). `raw/20261229-inventory-instances-discarded/` là các lượt đo sai cách, không dùng để so sánh
- Chạy lại: `INVENTORY_DB_POOL=7 PART=faults scripts/bench-inventory-instances.sh` (~4 phút), `PART=scale` (~4 phút), `STRATEGY=V2B_LOCK_LATE_PRECHECK` để đo v2b
- Quyết định liên quan: [ADR-0016](../adr/0016-split-services.md) mục 8, [ADR-0021](../adr/0021-failure-handling.md) mục 7

## Tóm tắt

- **Với v3 (Redis + Kafka): chạy nhiều instance được.** Dừng, giết, treo lần lượt từng instance trong ba instance, số vé giữ được vẫn ~1.530/giây. Trước khi sửa, cả hệ thống sập dù còn hai instance sống.
- **Với v2b (mặc định, kho trong Postgres): chưa được.** Một instance bị treo là không ai giữ được vé, vì nó đang cầm khoá dòng kho nóng. Thêm instance cũng không nhanh hơn. Dùng v2b thì chạy một instance.
- Không lượt nào sai tiền, đơn hay vé, kể cả những lượt sập.
- **Một trong bảy lượt v3 với gateway cuối bị sập và chưa rõ vì sao** (mục 4).

## Cách đo

Cả bản tách service trong một project riêng: `inventory` 3 × 1 CPU, gateway 1 CPU, `core` 1 CPU, Postgres 2 CPU. Mỗi giây 1.500 lượt giữ vé (v2b: 400) và 30 người mua trọn vẹn tới lúc trả tiền, cùng 600 người xem trực tiếp.
Bước nào lỗi thì client gửi lại sau 1 giây với cùng Idempotency-Key.

Giây 10: dừng hẳn hoi instance 1 rồi bật lại. Giây 45: `kill -9` instance 2, bật lại ở giây 52. Giây 85: treo instance 3 trong 15 giây (các lượt cuối: 50–60 giây).
"Cũ" là code ở commit `7f59e0f`, chỉ thêm số instance.

## 1. Mất từng instance, v3

| | Cũ (1 lượt) | Mới (6 lượt, không tính lượt ở mục 4) |
|---|---|---|
| Giữ được / muốn giữ | 121.393 / 183.600 | gần như đủ (thiếu nhiều nhất 125 trên 229.500, do k6 không kịp gửi) |
| Lần giữ vé bị lỗi | 58.233 | 6–57 |
| Lần checkout bị lỗi | 2.566 | 0–1 |
| Giữ vé, gồm cả gửi lại: p99 / lâu nhất | 31 / 58 giây | 0,06–0,1 / 5,1 giây |
| 5 giây tệ nhất | 0 vé | ~1.480 vé/giây |

**Vì sao bản cũ sập, và đã sửa gì:**
1. **Gateway chia đều theo lượt.** Instance vừa bật lại có JVM nguội nhưng vẫn nhận 1/3 số request, nên kéo cả hệ thống xuống còn 640 vé/giây khi không còn gì hỏng. → `least_conn`, và hỏi instance khác đúng một lần khi không
   có trả lời. Gửi lại được vì giữ vé bắt buộc có Idempotency-Key.
2. **Người xem trực tiếp phải đếm riêng.** Kết nối SSE kéo dài hàng giờ. Đếm chung với `least_conn` thì instance vừa bật, chưa có ai xem, sẽ nhận mọi lượt giữ vé (suy ra từ cách `least_conn` đếm, không đo riêng).
3. **`core` gọi `inventory` qua DNS**, JVM nhớ một địa chỉ trong 3 giây. Trúng instance đang khởi động thì mọi checkout trong lúc đó đều lỗi. → đi qua cổng nội bộ 8081 của gateway.
4. **Relay event không nhả khoá khi dừng**, nên instance khác phải chờ tới 10 giây mới làm tiếp. → nhả khoá lúc dừng. Khi bị giết hay bị treo thì vẫn chờ khoá hết hạn: khoảng 16.000 hold vào Postgres muộn chừng 10 giây, không mất hold nào.

Vài chục lỗi còn lại đều rơi vào lúc danh sách instance đang đổi (nghi là nginx bỏ dở lượt gửi lại khi DNS vừa cập nhật; chưa chứng minh). Người xem trên instance bị treo mất tối đa khoảng 50 giây mới nhận lại dữ liệu: 25 giây
im lặng rồi bị ngắt, và có thể nối lại trúng chính nó thêm một lần 25 giây.

## 2. v2b: thêm instance là chậm đi

Bão giữ vé, 400 người liên tục, trung bình hai vòng 15 giây:

| `inventory` | Kết nối Postgres | Vé/giây |
|---|---|---|
| 1 instance | 20 | 1.222 |
| 1 instance | 60 | 535 |
| 3 instance | 3 × 20 = 60 | 632 |
| 3 instance | 3 × 7 = 21 | 1.179 |

Cái làm chậm là **tổng số kết nối**, không phải số instance: 60 phiên xếp hàng chờ một dòng thì Postgres tốn CPU cho việc xếp hàng. Vì vậy có `INVENTORY_DB_POOL`: tăng instance thì giảm nó, giữ tổng khoảng 20.
Dù chia đúng, 3 instance chỉ bằng 1, vì trần nằm ở Postgres.

**Khi quá tải, gateway không được gạch tên instance.** Muốn giữ 2.000 vé/giây khi chỉ làm được ~1.100 (3 × 7 kết nối, mỗi cách một lượt):

| | Lỗi một lần thì nghỉ 5 giây (`max_fails=1`) | Không gạch tên (`max_fails=0`) |
|---|---|---|
| Lần giữ vé bị lỗi | 80.194 | 4.522 |
| Giữ được | 19.965 | 23.634 |
| Khoảng 5 giây không ai giữ được vé | 2 | 0 |

Lúc quá tải thì instance nào cũng có request quá giờ, nên cả ba cùng bị gạch tên. Đây vẫn là quá tải: chặn từ trước là việc của phòng chờ.

## 3. v2b: một instance treo, tất cả đứng

Trong lúc instance 3 bị treo, hai instance sống gần như không giữ được vé nào (0–9 vé trong 15 giây, ở cả 5 lượt). Ghi lại phiên nào đang cầm khoá (`v2b-lock-holders-*.txt`):

- **Không giới hạn:** instance bị treo sau khi `UPDATE` dòng kho mà chưa kịp gửi `COMMIT`. Postgres giữ khoá cho nó ít nhất 19 giây, 17 phiên khác xếp hàng. Máy mất mạng hẳn thì còn lâu hơn nhiều.
- **Đã thêm `idle_in_transaction_session_timeout` 3 giây:** Postgres huỷ transaction bị bỏ dở. Nhưng instance treo có 7 phiên cùng xếp hàng, phiên nào tới lượt cũng được giao khoá rồi giữ đủ 3 giây, tổng khoảng 21 giây.
  Vậy giới hạn này **chặn được việc đứng vô hạn, chưa chặn được việc đứng**. Trong thí nghiệm treo 15 giây thì nó không giúp gì.
- **JVM nguội cũng vậy:** instance vừa bật cầm khoá 1–2 giây mỗi lượt vì chưa kịp gửi `COMMIT`. Có ba instance thì instance chậm nhất quyết định tốc độ của cả ba.

Muốn hết hẳn thì khoá không được chờ client: `UPDATE` và `COMMIT` phải tới Postgres trong cùng một lượt gửi. Đã làm ngay sau đó: [báo cáo](2026-12-29-v2b-commit-together.md). v3 không bị vì trừ kho là một script Lua, chạy xong ngay trong Redis.

## 4. Lượt xấu chưa giải thích được

Lượt `last` (v3) sập từ giây 10: 77.597 lần giữ vé lỗi, 234 người bỏ cuộc lúc checkout. Tiền và vé vẫn khớp. Khác các lượt kia, `docker stop` mất 23 giây thay vì 1, và cả bước trả tiền cũng lỗi dù không đi qua `inventory`, trong khi CPU của
`inventory` rảnh. Nghi ổ đĩa chậm từng đợt (máy này đã từng bị), nhưng lượt đó chưa ghi fsync. Bốn lượt sau cùng cấu hình đều tốt, kể cả một lượt có fsync p99 34 ms, nên nghi vấn này
cũng chưa chắc. Script giờ ghi fsync ở mọi lượt sự cố.

## 5. Thêm instance thì v3 nhanh hơn bao nhiêu

Trung bình hai vòng 15 giây, 400 người giữ vé liên tục:

| Vé/giây | 1 instance | 2 instance | 3 instance |
|---|---|---|---|
| Gateway cũ | 4.605 | 8.368 | 11.317 |
| Gateway mới | 3.873 | 13.105 | 12.085 |

- **1 → 2 instance: gấp khoảng 2–3 lần.**
- **Instance thứ ba chưa rõ có ích không.** Lúc đó mỗi instance chỉ dùng khoảng 2/3 CPU của nó, nên nghẽn ở chỗ khác. Máy còn rảnh 12–22%, nên không thể nói chắc là do máy đo.
- Hai vòng của cùng một mức lệch nhau tới 35%; đừng đọc chênh lệch giữa gateway cũ và mới ở bảng này.

## Giới hạn

- Phần lớn tình huống một lượt; k6 cùng máy với hệ thống.
- Postgres, Redis, Redpanda, gateway và `core` vẫn chỉ có một.
- Lượt sự cố chỉ có vé đứng, chưa có ghế ngồi. Ghế luôn ghi Postgres nên cũng có thể gặp chuyện ở mục 3, dù chỉ với người tranh cùng ghế hoặc cùng quota.
