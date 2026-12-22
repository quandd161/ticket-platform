# P1 `payment` — bão callback thanh toán (kịch bản 3)

- Ngày: 2026-12-22, máy `may-chinh` (i3-13100, 8 CPU; app 2 CPU, Postgres 2 CPU). Mỗi chiến lược chạy **một lượt**.
- 3.000 user, 100 VU. Mỗi user: giữ 1 vé → checkout → mở thanh toán → trả tiền (90% thành công, 10% bị từ chối).
- Cổng giả lập: trễ 50 ms mỗi lời gọi, 5% trả lỗi, 50% webhook gửi hai lần, webhook trễ ngẫu nhiên 0–30 giây, 10% webhook mất.
- Chạy lại: `scripts/bench-payment-storm.sh`. Dữ liệu: [`raw/p1-payment-storm`](raw/p1-payment-storm).

Mục đích là kiểm tra tính đúng, không phải tìm throughput tối đa.

## Kết quả

| | v2b+precheck | v3 |
|---|---|---|
| Giao dịch cổng đã thu tiền | 2.705 | 2.692 |
| Đơn `PAID` | **2.705** | **2.692** |
| Giao dịch bị từ chối = đơn `PAYMENT_FAILED` | 295 | 308 |
| Webhook trùng đã bỏ qua | 1.328 | 1.359 |
| Payment được đối soát tìm ra (webhook mất) | 320 | 290 |
| Lần gọi lại vì cổng lỗi | 152 | 173 |
| Vi phạm invariant (API và SQL) | 0 | 0 |
| Thời gian tới khi payment cuối có kết quả | 114 s | 107 s |

Không đơn nào thu tiền hai lần, không khoản tiền nào bị bỏ quên, kể cả ở cổng. Không phát sinh khoản hoàn tiền nào, vì không
đơn nào hết hạn trong lúc chạy. Các nhánh hoàn tiền chỉ được kiểm tra bằng `PaymentFlowTests`.

## Độ trễ

| | v2b p50 / p99 | v3 p50 / p99 |
|---|---|---|
| Checkout | 199 / 1.228 ms | 320 / 1.510 ms |
| Mở thanh toán (gồm 50 ms của cổng) | 844 / 2.604 ms | 994 / 2.956 ms |
| Tốc độ | 57 đơn/s | 51 đơn/s |

App dùng hơn 99% CPU được cấp và pool 20 connection đầy (72–80 request chờ) ở cả hai lượt. Cổng giả lập chạy trong chính app,
nên mỗi đơn cộng cả việc của "ngân hàng" lẫn webhook vào cùng 2 CPU đó. App cũng không được warm-up. Vì vậy **không dùng các
số này để so v2b với v3** hay để ước lượng sức chứa.

## Rủi ro thấy được

Webhook mất phải được tìm ra trong 2 phút ân hạn của đơn. Đối soát bắt đầu sau 1 phút, mỗi vòng cách nhau 30 giây và hỏi cổng
**tuần tự**. Với cổng trễ 50 ms, 600 giao dịch chưa xong đã làm một vòng dài ít nhất 30 giây, tức là hết phần dư. Vượt mức đó,
tiền của webhook mất có thể về sau khi vé bị thu hồi: vẫn được hoàn, nhưng user mất vé. Cách sửa: hỏi cổng song song có giới
hạn.

**Đã sửa sau lượt đo trên**, `ticketing.payment.job-concurrency` (mặc định 8). Đo riêng một vòng đối soát, 600 giao dịch đang
chờ, cổng trễ 50 ms, cùng một bản build:

| Số lời gọi cùng lúc | Số vòng đo | Thời gian trung bình một vòng |
|---|---|---|
| 1 (như trước) | 2 | 33,4 s |
| 8 | 3 | 4,3 s |

Suy ra 8 luồng xử lý được khoảng 4.000 giao dịch đang chờ trong 30 giây, nếu cổng vẫn trễ 50 ms. Vượt mức đó, hoặc cổng chậm
hơn, thì rủi ro cũ quay lại. Theo dõi bằng metric `ticketing_payment_job_seconds`. Chưa đo lại toàn bộ kịch bản 3 sau khi sửa.

## Chưa kiểm tra

- Tắt app hoặc Postgres giữa cơn bão (P7), nhiều instance.
- Webhook trễ lâu hơn ân hạn dưới tải.
