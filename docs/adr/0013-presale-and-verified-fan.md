# ADR-0013: Presale và Verified Fan

- Trạng thái: Accepted — 2026-12-22. Phần đầu của P4, mở rộng [ADR-0009](0009-sale-phase-and-user-quota.md).

## Bối cảnh

Hai đợt bán không mở cho mọi người: presale (ai có mã fan club) và Verified Fan (đăng ký trước, bốc thăm). Quyền mua phải kiểm tra ở
mỗi lần giữ vé, và kết quả bốc thăm phải chứng minh được là không bị sửa.

## Quyết định

1. **Một bảng quyền mua cho cả hai** (`sale_phase_access`). Nhập đúng mã hoặc trúng thăm thì có một dòng. Đường giữ vé chỉ hỏi "user này
   có quyền không", không cần biết vì sao. Quyền không bị thu lại nên app nhớ được các quyền đã thấy.
2. **Mỗi thời điểm một suất chỉ có một đợt đang mở, bất kể loại nào.** Nhờ vậy "đợt nào, giới hạn nào" luôn có một đáp án.
3. **Mã presale nhập một lần**, không gửi kèm từng request giữ vé. Mã lưu dạng SHA-256: hash chậm (bcrypt) sẽ tốn CPU đúng lúc mở bán. Chống dò
   mã bằng rate limit ([ADR-0015](0015-identity-and-rate-limit.md)).
4. **Bốc thăm có cam kết trước.** Tạo đợt thì sinh seed ngẫu nhiên và công bố ngay `sha256(seed)`. Hết hạn đăng ký thì xếp mọi người theo
   `sha256(seed + user_id)`, lấy `winner_count` người đầu, rồi công bố seed. Ai cũng tính lại được, và seed không đổi được sau khi đã
   có người đăng ký.
5. **Đăng ký và bốc thăm khoá cùng dòng đợt bán** (`FOR KEY SHARE` và `FOR UPDATE`). Không có ai được báo đăng ký thành công mà lại nằm ngoài
   danh sách bốc.
6. **Thiết bị có hơn 3 tài khoản thì mọi tài khoản của nó bị loại.**
7. **Sửa đợt bán không được phá lời hứa của việc bốc thăm** (thêm 2026-12-31). Seed không bao giờ đổi. Bốc xong thì hạn đăng ký và số người trúng cố định, chỉ còn dời được giờ bán.
   Đã có người đăng ký thì không xoá được: xoá là mất cả danh sách lẫn seed đã cam kết. Loại đợt không đổi được, phải xoá rồi tạo lại.
8. **Đổi mã presale không thu quyền của người đã nhập mã cũ**, vì quyền không ghi là nhờ mã nào (mục 1).

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| `ORDER BY random()` | Không ai kiểm tra lại được kết quả |
| Mỗi người một mã presale riêng | Chặn được việc chia sẻ mã, nhưng phải phát mã; để dành nếu cần |
| Gửi mã trong từng request giữ vé | Kiểm tra lặp lại trên đường nóng, và mã nằm trong nhiều log hơn |

## Hệ quả

- Người vận hành biết seed trước khi bốc nên **về lý thuyết** tạo được tài khoản hợp với seed. Muốn chặn phải trộn thêm một nguồn ngẫu nhiên công
  khai có sau giờ đóng đăng ký.
- `X-Device-Id` do client tự khai. Nó chặn được kiểu tạo tài khoản hàng loạt đơn giản, không chặn được bot biết đổi id.
- Mã presale bị chia sẻ thì người ngoài fan club cũng vào được.
- Không phát hành lại suất của người trúng mà không mua; vé còn lại bán ở đợt sau.

## Kiểm chứng

`SaleAccessTests` tính lại kết quả từ seed công khai. `LotteryRaceTests` dựng lại tình huống đăng ký tới đúng lúc đang bốc.
