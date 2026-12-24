# Nhiều vùng

- Ngày đo: 2026-12-24, batch `raw/20261224-regions/` (máy: `machine.json`)
- Chạy lại: `scripts/bench-regions.sh` (~15 phút; `PART=latency|hot|outage`)
- Quyết định liên quan: [ADR-0024](../adr/0024-multi-region.md)

## Tóm tắt

- **Mất cả một vùng, hoặc mạng giữa hai vùng đứt: không khách nào trả tiền mà mất vé.** Cùng các tình huống đó mà sao chép kiểu thường (không chờ) thì 26 và 119 khách mất trắng.
- **Chờ vùng kia ở mọi COMMIT thì một dòng kho nóng chỉ còn ~5 vé/giây**, so với ~540. Vì vậy chỉ chờ trước khi nhận tiền.
- Khách ở xa mở trang mất 8 ms thay vì 184 ms. Giữ vé và checkout thì vẫn ~185 ms mỗi bước.
- Cái giá: **vùng phụ chết thì cả hai vùng ngừng nhận tiền** cho tới khi người trực can thiệp.

## 1. Cách đo

Hai vùng `vn` và `eu` trên một máy, 16 container. Mọi thứ đi giữa hai vùng qua toxiproxy, trễ 180 ms khứ hồi. Suất diễn thuộc cụm 1, vùng chủ là vn. Mỗi app và mỗi Postgres có 1,5 CPU.

## 2. Khách phải chờ bao lâu

Mỗi nơi 5 khách, 20 giây. Trung vị / p95, ms.

| | Mở trang | Giữ vé | Checkout | Bắt đầu trả tiền | Trả tiền xong → có vé |
|---|---|---|---|---|---|
| **Hai vùng**, khách ở vn | 5 / 28 | 6 / 47 | 8 / 20 | **288** / 401 | 419 / 940 |
| **Hai vùng**, khách ở eu | **8** / 64 | 185 / 195 | 186 / 195 | 494 / 594 | 653 / 1.120 |
| Chỉ có vùng vn, khách ở vn | 4 / 11 | 6 / 11 | 7 / 11 | 34 / 45 | 471 / 480 |
| Chỉ có vùng vn, khách ở eu | 184 / 212 | 185 / 242 | 186 / 194 | 212 / 215 | 648 / 884 |

- Khách ở xa được lợi ở phần xem, là phần có nhiều request nhất.
- **Bước bắt đầu trả tiền chậm thêm khoảng 250–280 ms cho mọi khách, kể cả khách ở gần.** Phải chờ một vòng mạng, và thường phải chờ lượt trước xong đã (tối đa hai vòng).
- k6 giữ kết nối mở sẵn. Trình duyệt thật còn mất vài vòng mạng để bắt tay TCP và TLS, nên khách ở xa còn lợi hơn con số ở đây.

## 3. Cái giá của việc chờ ở mọi COMMIT

50 khách tranh một dòng kho, 12 giây.

| Cách ghi | Trễ giữa hai vùng | Vé/giây | Giữ vé p50 |
|---|---|---|---|
| **Không chờ (đang dùng)** | 180 ms | **541,7** | 78 ms |
| Chờ ở mọi COMMIT | 20 ms | 44,9 | 992 ms |
| Chờ ở mọi COMMIT | 60 ms | 15,8 | 2,6 s |
| Chờ ở mọi COMMIT | 180 ms | **4,8** | 5,3 s |
| Chờ ở mọi COMMIT, chia 16 bucket (v2c) | 180 ms | 52,5 | 790 ms |

Con số gần bằng 1 / độ trễ: 1 / 0,18 = 5,6. Dòng kho bị khoá suốt vòng mạng, nên thêm CPU cũng không nhanh hơn. Ở dòng 180 ms có 23 request quá 10 giây.

**Chờ chung một lượt.** 150 khách mua liên tục: 147 lượt bắt đầu trả tiền mỗi giây, dùng một kết nối database để chờ. Nếu mỗi khách tự chờ bằng transaction của mình thì 20 kết nối chỉ
chờ được 96 lượt mỗi giây (đo bằng pgbench, không làm việc gì khác). Trần thật của cách chờ chung chưa biết: khi đo, app cũng đang bận với phần còn lại của việc mua vé.

## 4. Mất một vùng giữa lúc bán

40 khách mua liên tục 35 giây, nửa ở mỗi vùng, cộng 4 khách chỉ giữ vé. k6 ghi lại mọi điều đã hứa với khách; xong thì đối chiếu với database của vùng còn lại **và với cổng thanh toán**.
"Kiểu thường" là sao chép không chờ gì.

| Tình huống | Hold mất | Đơn mất | Đã trả tiền → có vé | **Mất trắng** | Mã QR đã xem mà vô hiệu |
|---|---|---|---|---|---|
| **Vùng chủ chết** | 1 / 336 | 3 / 302 | 299 → 299 | **0** | 0 / 299 |
| — kiểu thường | 29 / 401 | 26 / 358 | 358 → 332 | **26** | 26 / 345 |
| **Mạng đứt, hai vùng đều sống** | 1 / 267 | 9 / 241 | 230 → 230 | **0** | 0 / 220 |
| — kiểu thường | 129 / 412 | 118 / 371 | 371 → 252 | **119** | 134 / 370 |
| **Vùng phụ chết** | 0 / 492 | 0 / 443 | 443 → 443 | **0** | 0 / 443 |

- "Mất trắng": cổng đã thu tiền, vùng mới không biết đơn đó là gì, không có vé và cũng không được hoàn.
- **Vùng chủ chết:** kịch bản cho mạng hỏng 3 giây trước khi vùng mất hẳn, vì ngoài đời thường như vậy. Không có 3 giây đó thì kiểu thường mất ít hơn.
- **Mạng đứt:** vùng cũ vẫn bán suốt hơn 20 giây sau khi vùng kia đã lên thay. Ở kiểu thường nó thu tiền và phát vé thật cho những đơn sẽ bị xoá. Ở cách đang dùng, nó giữ vé được
  nhưng mọi lượt trả tiền đều nhận 503.
- **Invariant trong database vẫn "đúng" ở cả năm lần, kể cả lần mất 119 khách.** Database còn lại nhất quán với chính nó, nó chỉ không biết mình thiếu gì.
  Muốn thấy thì phải [đối chiếu với sao kê của cổng](2026-12-24-gateway-statement.md).

Khách phải ngừng bao lâu (khoảng dài nhất không ai làm được bước đó, tính từ lúc bắt đầu hỏng):

| Tình huống | Giữ vé | Trả tiền | Trong đó người trực phản ứng |
|---|---|---|---|
| Vùng chủ chết | 11–13 s | 11 s | mạng hỏng 3 s + chờ 5 s, lệnh chuyển vùng ~1,5 s |
| Mạng đứt, khách ở eu | 10 s | 10 s | chờ 5 s, lệnh ~1,2 s |
| Mạng đứt, khách ở vn | không ngừng, nhưng hold sẽ mất | **tới hết giờ bán** | tới khi `rejoin` |
| Vùng phụ chết | dưới 1 s | 9 s | chờ 8 s, lệnh `alone` 0,4 s |

Thời gian phản ứng do script đặt. Người thật sẽ mất vài phút, và khách phải ngừng chừng ấy.

Lần đo thử hôm trước (`raw/20261223-regions-outage-1/`) cho cùng kết quả: mất trắng 0 / 0 / 0, kiểu thường 17 và 115. Cột thời gian ngừng ở lần đó tính sai, đừng dùng.

## 5. Lỗi tìm thấy và đã sửa

| Lỗi | Hậu quả |
|---|---|
| **`rejoin` xoá nhầm vùng.** Script hỏi cửa vào "ai là chủ", mà cửa vào ở vùng bị cô lập trả lời sai | Mất toàn bộ dữ liệu của vùng chủ mới, cả đơn đã trả tiền. Giờ so timeline của Postgres |
| **App không biết mình đã lên làm chủ.** Luồng theo dõi thoát ngay lúc khởi động nếu chạy trước một phép gán | Chuyển vùng xong vẫn từ chối mọi khách. Lúc bị lúc không |
| **Cửa vào chuyển tiếp mà không nói cụm nào**, vùng kia tự đoán lại | Sau khi chuyển vùng, tài khoản và sự kiện mới tạo nhầm cụm |
| `rejoin` bật app trước khi database sẵn sàng | App ở vùng đó chết, script vẫn báo xong |
| Cửa vào chờ vùng không trả lời tới 60 giây | Giờ tối đa 10 giây rồi báo 503 |

Test tích hợp không thấy lỗi nào trong số này. Chạy cả hệ thống rồi phá mới thấy.

## 6. Chưa đo

- Mỗi kịch bản mất vùng chạy một lần trong batch này (và một lần hôm trước). Số hold và đơn mất phụ thuộc đúng lúc phá, không phải một con số cố định.
- Mọi thứ nằm trên một máy: hai vùng tranh nhau CPU, và mạng giả lập không có mất gói hay trễ dao động.
- Chưa thử phòng chờ, soát vé và người xem trực tiếp trong lúc chuyển vùng.
- Dữ liệu ở đây nhỏ. Với database lớn, `rejoin` phải chép lại toàn bộ nên mất nhiều giờ, và suốt thời gian đó cụm chạy không có bản sao.
