# ADR-0015: Tài khoản, JWT và rate limit

- Trạng thái: Accepted — 2026-12-22. Phần Identity đã chốt cho P4 (HANDOFF §2).

## Quyết định

1. **JWT HS256, hết hạn sau 12 giờ.** Kiểm tra chỉ tốn CPU. Dùng thư viện của Spring Security, không tự viết phần chữ ký; không bật cả bộ Spring Security.
2. **Filter đổi token thành header `X-User-Id`** và bỏ header đó nếu client tự gửi. Các module khác không phải sửa gì.
3. **Chế độ dev tin `X-User-Id` của client** (`trust-user-header`, mặc định **bật**) để k6 và `http/*.http` chạy như cũ. Khi tắt: không có token thì
   `401`, và `/api/admin/**` cần tài khoản `ADMIN`. App ghi cảnh báo lúc khởi động khi chế độ này đang bật.
4. **Rate limit là token bucket ở Redis**, theo user và theo IP, khai báo trong `application.yaml`. Vượt thì `429` kèm `Retry-After`.
   Request bị một luật chặn không trừ vào luật khác.
5. **Redis lỗi thì cho qua.** Rate limit để giảm tải; giới hạn vé mỗi user là luật bán hàng và không nằm ở đây. Sau một lỗi, bỏ qua kiểm tra 1 giây
   để request không lần lượt chờ timeout.
6. **Muốn lấy vé thì phải xác minh email** (bổ sung 2026-12-31). Đăng ký xong nhận mã 6 số, dùng trong 15 phút, sai 5 lần thì mã chết.
   Chưa xác minh vẫn đăng nhập và xem được, nhưng giữ vé, vào hàng, đăng ký bốc thăm, mua vé bán lại và nhận vé tặng trả `403 email-not-verified`. Trạng thái
   nằm trong JWT nên không phải hỏi DB; xác minh xong thì nhận token mới. Tài khoản có từ trước được coi là đã xác minh. Chế độ dev không bắt.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Session ở Redis | Thu hồi được ngay, nhưng thêm một lượt Redis cho mọi request |
| Đếm trong bộ nhớ từng instance | Giới hạn thật nhân với số instance |
| CAPTCHA, proof-of-work | Cần dịch vụ ngoài hoặc UI; để sau |

## Hệ quả

- **Chạy thật phải đặt** `TRUST_USER_HEADER=false`, `JWT_SECRET`, `QUEUE_PASS_SECRET`, và cặp khoá ký vé (ADR-0018). Giá trị mặc định nằm trong repo, chỉ dùng cho dev.
- Không thu hồi được token trước hạn. Chưa có đổi mật khẩu, xác minh SĐT, khoá tài khoản.
- Đăng ký bằng email của người khác không giữ được email đó: mã hết hạn mà chưa xác minh thì chủ thật đăng ký lại được.
- Chưa có API cấp quyền `ADMIN` và `GATE` (máy quét vé), phải sửa trong DB.
- Giới hạn IP dùng địa chỉ kết nối. Sau reverse proxy phải cấu hình `server.forward-headers-strategy`. Bot dùng nhiều IP và nhiều tài khoản vẫn lọt.
- Load test tắt rate limit vì k6 gửi mọi request từ một IP (`compose.yaml`).

## Kiểm chứng

- `IdentityTests`: token giả, `alg=none`, tự khai `X-User-Id`, API admin, mã xác minh (đoán mò, hết hạn, chiếm email của người khác).
- `RateLimitTests`: giới hạn đúng khi gửi song song, tách theo user, Redis bị treo thì vẫn bán được. Chi phí trên đường giữ vé v3: chưa phân biệt
  được với nhiễu ([báo cáo, mục 4](../benchmarks/2026-12-22-p4-waiting-room.md)).
