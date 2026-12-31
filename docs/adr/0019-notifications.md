# ADR-0019: Hàng đợi thông báo

- Trạng thái: Accepted — 2026-12-23

## Bối cảnh

Ba loại thư: vé và hoàn tiền (khách đang chờ), nhắc giờ mở bán (hàng trăm nghìn người cùng lúc), báo có vé trả lại (vài vé, đến trước được trước). Nhà cung
cấp email giới hạn tốc độ và thỉnh thoảng lỗi.

## Quyết định

1. **Hàng đợi là bảng `notification` trong Postgres**, ghi cùng transaction với việc chính. Đơn có vé thì chắc chắn có thư; đơn rollback thì không.
2. **Nhận việc rồi mới gửi.** Lấy một lô, lùi `send_at` thêm 60 giây, commit, rồi mới gọi nhà cung cấp. App chết giữa chừng thì sau 60 giây thư quay lại hàng.
3. **Không gửi trùng**: id thông báo là khoá idempotency phía nhà cung cấp, `dedup_key` chặn tạo hai thông báo cho cùng một việc.
4. **Hai mức ưu tiên.** Mỗi vòng chỉ lấy số thư gửi được ngay, thư gấp trước. Một đợt nhắc lớn không chắn đường thư báo vé.
5. **Nhắc giờ mở bán là thư hẹn giờ**, ghi sẵn vào hàng lúc user đăng ký. Tới giờ không phải tạo hàng loạt. Quá giờ mở bán mà chưa gửi được thì bỏ.
   Đợt bị dời thì mọi lời nhắc của nó được đặt lại với id mới, kể cả thư đã gửi, để ai đã đọc giờ cũ cũng biết giờ mới. Đợt bị xoá thì lời nhắc chưa gửi bị bỏ, không có thư báo.
6. **Có vé trả lại thì báo từng nhóm 100 người**, ai đăng ký trước được báo trước. Vài vé trả lại không đáng để hàng nghìn người cùng quay lại.
7. **Nhà cung cấp giả lập nằm trong app** (`/mock-mail`): không thư nào ra ngoài.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Kafka, mỗi mức ưu tiên một topic | Không hẹn giờ được, thử lại từng thư khó, và vẫn cần outbox |
| Redis sorted set | Hẹn giờ tốt, nhưng không cùng transaction với đơn |
| Gửi thư ngay trong request | Nhà cung cấp chậm hay lỗi là kéo theo đơn hàng |

## Hệ quả

- Tốc độ gửi tính cho mỗi instance. Chạy N instance thì chia `rate-per-second` cho N.
- Nhắc N người mất N / tốc độ giây. Mặc định 200 thư/giây và nhắc trước 15 phút thì kịp 180.000 người; nhiều hơn phải nhắc sớm hơn hoặc tăng tốc độ.
- Thư gấp liên tục nhiều hơn tốc độ gửi thì thư hàng loạt không đi được. Chấp nhận, vì nó có hạn dùng.
- Thư đã xong bị xoá sau 60 ngày (`ticketing.notification.keep-for`), thư chưa gửi thì giữ. Khoá chống trùng mất theo.
- Thư báo vé không kèm mã QR: thư bị lộ thì vé không lộ theo.
- Chỉ có email.

## Kiểm chứng

`NotificationTests`: nhà cung cấp lỗi 40% mà mỗi người vẫn nhận đúng một thư, thư gấp vượt đợt gửi lớn, app chết giữa chừng. Số đo: `PART=notify` trong
`scripts/bench-after-sale.sh` ([báo cáo](../benchmarks/2026-12-23-p6-after-sale.md)).
