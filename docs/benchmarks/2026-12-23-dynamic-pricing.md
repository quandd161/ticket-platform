# Giá động: thu được gì, tốn gì, và người mua có bị đổi giá không?

- Ngày: 2026-12-23. Liên quan: [ADR-0023](../adr/0023-dynamic-pricing.md)
- Batch: `raw/20261223-pricing/` (thị trường, mô phỏng), `raw/20261223-pricing-cost/` (chi phí). Chạy lại: `scripts/bench-pricing.sh`, `scripts/simulate-pricing.py`
- Cấu hình: monolith 2 CPU, Postgres 2 CPU, k6 cùng máy.

**Người mua ở đây là mô hình giả định, không phải dữ liệu thật.** Con số doanh thu chỉ cho thấy thuật toán phản ứng thế nào, không dự báo được một buổi diễn thật.

## Kết quả chính

- **Vé nóng: thu 4,04 tỉ thay vì 3,00 tỉ (+35%).** Giá cố định hết vé ở phút 15 trên 30, giá động bán tới phút 29.
- **Vé ế: thu ít đi 19%** (0,96 so với 1,18 tỉ), dù bán thêm 44% số vé. Nhu cầu vừa đủ thì cũng ít đi 4%. Thuật toán nhắm tới bán hết vé, không nhắm tới nhiều tiền nhất.
- **Không ai trong 5.134 người mua ở giá động phải trả nhiều hơn giá đã thấy.** Nếu chốt giá lúc checkout thì 1.787 người (35%) sẽ gặp giá cao hơn.
- **Không thấy chi phí**: số đơn/giây và CPU mỗi đơn như nhau dù giá đứng yên hay đổi mỗi giây.
- Đo thử tìm ra hai câu SQL chậm, đều đã sửa (mục 4).

## 1. Thị trường giả định

Sáu suất diễn bán song song, đúng nhịp thật 30 phút, mỗi suất 2.000 vé, giá gốc 1,5 triệu. Giá động: khoảng 0,75–3 triệu, chu kỳ 60 giây, mỗi lần đổi tối đa 10%.
Mỗi người có một mức giá cao nhất chấp nhận được, phân bố đều 0,3–3 triệu; xem trang 0–30 giây rồi giữ vé; điền thông tin 10–110 giây rồi checkout. Giá cố định và giá
động gặp đúng cùng một dãy người mua. Đơn giữ chỗ coi như đã trả tiền.

| Nhu cầu | Cách tính giá | Bán | Doanh thu | Giá trung bình | Giá thấp nhất–cao nhất | Vé cuối cùng |
|---|---|---|---|---|---|---|
| Nóng, 4 người/giây | cố định | 2.000 | 3,00 tỉ | 1,50 triệu | 1,50 | phút 15 |
| | động | 2.000 | **4,04 tỉ** | 2,02 triệu | 1,38–2,53 | phút 29 |
| Vừa, 2 người/giây | cố định | 1.988 | **2,98 tỉ** | 1,50 triệu | 1,50 | phút 30 |
| | động | 2.000 | 2,85 tỉ | 1,42 triệu | 1,33–1,57 | phút 29 |
| Ế, 0,8 người/giây | cố định | 786 | **1,18 tỉ** | 1,50 triệu | 1,50 | phút 30 |
| | động | 1.134 | 0,96 tỉ | 0,84 triệu | 0,75–1,50 | phút 30 |

- **Phút đầu tiên giá luôn bị hạ oan**, kể cả vé nóng: 1,50 → 1,38 triệu. Thuật toán đếm vé lúc checkout, mà người mua mất khoảng một phút điền thông tin, nên phút đầu
  trông như gần như không ai mua. Vé nóng mất thêm hai chu kỳ mới về lại giá gốc. Ở nhu cầu vừa, đây là lý do chính làm giá động thua giá cố định.
- Vé ế: giá chạm sàn ở phút 11 rồi đứng đó. `minPrice` là thứ quyết định thu được bao nhiêu trong trường hợp này.
- Mỗi trường hợp chỉ chạy một lần trên hệ thống thật, nên chênh lệch 4% ở nhu cầu vừa là nhỏ. Mô phỏng 40 lần cũng ra cùng hướng (2,85 so với 2,96 tỉ).

## 2. Người mua thấy giá nào, trả giá nào

Trong 5.134 đơn của ba suất giá động:

| | Số đơn | |
|---|---|---|
| Trả **nhiều hơn** giá đã thấy lúc quyết định mua | **0** | |
| Trả ít hơn giá đã thấy | 1.522 | 30% |
| Sẽ phải trả nhiều hơn, nếu tính giá lúc giữ vé và không có 60 giây bảo vệ | 448 | 9% |
| Sẽ phải trả nhiều hơn, nếu tính giá lúc checkout | 1.787 | 35% |

Phần "trả ít hơn" là cái giá của luật bảo vệ, cộng với những lần giá vừa giảm. `priceMismatches` bằng 0 ở mọi suất.

## 3. Chi phí

64 người liên tục, 20 giây mỗi lượt, 3 lượt mỗi cách, vòng hai đảo thứ tự. "Đổi giá" = mỗi giây một lần, trên khu giá đã có 10.000 lần đổi trong lịch sử.

| | Giá đứng yên | Đổi giá mỗi giây |
|---|---|---|
| Giữ vé + checkout | 322 / 329 / 310 đơn/giây | 317 / 316 / 322 đơn/giây |
| Checkout p50 / p99 | 80–83 / 364–383 ms | 81–83 / 375–384 ms |
| CPU mỗi 1.000 đơn, app / Postgres | 3,0–3,1 / 6,1–6,5 s | 3,0–3,2 / 6,3–6,4 s |
| Xem giá | 34.988–35.153 lần/giây | 34.712–35.166 lần/giây |

- Câu tính giá lúc checkout mất 0,20–0,28 ms, có hay không có lịch sử giá cũng vậy.
- Xem giá gần như không chạm DB: khoảng 700.000 lượt xem chỉ tạo ra 20 câu SQL, nhờ cache 1 giây.
- Đếm nhu cầu của một suất trong bảng 1 triệu đơn mất 74–94 ms, và chạy một lần mỗi chu kỳ. Thêm index theo suất diễn không nhanh hơn (75–118 ms), vì phần lớn thời gian là đọc
  `order_item`. Không thêm index.

## 4. Hai lỗi tìm ra khi đo

| Lỗi | Triệu chứng | Sửa |
|---|---|---|
| Kiểm tra `priceMismatches` so từng đơn với từng lần đổi giá | 13.500 đơn × 10.000 lần đổi: quá 30 giây, bị cắt, trang invariant trả `503` | Xếp đơn và giá lên một dòng thời gian rồi quét một lượt: 56 ms. Đã đối chiếu với công thức lúc bán trên 13.492 vé có giờ ngẫu nhiên và giờ trùng ranh giới: khớp hết |
| Câu nạp giá vào cache đọc cả lịch sử giá | 24 ms mỗi lần nạp, tức mỗi giây một lần cho mỗi suất diễn đang có người xem | Tìm mốc trước rồi vào thẳng index: 0,08 ms |

Lỗi thứ hai được sửa sau khi batch đầu đã chạy, nên phần chi phí được đo lại bằng batch riêng. Phần thị trường chạy với bản chưa sửa; câu đó không ảnh hưởng tới giá.

## 5. Mô phỏng dùng để chọn thuật toán

`scripts/simulate-pricing.py`, 40 lần mỗi ô, doanh thu tính bằng tỉ:

| Nhu cầu | Trễ từ lúc giữ vé tới lúc đếm được | Cố định | So tổng đã bán với kế hoạch | So tốc độ hiện tại (đã chọn) |
|---|---|---|---|---|
| Nóng | 0 | 3,00 | 3,60 | **4,25** |
| Nóng | 60 giây | 3,00 | 3,31 | **4,05** |
| Nóng | 240 giây | **3,00** | 2,18 | 2,69 |
| Vừa | 60 giây | **2,96** | 2,81 | 2,85 |
| Ế | 60 giây | **1,20** | 0,96 | 0,97 |

- Trễ 4 phút, như khi đợi trả tiền mới đếm, thì giá động **thua** giá cố định ngay cả với vé nóng. Vì vậy app đếm từ lúc checkout.
- Hệ thống thật (trễ trung bình khoảng 60 giây) khớp với dòng 60 giây: 4,04 / 2,85 / 0,96.

## Giới hạn và điều chưa giải thích được

- Người mua giả định không đợi giá xuống, không quay lại, không mua để kéo giá. Người thật thì có.
- **Batch đầu có một lượt mua chỉ đạt 161 đơn/giây**, các lượt khác 286–485. Bước giữ vé, vốn không dùng tới giá, cũng chậm đúng như vậy và các câu SQL không lâu hơn, nên không phải
  do giá động; chưa rõ nguyên nhân. Batch đo lại không gặp.
- Chưa đo giá động khi tách service, và chưa đo nhiều instance cùng chạy (chỉ có test).
