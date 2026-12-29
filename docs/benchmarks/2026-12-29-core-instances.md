# Nhiều instance cho service `core`

- Ngày đo: 2026-12-29, batch `raw/20261229-core-instances/` (máy: `machine.json`)
- Chạy lại: `SERVICE=core PART=faults scripts/bench-inventory-instances.sh` (~4 phút), `PART=scale` (~4 phút)
- Quyết định liên quan: [ADR-0016](../adr/0016-split-services.md) mục 9

## Tóm tắt

- **`core` chạy nhiều instance được.** Dừng, giết, treo lần lượt từng instance trong ba instance: 13 và 21 lần gọi bị lỗi, so với 3.457 và 4.840 ở bản cũ. Không ai phải bỏ cuộc.
- Code Java không đổi. Chỉ sửa gateway và cách `inventory` gọi `core`.
- Tiền, đơn, vé và kho khớp ở cả sáu lượt sự cố, kể cả lượt cũ.
- Lúc một instance **bị treo** vẫn thấy rõ: tốc độ mua có lúc còn khoảng 70%, có người chờ tới 12 giây, có vé tới muộn 15 giây.
- 2 instance bán nhanh hơn 1 khoảng 2–3 lần. Instance thứ ba không thấy nhanh thêm, vì Postgres (2 CPU) đã chạm trần.

## Cách đo

Bản tách service trong một project riêng: `core` 3 × 1 CPU, mỗi instance 7 kết nối Postgres; `inventory`, gateway 1 CPU; Postgres 2 CPU; kho v2b mặc định. Mỗi giây có 80 người mua trọn vẹn (giữ vé → checkout → trả tiền),
20 lượt chỉ giữ vé và 200 lượt xem sự kiện, trong 120 giây. Bước nào lỗi thì client gửi lại sau 1 giây.

Giây 10: dừng hẳn hoi instance 1 rồi bật lại. Giây 45: `kill -9` instance 2, bật lại ở giây 52. Giây 85: treo instance 3 trong 15 giây.
"Cũ" là gateway và cách gọi `core` ở commit `be59b2b`, chỉ thêm số instance.

## 1. Mất từng instance

Bốn lượt lúc ổ đĩa bình thường (fsync p50 0,6–0,8 ms), chạy theo thứ tự cũ, mới, cũ, mới:

| | Cũ 1 | Cũ 2 | Mới 3 | Mới 4 |
|---|---|---|---|---|
| Lần gọi lỗi: giữ vé / checkout / trả tiền / xem | 25 / 421 / 1.239 / 1.772 | 421 / 1.651 / 1.137 / 1.631 | 0 / 0 / 6 / 7 | 0 / 2 / 16 / 3 |
| Đơn đã trả tiền (muốn: ~9.600) | 8.094 | 8.316 | 9.547 | 9.498 |
| Lượt k6 không kịp gửi | 6.176 | 5.161 | 90 | 169 |
| Checkout, gồm cả gửi lại: p99 / lâu nhất | 12,3 / 24 giây | 12,9 / 24 giây | 0,5 / 6,8 giây | 1,2 / 7,2 giây |
| Xem sự kiện: p99 / lâu nhất | 22 / 55 giây | 22 / 47 giây | 0,2 / 6,7 giây | 0,7 / 7,1 giây |
| Từ lúc mở thanh toán tới lúc có vé: p50 / p99 / lâu nhất | 8 / 53 / 81 giây | 12 / 42 / 65 giây | 0,3 / 8,5 / 15 giây | 0,3 / 9,2 / 15 giây |

**Vì sao bản cũ sập.** Không phải vì mất instance, mà vì instance **quay lại**. Ở cả hai lượt, mọi thứ vẫn ổn trong lúc instance 1 tắt; tốc độ tụt từ 80 xuống 25–30 người/giây ở giây 30–40, khi nó vừa bật xong và chưa có gì khác hỏng.
JVM nguội dùng hết 1 CPU mà vẫn được chia 1/3 số request, trong khi hai instance kia chỉ dùng 0,3–0,5 CPU. Hàng chờ dồn lại và không hồi phục được, vì sự cố tiếp theo đến ở giây 45.

**Đã sửa:**
1. Gateway chia cho instance đang ít việc nhất (`least_conn`), nên instance nguội tự nhận ít hơn.
2. Không có trả lời trong 6 giây thì hỏi instance khác đúng một lần. `POST` chỉ được gửi lại ở các API mà gửi hai lần vẫn ra một kết quả (ADR-0016 mục 9 có danh sách).
3. `inventory` gọi `core` qua cổng nội bộ 8082 của gateway, thay vì qua DNS với một địa chỉ được nhớ sẵn.

Ba thứ được đo chung, nên không biết mỗi thứ góp bao nhiêu.

**Còn lại gì ở bản mới:**
- **Instance bị treo (giây 85–100):** có lúc chỉ còn 56–57 người mua xong mỗi giây, chậm nhất 12 giây. Request trúng nó phải chờ đủ 6 giây rồi mới sang instance khác, và một lượt mua gồm nhiều request nên có thể trúng hai lần (suy ra từ cấu hình, không lần theo từng request).
- **Vé tới muộn:** đơn thuộc phần Kafka của instance bị giết hay bị treo phải chờ hết session của consumer, 10 giây. Có 5 và 36 đơn chờ quá 10 giây.
- **22 lần trả tiền lỗi** có thể là lúc gọi cổng thanh toán giả, đường duy nhất trong bước này cố ý không gửi lại. k6 chỉ ghi mẫu 2% số lỗi và hai lượt này không có mẫu nào, nên chưa xác nhận được.

## 2. Hai lượt mới lúc ổ đĩa chậm

Hai lượt mới đầu tiên trúng đợt SSD chậm. Không so được với bảng trên, nhưng cho thấy bản mới cũng không che được một ổ đĩa chậm:

| | Mới 1 | Mới 2 |
|---|---|---|
| fsync p50 / p99 | 7,7 / 84 ms | 4,8 / 62 ms |
| Lần gọi lỗi: giữ vé / checkout / trả tiền / xem | 1.316 / 2.463 / 565 / 40 | 39 / 215 / 61 / 10 |
| Đơn đã trả tiền | 7.246 | 9.224 |
| Checkout p99 / lâu nhất | 16,7 / 31 giây | 6,5 / 15 giây |
| Có vé: p50 / lâu nhất | 9,7 / 44 giây | 3 / 73 giây |

## 3. Thêm instance thì nhanh hơn bao nhiêu

150 người mua liên tục, 20 giây mỗi vòng, tổng kết nối Postgres giữ khoảng 20:

| Người mua xong/giây | 1 instance | 2 instance | 3 instance |
|---|---|---|---|
| Vòng 1 | 92 | 178 | 203 |
| Vòng 2 | 62 | 229 | 221 |
| CPU Postgres đã dùng (trần 40 CPU-giây) | 19–23 | 35–40 | 38–41 |

- 1 instance thì `core` nghẽn CPU. Từ 2 instance trở lên thì Postgres dùng gần hết 2 CPU của nó.
- **Số tuyệt đối đừng tin nhiều:** phần này chạy ngay sau lượt "mới 2", lúc ổ đĩa đang chậm, và không ghi fsync riêng. Hai vòng cùng một mức lệch nhau tới một phần ba.

## Giới hạn

- Mỗi bản chỉ có hai lượt so được với nhau; k6 cùng máy với hệ thống.
- Chưa thử nhiều instance cho cả `core`, `inventory` và `queue` cùng lúc, và chưa đo với v3.
- Gateway, Postgres, Redis, Redpanda vẫn chỉ có một.
- Bán lại, soát vé và API admin không nằm trong bài đo; việc chúng chịu được nhiều instance là do đọc code, không phải do đo.
- Lượt "cũ 2" từ giây 90 có thêm lỗi `inventory` không trả lời, trong khi `inventory` không bị động tới. Chưa tìm hiểu.
