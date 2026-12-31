# ADR-0031: Mỗi ban tổ chức chỉ quản lý sự kiện của mình

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0015](0015-identity-and-rate-limit.md), [ADR-0016](0016-split-services.md), [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0020](0020-organizer-dashboard-cdc.md)

## Bối cảnh

Trước đây chỉ có `ADMIN`: ai vào được trang ban tổ chức thì sửa giá, huỷ suất diễn và xem doanh thu của **mọi** sự kiện, và cấp được quyền cho người khác. Nền tảng có nhiều đơn vị bán vé thì
không giao tài khoản như vậy cho họ được.

## Quyết định

### Ai là ai

1. **Bảng `organizer`, và role `ORGANIZER` gắn với đúng một ban.** Một ban có nhiều tài khoản; một tài khoản không thuộc hai ban. Ràng buộc nằm ở DB (`user_account_role_check`): `ORGANIZER` phải có
   ban, `USER` và `ADMIN` thì không.
2. **Sự kiện thuộc về một ban qua `event.organizer_id`.** Để trống thì chỉ admin quản lý; mọi sự kiện có từ trước đều như vậy cho tới khi admin giao. `event.organizer` vẫn là tên người mua đọc.
   Sự kiện đã giao thì tên đó luôn là tên đã đăng ký, để không ban nào bán vé dưới tên ban khác.
3. **Máy quét (`GATE`) có thể gắn với một ban**, khi đó chỉ quét được vé của ban ấy. Không gắn thì quét được mọi sự kiện như trước.

### Chặn ở đâu

4. **Mặc định là cấm.** API dưới `/api/admin/` chỉ dành cho admin, trừ khi có `@ForOrganizers`. Quên đánh dấu thì ban tổ chức nhận 403, chứ không phải thấy dữ liệu của nhau.
5. **Interceptor kiểm tra thay cho từng controller.** Đường dẫn có `eventId`, `performanceId` hoặc `priceZoneId` thì nó tìm chủ và so với người gọi. API không có id trong đường dẫn thì phải khai báo
   tham số `OrganizerScope` và tự lọc. API đánh dấu mà không có cả hai thì bị từ chối.
6. **Id của ban nằm trong JWT** (claim `org`), nên không phải đọc bảng tài khoản ở mỗi request. Đổi quyền thì mọi phiên của người đó kết thúc (ADR-0015 mục 7), token cũ hết tác dụng sau khoảng 2 giây.
7. **Chủ của sự kiện thì hỏi lại ở mỗi request**, không nhớ và không cho vào token. Admin giao hay thu lại sự kiện thì có tác dụng ngay. API quản lý ít người gọi nên một câu SQL là chấp nhận được.
8. Không phải của mình thì `403 not-your-event`, kể cả khi id không tồn tại: không cho dò xem id nào có thật.

### Ai làm được gì

| Việc | Ban tổ chức | Admin |
|---|---|---|
| Sự kiện, suất diễn, đợt bán, giá, phòng chờ, dời, huỷ, hạn trả vé | Của mình | Tất cả |
| Báo cáo cổng, bán lại, kiểm tra sổ, dashboard, thu hồi vé | Của mình | Tất cả |
| Mã giảm giá | Phải ghi rõ một suất của mình | Tất cả, kể cả mã dùng cho mọi suất |
| Địa điểm | Xem và tạo, dùng chung cho mọi ban | Như vậy |
| Người và máy quét của ban (ADR-0033) | Của mình | Tất cả |
| Tài khoản, ban tổ chức, giao sự kiện | Không | Có |
| Đối chiếu sao kê, duyệt hoàn khoản lệch, duyệt khoản trả người bán lại | Không | Có |

9. **Ban tổ chức tự huỷ được suất của mình**, dù việc đó hoàn tiền hàng loạt: chờ admin duyệt thì khách vẫn mua tiếp vé của suất đã hỏng. Tiền chỉ quay về người đã trả, không đi nơi khác.
   Ngược lại, duyệt khoản lệch là tiền của nền tảng nên để admin.

### Bản tách service

10. `queue` không có bảng sự kiện nên hỏi `core` qua `GET /internal/organizer-of/{loại}/{id}`. `core` chết thì ban tổ chức nhận 503 khi sửa phòng chờ, admin không bị ảnh hưởng.
11. `dashboard` không hỏi ai: `event.organizer_id` đi qua Debezium như các cột khác. Giao sự kiện thì ở đây có tác dụng sau khoảng nửa giây.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Tự kiểm tra ở từng service | Ba mươi mấy chỗ, quên một chỗ là lộ, và không test nào phát hiện được chỗ quên |
| Row-level security của Postgres | Chặn ở tầng thấp nhất, nhưng phải đặt biến phiên ở mỗi transaction, mà `queue` (Redis) và `dashboard` (Kafka) không đi qua Postgres |
| Danh sách sự kiện nằm trong JWT | Khỏi hỏi DB, nhưng giao thêm sự kiện là phải đăng nhập lại, và token dài theo số sự kiện |
| Bảng nhiều-nhiều người ↔ ban, mỗi người nhiều vai | Cần khi có người làm cho hai ban. Hiện chưa ai cần; đổi sau được vì chỉ `Tokens` và `AccountAdmin` biết quan hệ này |
| Thư viện phân quyền (Spring Security ACL, OPA) | Luật chỉ có một câu: "sự kiện này của ban này" |

## Hệ quả

- **Chế độ dev (`TRUST_USER_HEADER=true`) không kiểm tra quyền nào.** Muốn thử phân quyền thì phải tắt nó.
- Máy đang chạy dashboard phải `scripts/dashboard.sh down` rồi `up` để connector đọc cột mới. Chỉ `up` thì chưa đủ: Debezium gửi một dòng khi nó đổi, nên sự kiện đã giao trước đó vẫn
  không có chủ ở dashboard. Trong lúc ấy ban tổ chức không thấy suất đó; admin vẫn thấy đủ.
- Thêm API quản lý mới thì `OrganizerAccessTests` đỏ cho tới khi người viết ghi rõ nó thuộc nhóm nào.
- Ban tổ chức tự thêm người của mình từ ADR-0033. Chưa đổi tên hay xoá được ban.
- Địa điểm dùng chung nên ban này thấy địa điểm ban kia tạo. Địa điểm không sửa được sau khi tạo, nên không ai phá được của ai.
- Bản nhiều vùng: ban và tài khoản thuộc từng cụm, như tài khoản nói chung (ADR-0024). Một ban bán ở hai cụm thì cần tài khoản ở cả hai.

## Kiểm chứng

- `OrganizerAccessTests` liệt kê mọi API dưới `/api/admin/` từ chính Spring rồi so với danh sách "chỉ admin" và "tự lọc"; các API còn lại đều bị gọi thử bằng tài khoản của ban khác và phải trả 403.
- Cùng file: id viết lạ, mã giảm giá, vé và máy quét, đổi quyền, sự kiện chưa giao.
- `SplitFlowTests`: `queue` hỏi `core` thật qua HTTP. `DashboardServiceTests`: danh sách lọc theo ban.
- Thử tay với Debezium thật, giao rồi thu lại một sự kiện hai lần: ban tổ chức thấy suất diễn sau 510 và 610 ms, mất quyền xem sau 389 và 386 ms.
