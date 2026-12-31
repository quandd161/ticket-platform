# ADR-0011: Thanh toán — webhook, đối soát và hoàn tiền

- Trạng thái: Accepted — 2026-12-22. Cài đặt phần `payment` của P1, trên [ADR-0010](0010-order-state-machine.md).
- Dữ liệu: [bão callback thanh toán](../benchmarks/2026-12-22-p1-payment-storm.md)

## Bối cảnh

Cổng thanh toán nằm ngoài hệ thống: lời gọi có thể timeout dù đã xử lý xong, webhook có thể trùng, trễ, mất hoặc bị giả mạo.
Không được thu tiền hai lần cho một đơn, giữ tiền mà không có vé, hoặc bỏ quên một khoản đã thu.

## Quyết định

```mermaid
stateDiagram-v2
    [*] --> INITIATED: ghi DB trước khi gọi cổng
    INITIATED --> SUCCEEDED: tiền về và đơn nhận
    INITIATED --> FAILED: cổng báo hỏng, hết hạn hoặc không biết giao dịch
    INITIATED --> REFUND_PENDING: tiền về nhưng đơn không nhận
    FAILED --> SUCCEEDED: tiền về muộn, đơn vẫn nhận
    FAILED --> REFUND_PENDING
    REFUND_PENDING --> REFUNDED: job gọi cổng
```

Từ P5 ([ADR-0016](0016-split-services.md)): chạy tách service thì giữa "tiền về" và hai kết cục trên có thêm `RECEIVED`, chờ inventory cho biết vé còn hay
không. Monolith cũng đi qua trạng thái này nhưng trong cùng một transaction.

1. **Ghi payment trước, gọi cổng sau, ngoài transaction.** Id của payment là mã tham chiếu gửi sang cổng, nên gọi lại sau
   timeout không tạo giao dịch thứ hai.
2. **Mỗi đơn có tối đa một giao dịch đang mở** (partial unique index). Bấm "thanh toán" nhiều lần nhận cùng một giao dịch.
3. **Webhook: khử trùng và xử lý trong cùng một transaction.** Xử lý hỏng thì dấu "đã nhận" cũng mất, nên lần gửi lại của cổng
   được xử lý. Chữ ký HMAC tính trên đúng các byte của body.
4. **Chỉ có một đường áp kết quả** (`applyResult`), dùng cho cả webhook lẫn đối soát. Nó khoá mọi payment của đơn trước.
5. **Tiền đã về mà đơn không nhận thì luôn hoàn**: đơn đã đóng, đơn đã được trả bằng giao dịch khác, hoặc sai số tiền.
   Hoàn tiền do job riêng làm và thử lại tới khi được.
6. **Đối soát chủ động hỏi cổng** về payment chưa có kết quả sau 1 phút, mỗi 30 giây. Tổng phải nhỏ hơn ân hạn 2 phút của đơn,
   nếu không webhook mất sẽ được phát hiện sau khi vé đã bị thu hồi. Cách này chỉ hỏi về khoản ta còn nhớ; khoản đã quên thì cần
   sao kê của cổng ([ADR-0025](0025-gateway-statement.md)).
7. **Giao dịch ở cổng hết hạn cùng đơn**, nên giao dịch bỏ dở tự kết thúc.
8. **Mở thanh toán là lời gọi riêng** `POST /api/orders/{id}/payments`, không gộp vào checkout như bản thiết kế đầu. Gộp thì
   `order` và `payment` phụ thuộc vòng, và trả lại sau khi thất bại vẫn cần lời gọi này.
9. **Cổng chết thì ngừng gọi** (`GatewayBreaker`, 2026-12-31): 16 trong 20 lời gọi gần nhất hỏng thì trả `503 gateway-unavailable` ngay, thay vì bắt mỗi khách chờ 3 giây.
   Cứ 5 giây cho đúng một lời gọi đi thử, được thì mở lại. Lỗi 4xx là cổng còn sống. Ngưỡng cao vì cổng chập chờn vẫn đáng gọi: mọi lời gọi đều lặp lại được.
   - **Job đối soát chờ cổng sống lại** (tối đa một chu kỳ) thay vì bỏ cả vòng: chậm thêm 30 giây là có thể vượt ân hạn ở mục 6, và vé của người đã trả tiền bị thu hồi.
   - Job hoàn tiền không chờ: nó vừa hỏi vùng kia xong (ADR-0024), chờ lâu thì câu trả lời đó đã cũ. Vòng sau làm lại.
   - Mỗi instance tự ngắt. Cảnh báo `PaymentGatewayDown` khi kéo dài một phút.

**Cổng giả lập** nằm trong app nhưng chỉ nói chuyện qua HTTP, có bảng riêng trong DB để app chết thì "ngân hàng" vẫn nhớ ai
đã trả tiền. Tắt bằng `ticketing.payment.mock-gateway-enabled=false`.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Ghi dấu khử trùng trước, xử lý sau ở transaction khác | Chết ở giữa thì webhook coi như đã xử lý, tiền bị bỏ quên |
| Hoàn tiền ngay trong webhook | Giữ lock và connection DB trong lúc chờ cổng; cổng lỗi thì hỏng cả webhook |
| Chỉ dựa vào webhook | Webhook mất thì đơn đã trả tiền sẽ hết hạn |

## Hệ quả

- Khi một giao dịch đang mở, user không huỷ được đơn, và user bỏ ngang phải chờ tới khi đơn hết hạn.
- Đối soát hỏi cổng song song tối đa `job-concurrency` lời gọi (mặc định 8, thấp hơn pool DB 20). Trên khoảng 4.000 giao dịch
  đang chờ với cổng trễ 50 ms, một vòng lại dài quá phần dư của ân hạn.
- Đơn vừa được trả xong đúng lúc user bấm "thanh toán" lần nữa vẫn có thể sinh thêm một giao dịch. Nếu user trả tiếp thì khoản
  đó được hoàn.
- Khoá webhook mặc định chỉ dành cho dev; đổi bằng biến `PAYMENT_WEBHOOK_SECRET`.
- **Đơn 0 đồng không gửi sang cổng** (2026-12-31): voucher giảm hết thì mở thanh toán là chốt đơn luôn, `redirectUrl` trống. Hoàn và đối chiếu sao kê cũng bỏ qua khoản này.
- Hoàn tiền xong thì báo cho user (ADR-0019). Chưa có giới hạn số lần thử hoàn.

## Kiểm chứng

- `PaymentFlowTests` chạy trên v2b và v3; `RedisPaymentFlowTests` thêm trường hợp tiền về trước khi hold vào Postgres.
- `scripts/bench-payment-storm.sh` (kịch bản 3 của HANDOFF §8) và `scripts/check-invariants.sql`: đơn ↔ tiền ↔ cổng.
