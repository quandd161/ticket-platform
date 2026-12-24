# ADR-0022: Bán lại vé

- Trạng thái: Accepted — 2026-12-23
- Liên quan: [ADR-0011](0011-payment-webhook-and-reconciliation.md), [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0019](0019-notifications.md)
- Dữ liệu: [chợ bán lại](../benchmarks/2026-12-23-resale.md)

## Bối cảnh

Người đã mua không đi được muốn bán vé, người hụt vé muốn mua. Có ba điều phải đúng: một vé chỉ có một chủ tại mỗi thời điểm, chợ không thành chỗ kiếm lời
của phe vé, và người bán không vừa lấy tiền vừa vào cửa bằng mã QR cũ, kể cả khi máy quét ở cổng đang mất mạng (ADR-0018).

## Quyết định

```mermaid
stateDiagram-v2
    direction LR
    state "Tin đăng" as L {
        [*] --> ACTIVE
        ACTIVE --> RESERVED: có người giữ
        RESERVED --> ACTIVE: huỷ hoặc hết hạn
        RESERVED --> SOLD: tiền về, vé đổi chủ
        ACTIVE --> CANCELLED: rút tin, hoặc vé đã chết
        RESERVED --> CANCELLED: tiền về nhưng vé đã chết
    }
    state "Đơn mua lại" as O {
        [*] --> RESERVED_
        RESERVED_ --> PAYING: mở giao dịch
        PAYING --> RESERVED_: trả hỏng
        PAYING --> PAID
        RESERVED_ --> EXPIRED
        PAYING --> EXPIRED: quá ân hạn
        RESERVED_ --> CANCELLED_
        PAYING --> CANCELLED_: vé đã chết, hoàn tiền
    }
```

### Đổi chủ

1. **Vé cũ chết, vé mới ra đời với mã mới.** Không sửa tên trên vé cũ, vì người bán đang giữ mã đó trong máy. Vé cũ thành `REISSUED`, vé mới có cột
   `replaces UNIQUE`: DB không cho một vé đổi chủ hai lần.
2. **Mọi thứ đổi trong một transaction, và chỉ khi tiền về**: vé cũ, vé mới, tin đăng, đơn, khoản phải trả người bán, thư cho hai bên. Trước lúc đó vé vẫn
   của người bán và họ vẫn vào cửa được.
3. **Cổng và người mua tranh nhau trên một dòng vé.** Người bán quét mã trước thì người mua được hoàn tiền; tiền về trước thì mã cũ bị từ chối.
4. **Chợ đóng 2 giờ trước giờ diễn.** Tiền về muộn quá ân hạn thì hoàn chứ không đổi chủ, dù job dọn đơn có đang chết. Vậy nên máy quét tải bundle
   sau giờ đóng chợ hơn 2 phút là biết mọi mã đã chết, và mất mạng sau đó cũng không sao.

### Chống phe vé

5. **Giá không vượt số tiền thật đã trả**: đã trừ voucher, và với vé mua lại là giá của lần mua lại. Vé qua bao nhiêu tay cũng không đắt lên.
6. **Mỗi người mua lại tối đa 4 vé mỗi suất**, tính cả vé đang giữ, bằng bộ đếm như ADR-0009. Người bán **không** được trả lại lượt mua đã dùng ở đợt bán chính,
   nếu không thì mua–bán–mua thành một vòng không giới hạn.
7. **Trả tiền người bán 24 giờ sau buổi diễn.** Lúc đó máy quét offline đã đồng bộ. Mã cũ từng được dùng để vào cửa thì khoản đó thành `WITHHELD`, chờ ban tổ
   chức xem.

### Tiền

8. **Đi chung đường với đơn thường.** `payment` làm việc với interface `PaymentTarget`; đơn mua lại là một loại đích thứ hai. Webhook trùng, đối soát, hoàn tiền
   dùng lại nguyên, không có luồng tiền thứ hai phải tự kiểm chứng.
9. **Đơn mua lại không nằm trong bảng `orders`.** Nó không có hold, không trừ kho, và không phải doanh thu bán vé của ban tổ chức.

### Tìm vé

10. **Hai cách mua**: chọn đúng một tin, hoặc nhờ server lấy vé rẻ nhất của khu giá (`FOR UPDATE SKIP LOCKED`). Cách sau để hai người tới cùng lúc nhận hai vé
    khác nhau thay vì tranh một vé.
11. **Người đang chờ vé được báo** khi có tin đăng mới, qua đúng danh sách "báo khi có vé trả lại" (ADR-0019), kể cả khi đợt bán đã hết.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Trả vé về kho rồi bán lại như vé thường | Phải đi ngược qua inventory, quota và đợt bán đã đóng; người bán không biết ai mua mất vé của mình lúc nào để nhận tiền |
| Đổi `user_id` trên vé cũ, giữ nguyên mã QR | Người bán vẫn vào được cửa |
| Vô hiệu mã cũ ngay khi đăng bán | Không ai mua thì người bán phải lấy mã mới; nhiều người đăng bán cho chắc rồi vẫn đi |
| Trả tiền người bán ngay | Không đòi lại được khi phát hiện họ vẫn vào cửa bằng mã cũ |
| Cho đặt giá tự do, thu phí cao | Đúng thứ mà giới hạn vé ở đợt bán chính đang cố chặn |

## Hệ quả

- **Trong ân hạn 2 phút sau giờ đóng chợ vẫn có vé đổi chủ.** Máy quét tải bundle trước đó thì không biết các mã này; phải nhắc trong quy trình mở cổng.
- Trần giá không chặn được tiền trao tay ngoài hệ thống, và một người dùng nhiều tài khoản. Chưa có dấu hiệu nhận biết nào cho việc này.
- Giới hạn 4 vé tính riêng với vé mua ở đợt bán chính: một người có thể có 4 + 4 vé.
- Chuyển nhượng miễn phí cho bạn bè chưa có. `TicketingApi.reissue` dùng lại được, nhưng nó mở đường vòng qua trần giá nên cần luật riêng.
- Tiền người mua đã trả nằm ở nền tảng tới sau buổi diễn. Buổi diễn bị huỷ thì người mua được hoàn và người bán nhận lại tiền vé gốc; dời giờ thì hạn trả tiền dời theo
  ([ADR-0026](0026-cancel-reschedule-return.md)).
- Dashboard không cộng tiền bán lại vào doanh thu, và mỗi chỗ chỉ đếm một vé dù đã đổi chủ.
- Vé cũ trong DB giữ nguyên đơn gốc, vé mới cũng vậy: người mua xem vé qua đơn mua lại chứ không qua `/api/orders/{id}/tickets`.

## Kiểm chứng

- `ResaleFlowTests`: 30 người tranh một tin; người bán quét mã đúng lúc người mua trả tiền; gửi trùng; tiền về muộn; cổng chuyển tiền lỗi 60%; treo tiền khi mã cũ được
  dùng. Có một test cố tình làm hỏng dữ liệu theo mười cách để chắc rằng `resaleMismatches` bắt được.
- Test bắt được một lỗi thật khi máy bận: bản gửi lại của cùng một request nhận "người khác đang mua" dù chính nó đã giữ được vé. Đọc tin đăng trước rồi mới tìm theo
  Idempotency-Key thì hết.
- `scripts/bench-resale.sh`.
