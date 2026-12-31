# ADR-0033: Ban tổ chức tự thêm người và máy quét

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0031](0031-organizer-permissions.md), [ADR-0032](0032-two-factor.md)

## Bối cảnh

Mỗi lần thêm một người soát vé, ban tổ chức phải nhờ admin tìm tài khoản và đổi quyền. Máy quét còn phiền hơn: mỗi máy cần một email thật để đăng ký và xác minh.

## Quyết định

### Người

1. **Mời bằng email, và người được mời phải tự nhận.** Nếu ban tổ chức đổi thẳng quyền của một tài khoản thì họ đăng xuất được bất kỳ người mua nào, và gán việc cho người không muốn nhận.
2. **Câu trả lời giống nhau dù email đó có tài khoản hay không**, nên không dò được ai đang dùng hệ thống. Có tài khoản thì nhận thư; chưa có thì đăng ký bằng đúng email đó sẽ thấy lời mời.
   Chỉ email đã xác minh mới thấy và nhận được.
3. **Hai việc:** cùng quản lý sự kiện (`ORGANIZER`) hoặc soát vé (`GATE`). Không ai mời được admin.
4. **Lời mời sống 7 ngày, và chết theo người mời.** Người mời bị gỡ, bị khoá hay chuyển ban thì lời mời họ gửi hết hiệu lực, để không ai cài được người của mình vào trước khi bị cho nghỉ.
   Điều kiện này xét lúc nhận lời, nên đúng với mọi cách mất quyền.
5. **Nhận lời không làm mất việc cũ:** tài khoản đang là admin, hoặc đang làm cho ban khác, thì nhận `409 already-staff`.
6. **Người quản lý nào cũng gỡ được người khác, trừ chính mình**, nên ban không tự thành rỗng. Bị gỡ thì trở lại làm người mua, vé đã mua vẫn còn.

### Máy quét

7. **Tạo thẳng, không cần email.** Hệ thống sinh tên đăng nhập và một khoá 16 ký tự, khoá chỉ hiện một lần. Máy đăng nhập bằng `POST /api/auth/login` như mọi tài khoản, nên thu hồi phiên và giới hạn
   tốc độ dùng lại được hết.
8. **Máy quét chỉ quét được vé của ban đó, và không lấy được vé nào**: tài khoản này không bao giờ có email đã xác minh. Nhặt được máy thì chỉ soát được vé.
9. **Tắt là khoá hẳn, không xoá dòng**, vì danh sách phiên bị thu hồi đọc từ chính dòng đó. Cần dùng lại thì tạo máy mới.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Ban tổ chức đổi thẳng quyền theo email | Xem mục 1; lại còn cho biết email nào có tài khoản |
| Đường dẫn mời có mã bí mật | Ai cầm đường dẫn cũng vào được. Ở đây lời mời gắn với email đã xác minh, không có gì để lộ |
| Khoá API riêng cho máy quét | Thêm một cách xác thực nữa ở mọi service. Tài khoản thường đã đủ |
| Chỉ "chủ ban" mới thêm bớt người | Phải có thêm một vai và cách chuyển nó. Các ban nhỏ, và admin xử lý được khi có tranh chấp |

## Hệ quả

- **Người quản lý sự kiện có toàn quyền với ban**: huỷ suất, gỡ người khác, mời người mới. Người xấu trong ban thì phải nhờ admin. Mọi lần thêm, gỡ đều ghi log kèm id người làm.
- Gỡ một người thì máy quét họ từng tạo vẫn chạy, vì có thể đang đứng ở cổng. Họ biết khoá của những máy đó, nên trang nhân sự nhắc xem lại danh sách.
- Token của máy quét sống 12 giờ như mọi token, nên máy phải giữ khoá để đăng nhập lại. Mất mạng thì vẫn quét offline như ADR-0018.
- Máy quét là điện thoại mở trang soát vé (ADR-0034), hoặc chương trình riêng gọi API cổng.
- Tài khoản `GATE` do admin tạo từ trước mà không gắn ban thì vẫn quét mọi sự kiện, và không hiện ở trang nhân sự của ban nào.
- Bản nhiều vùng: lời mời nằm ở cụm của ban, nên người được mời phải có tài khoản ở cùng cụm (ADR-0024).

## Kiểm chứng

- `StaffTests`: nhận, từ chối, rút lại, hết hạn, người mời bị gỡ, email chưa có tài khoản hoặc chưa xác minh, người đang có việc khác, máy quét làm được gì và bị tắt.
- `OrganizerAccessTests` tự gọi thử các API này bằng tài khoản của ban khác.
- Thử tay bằng Chrome ở chế độ thật, cả màn hình điện thoại.
