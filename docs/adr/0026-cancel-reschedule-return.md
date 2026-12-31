# ADR-0026: Huỷ, dời suất diễn và trả vé

- Trạng thái: Accepted — 2026-12-24
- Liên quan: [ADR-0009](0009-sale-phase-and-user-quota.md), [ADR-0011](0011-payment-webhook-and-reconciliation.md), [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0022](0022-resale.md),
  [ADR-0025](0025-gateway-statement.md)
- Dữ liệu: [huỷ suất diễn và trả vé](../benchmarks/2026-12-24-cancel-and-returns.md)

## Bối cảnh

Trước đây tiền chỉ quay về khách khi đơn *không được nhận*. Đơn đã phát vé thì không có đường lui: suất diễn bị huỷ là phải sửa tay hàng chục nghìn đơn, trong lúc vé vẫn đang bán, đang đổi chủ
ở chợ bán lại, và có người đang ở trang thanh toán.

Hai điều phải đúng dù app chết lúc nào: **suất diễn đã huỷ thì ta không giữ đồng nào của ai**, và **không khoản nào được hoàn hai lần**.

## Quyết định

### Huỷ

1. **Quyết định là một transaction nhỏ, không phụ thuộc số vé đã bán.** Nó đánh dấu suất diễn `CANCELLED`, đóng mọi đợt bán (`sale_closed`) và ghi một dòng `performance_change`. Từ đó checkout và mở
   thanh toán bị từ chối. Instance khác nhớ đợt bán trong bộ nhớ 5 giây, nên còn có thể giữ được vé trong chừng đó; những hold ấy không checkout được.
2. **Phần theo từng đơn do job làm, và không có danh sách việc.** Đơn nào còn sống là việc chưa làm. App chết thì lần sau quét lại, đơn đã hoàn tự ra khỏi tập cần làm.
3. **Mỗi lô 500 đơn là một transaction**: ghi lệnh hoàn, đơn `REFUNDED`, vé `VOID`, trả lượt voucher, thư báo. Lô hỏng thì làm lại từng đơn, để một đơn hỏng không giữ tiền của 499 người kia.
4. **Tiền về muộn vẫn được nhận rồi hoàn.** Người đang ở trang thanh toán lúc huỷ vẫn trả được tiền. Đơn đi hết đường `PAID` như thường rồi bị job hoàn, nên không có nhánh xử lý riêng cho cuộc đua này.
5. **Chỉ coi là xong khi đã hết việc và đã qua `settle-after` (2 phút).** Request đọc trạng thái cũ ngay trước lúc huỷ có thể commit muộn; 2 phút dài hơn transaction dài nhất (30 giây) cộng cache 5 giây.
6. **Hoàn toàn bộ, kể cả phí trả vé đã thu trước đó.** Vé đã soát cũng được hoàn (huỷ giữa buổi vì mưa bão), nhưng giữ trạng thái `CHECKED_IN` để còn biết ai đã vào.
7. **Vé không quay lại kho.** Không ai bán suất diễn này nữa; đơn `REFUNDED` ứng với hold `CONVERTED`.
8. **Huỷ được tới 12 giờ sau giờ diễn**, và app không khởi động nếu mức này không nhỏ hơn hạn trả tiền người bán lại (24 giờ). Tiền đã chuyển cho người bán thì không đòi lại được.

Chợ bán lại: người mua lại nhận đúng số tiền họ trả, khoản trả người bán bị huỷ, và người bán nhận lại tiền vé gốc. Mỗi người trong chuỗi về đúng số tiền ban đầu.

### Dời

9. Chỉ dời được khi chưa diễn, và giờ mới cách lúc báo ít nhất 24 giờ. Vé và mã QR giữ nguyên.
10. **Dời là tự mở cửa sổ trả vé, không mất phí**: 14 ngày, hoặc tới 2 giờ trước giờ diễn mới nếu sớm hơn. Cửa sổ cũ (nếu có) bị ghi đè.
11. Hạn của tin bán lại và của khoản trả người bán dời theo. Trước khi chuyển tiền, job hỏi lại giờ diễn, nên không trả nhầm dù chạy trước khi hạn được dời.
12. Dời lần nữa trước khi thư đi thì chỉ giờ cuối cùng được báo. Dời lại đúng lúc job đang xếp thư thì vài người nhận cả hai, thư đúng đến sau.

### Trả vé

13. Chỉ trong cửa sổ do ban tổ chức mở (`refund-window`, phí 0–100%), hoặc do dời mà có. Ai đang giữ vé thì người đó trả.
14. **Mã lệnh hoàn chính là id vé.** Mỗi vé vì thế có tối đa một lệnh hoàn, do khoá chính bảo đảm chứ không do code.
15. **Người mua lại được hoàn giá họ trả**, trên khoản tiền của đơn mua lại. Người bán trước đó vẫn được trả tiền như thường.
16. **Vé chết và tiền ở một transaction, vé về kho ở transaction ngay sau.** Dòng kho là dòng nóng, nên chỉ bị khoá trong một câu cuối (ADR-0006). Đứt ở giữa thì job làm nốt sau 10 giây.
17. **Kho nhận mỗi vé một lần** nhờ bảng `returned_ticket`; v3 chặn thêm ở Redis. Lệnh không khớp sổ thì ghi log rồi bỏ qua, không ném lỗi: khi tách service, một lệnh ném lỗi mãi sẽ chặn mọi lệnh
    bán vé nằm sau nó.
18. Vé về kho thì hạn mức của **người mua lần đầu** được trả lại, vì họ là người đã dùng nó.

### Hoàn từng phần

19. Khoá dòng `payment` trước, dòng `refund` sau, kể cả job ghi nhận lệnh đã gửi xong (`RefundLockTests`). Bảng `refund` ghi từng lệnh; `payment` giữ hai tổng: phải hoàn và đã hoàn. Ràng buộc `refunded ≤ refund_requested ≤ amount` nằm trong database. Khoản hoàn một phần vẫn là `SUCCEEDED`.
20. Tiền đi sau, do job gửi, chờ vùng kia xác nhận trước (ADR-0024). Cổng khử trùng theo mã lệnh. Đường cũ cho tiền không được nhận (`REFUND_PENDING`) giữ nguyên.
21. Đối chiếu sao kê so **số tiền** đã hoàn: cổng hoàn ít hơn ta ghi, hoặc lệnh kẹt quá một giờ, là `REFUND_NOT_DONE`. Người trực duyệt thì gửi lại đúng các lệnh đã ghi, không tạo lệnh mới.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Hoàn hết trong một transaction khi bấm huỷ | Khoá mọi đơn của suất diễn trong nhiều giây tới nhiều phút, và hỏng một đơn là hỏng tất cả |
| Tạo sẵn danh sách việc khi huỷ | Đơn trả tiền sau lúc huỷ không nằm trong danh sách. Vẫn phải quét lại, mà có thêm một chỗ để lệch |
| Từ chối tiền về sau khi huỷ | Thêm một nhánh ở webhook, và vẫn đua: trạng thái có thể đổi ngay sau khi kiểm tra. Đường "nhận rồi hoàn" đúng với mọi thứ tự |
| Index `orders(performance_id)` | Mỗi đơn mới phải trả thêm một lần ghi index, chỉ để phục vụ việc hiếm khi xảy ra. Job quét cả bảng (đo ở benchmark) |
| Trả vé thì hoàn tiền ngay trong request | Cổng chậm hoặc lỗi thì request treo, và phải giữ transaction trong lúc gọi mạng |
| Vé về kho cùng transaction với tiền | Khoá dòng kho lâu hơn; khi tách service thì hai việc nằm ở hai database |

## Hệ quả

- `orders.refunded_amount` chỉ gồm tiền **các vé đã trả lại**. Doanh thu là `total_amount - refunded_amount`, tính cả ở dashboard.
- Job quét cả bảng `orders` mỗi vòng (0,2–0,3 giây với 700.000 đơn), nên bảng càng lớn càng tốn. Hết việc mà chưa xong thì 15 giây mới xem lại một lần.
- Huỷ thì đóng luôn phòng chờ. `queue` không trả lời thì việc huỷ chưa được coi là xong, nhưng tiền vẫn hoàn như thường.
- Còn hở: dời giờ diễn không dời các đợt bán; ban tổ chức có thể đóng sớm hoặc đặt phí cho cửa sổ trả vé mà việc dời đã mở, hệ thống không chặn;
  vé trả lại làm tốc độ bán đo được thấp đi, nên giá động có thể hạ giá; không trả lại hạn mức mua lại; thư báo hoàn tiền xếp sau thư báo vé và có thể đến chậm hơn tiền.

## Kiểm chứng

- `ShowChangeFlowTests` chạy với v2b, v2c và v3: mỗi khách ở một bước khác nhau lúc huỷ, huỷ trong lúc nhiều người trả tiền, trả vé trong lúc huỷ, bấm hai lần. `PostgresShowChangeTests`: chuỗi bán lại, đơn
  hỏng, đứt giữa hai transaction, cổng lỗi. `SplitFlowTests`: inventory chết lúc vé được trả.
- Invariant `changeMismatches`: lệnh hoàn ↔ tổng trên payment, vé trả ↔ đơn ↔ kho, và suất diễn đã huỷ xong thì không còn đơn, vé, tin đăng hay đồng nào.
- `scripts/bench-cancel.sh`: 50.000 đơn trong lúc suất diễn khác đang bán, giết app hai lần giữa lúc hoàn, 10.000 người trả vé cùng lúc.
