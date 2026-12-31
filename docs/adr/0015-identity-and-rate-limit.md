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
7. **Thu hồi token bằng số đời phiên** (bổ sung 2026-12-31). Token mang `gen`; tài khoản giữ `session_generation`. Đổi hoặc đặt lại mật khẩu, đổi quyền, khoá tài khoản và
   "đăng xuất mọi thiết bị" đều tăng số này. Mỗi app hỏi 2 giây một lần xem tài khoản nào vừa tăng, giữ trong RAM và từ chối token có `gen` cũ hơn, nên request không
   tốn thêm lượt DB nào. Bản tách và bản nhiều vùng hỏi `core` hoặc cụm kia qua API nội bộ. **Hỏi không được thì giữ danh sách cũ và cho qua**: `core` chết không được kéo theo cả việc giữ vé.
8. **Quên mật khẩu bằng mã gửi qua email**: 10 ký tự, dùng một lần trong 30 phút, mỗi phút một thư. API luôn trả `204`, không cho biết email có tài khoản hay không. Mã đến từ hộp thư nên dùng nó
   cũng là xác minh email. Mỗi lần đổi mật khẩu có thư báo cho chủ tài khoản.
9. **Cấp quyền và khoá qua API admin.** Admin đầu tiên là chủ của `ADMIN_EMAIL`, sau khi đã xác minh email đó. Không ai tự đổi quyền hay khoá mình, nên luôn còn ít nhất một admin.
   Từ ADR-0031 có thêm role `ORGANIZER`, chỉ quản lý sự kiện của ban mình. Admin phải đăng nhập hai lớp (ADR-0032).

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Session ở Redis | Thu hồi được ngay, nhưng thêm một lượt Redis cho mọi request |
| Token 5 phút kèm refresh token | Thu hồi chậm tới 5 phút, và mọi client phải biết xin token mới giữa lúc mua |
| Đếm trong bộ nhớ từng instance | Giới hạn thật nhân với số instance |
| CAPTCHA, proof-of-work | Cần dịch vụ ngoài hoặc UI; để sau |

## Hệ quả

- **Chạy thật phải đặt** `TRUST_USER_HEADER=false`, `JWT_SECRET`, `QUEUE_PASS_SECRET`, và cặp khoá ký vé (ADR-0018). Giá trị mặc định nằm trong repo, chỉ dùng cho dev.
- Token bị thu hồi vẫn dùng được tối đa khoảng 2 giây ở các instance khác, lâu hơn khi app không hỏi được danh sách.
- Đổi quyền thì người đó phải đăng nhập lại. Chưa có xác minh SĐT.
- Đăng ký bằng email của người khác không giữ được email đó: mã hết hạn mà chưa xác minh thì chủ thật đăng ký lại được.
- `ADMIN_EMAIL` còn đặt thì chủ email đó luôn thành admin lại ở lần đăng nhập sau; muốn thu quyền của họ thì bỏ biến này trước.
- Giới hạn IP dùng địa chỉ kết nối. Sau reverse proxy phải cấu hình `server.forward-headers-strategy`. Bot dùng nhiều IP và nhiều tài khoản vẫn lọt.
- Load test tắt rate limit vì k6 gửi mọi request từ một IP (`compose.yaml`).

## Kiểm chứng

- `IdentityTests`: token giả, `alg=none`, tự khai `X-User-Id`, API admin, mã xác minh (đoán mò, hết hạn, chiếm email của người khác), đổi và quên mật khẩu, cấp quyền, khoá.
- `SplitFlowTests.anEndedSessionIsRefusedByEveryService`: thu hồi ở `core`, cả `inventory` lẫn `queue` đều từ chối.
- `RateLimitTests`: giới hạn đúng khi gửi song song, tách theo user, Redis bị treo thì vẫn bán được. Chi phí trên đường giữ vé v3: chưa phân biệt
  được với nhiễu ([báo cáo, mục 4](../benchmarks/2026-12-22-p4-waiting-room.md)).
