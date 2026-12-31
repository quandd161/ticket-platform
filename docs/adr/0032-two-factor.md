# ADR-0032: Đăng nhập hai lớp, bắt buộc với admin

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0015](0015-identity-and-rate-limit.md), [ADR-0031](0031-organizer-permissions.md)

## Bối cảnh

Tài khoản admin cấp quyền cho người khác, huỷ suất diễn và duyệt chuyển tiền, mà chỉ có mật khẩu bảo vệ. Ai chiếm được hộp thư của admin cũng đặt lại được mật khẩu đó.

## Quyết định

1. **Lớp thứ hai là mã 6 số từ ứng dụng xác thực** (TOTP, RFC 6238: SHA-1, 30 giây, mọi ứng dụng đều hiểu). Không cần dịch vụ ngoài, và không đi qua email, vì email đã là đường đặt lại mật khẩu.
2. **Admin bắt buộc, người khác tuỳ ý.** Admin chưa bật vẫn đăng nhập và mua vé được, nhưng mọi API quản lý và API cổng trả `403 two-factor-not-set-up`. Nhờ vậy admin mới, hay admin có từ
   trước, tự cài được mà không ai phải mở đường riêng. Trang tài khoản mời ban tổ chức bật; API nhận mọi tài khoản.
3. **Token ghi lại phiên đã qua lớp thứ hai** (claim `2fa`), nên `inventory`, `queue` và `dashboard` kiểm tra được mà không hỏi ai.
4. **Mọi token đều cấp ở `AccountSessions.open`, và chỗ đó từ chối khi tài khoản đã bật hai lớp mà người gọi chưa qua.** Đăng nhập, đặt lại mật khẩu, đổi mật khẩu, xác minh email đều đi qua đó.
5. **Đăng nhập một bước ở phía server:** thiếu mã thì trả `403 two-factor-code-required`, client hỏi mã rồi gửi lại cả mật khẩu lẫn mã. Không phải giữ trạng thái "mới qua một nửa".
6. **Đặt lại mật khẩu qua email không thay được lớp thứ hai.** Mật khẩu đổi xong nhưng vẫn phải đăng nhập bằng mã.
7. **Mỗi mã dùng một lần**: chỉ nhận bước 30 giây lớn hơn bước vừa dùng, bằng một câu `UPDATE` có điều kiện. Nhận lệch một bước mỗi phía cho đồng hồ điện thoại sai.
8. **Năm lần sai thì chặn 15 phút**, đếm trước rồi mới so nên đoán song song không lách được. Chủ tài khoản nhận thư, vì người đang đoán đã biết mật khẩu. Đoán liên tục thì trung bình phải mất
   khoảng hai năm mới trúng.
9. **Mười mã dự phòng**, mỗi mã một lần, chỉ hiện lúc bật. Hết cả thì một admin khác gỡ hai lớp cho mình; không ai tự gỡ được.
10. **Bật hai lớp phải gõ lại mật khẩu và một mã đúng**, rồi mọi phiên khác kết thúc. Đang bật mà chuyển sang điện thoại khác thì cần thêm mã của máy cũ.
11. **Khoá trong DB được mã hoá bằng `TWO_FACTOR_KEY`** (AES-256-GCM), mã dự phòng thì băm bằng cùng khoá: lộ bản sao lưu DB chưa đủ để đăng nhập. Khoá này tách khỏi `JWT_SECRET`, để đổi khoá ký
    token không làm mọi admin mất hai lớp.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Gửi mã qua email | Ai có hộp thư thì có cả hai lớp |
| Gửi mã qua SMS | Cần nhà cung cấp, tốn tiền, và SIM bị chiếm được |
| Passkey (WebAuthn) | Chống được cả trang giả mạo, điều mà mã 6 số không làm được. Nhiều code hơn và cần tên miền HTTPS thật; nên là bước sau |
| Chỉ hỏi mã khi làm việc nguy hiểm | Đỡ phiền hơn, nhưng phải xếp loại từng API, mà API quản lý nào cũng xem được dữ liệu nhạy cảm |
| Admin chưa bật thì không cho đăng nhập | Admin đầu tiên và mọi admin cũ bị khoá ở ngoài |

## Hệ quả

- **Chạy thật phải đặt `TWO_FACTOR_KEY`**, và cất nó: mất hoặc đổi khoá này thì không đọc được khoá nào trong DB, mọi người phải cài lại (`DELETE FROM two_factor`). Bản nhiều vùng thì hai vùng dùng
  chung một giá trị.
- **Admin có từ trước phải cài ngay lần tới vào trang quản lý.** Tới lúc họ cài, ai biết mật khẩu của họ thì cài thay được; chủ thật nhận thư báo.
- Chỉ còn một admin mà mất cả điện thoại lẫn mã dự phòng thì phải vào DB: `DELETE FROM two_factor WHERE user_id = ...`.
- Mã 6 số không chống được trang giả mạo chuyển mã đi ngay trong lúc bạn gõ.
- Lấy trộm token đang dùng thì vẫn vào được tới khi token hết hạn (12 giờ) hoặc bị thu hồi.
- Người biết mật khẩu cố tình gõ sai thì chủ tài khoản cũng bị chặn 15 phút. Đổi mật khẩu là hết.
- Chế độ dev không đòi hai lớp với API quản lý, nhưng tài khoản đã bật thì đăng nhập vẫn hỏi mã.

## Kiểm chứng

- `TotpTests`: các giá trị mẫu của RFC 6238 và RFC 4648, lệch đồng hồ.
- `TwoFactorTests`: từng đường cấp phiên, phiên mở từ trước, một mã gửi song song, đoán song song, cài dở, đổi điện thoại, mã dự phòng, admin gỡ cho nhau.
- Thử tay bằng Chrome ở chế độ thật, với một bản TOTP viết riêng đóng vai điện thoại. Chưa quét bằng ứng dụng thật trên điện thoại.
