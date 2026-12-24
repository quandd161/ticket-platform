# ADR-0025: Đối chiếu với sao kê của cổng thanh toán

- Trạng thái: Accepted — 2026-12-24
- Liên quan: [ADR-0011](0011-payment-webhook-and-reconciliation.md), [ADR-0022](0022-resale.md), [ADR-0024](0024-multi-region.md)
- Dữ liệu: [đối chiếu sao kê](../benchmarks/2026-12-24-gateway-statement.md)

## Bối cảnh

Đối soát ở ADR-0011 hỏi cổng về từng giao dịch **ta còn nhớ và chưa có kết quả**. Nó không thể thấy khoản tiền mà ta đã quên. Benchmark nhiều vùng cho thấy chuyện đó có thật: sau khi
chuyển vùng kiểu không chờ, 119 khách đã trả tiền mà vùng mới không có đơn của họ, trong khi mọi invariant trong database vẫn "đúng".

Muốn thấy thì phải bắt đầu từ phía cổng: cổng liệt kê mọi khoản đã thu, đã hoàn, đã chuyển đi, rồi ta tìm từng khoản trong sổ của mình.

## Quyết định

### Tìm

1. **So cả hai chiều.** Có ở cổng mà ta không có (hoặc khác), và ta có mà cổng không liệt kê. Tiền trả người bán lại (ADR-0022) cũng so như vậy, qua interface `PayoutLedger`.
2. **Hai bước: so cả bảng để ra nghi vấn, rồi hỏi lại từng nghi vấn.** Sao kê được đọc trước sổ của ta một lúc, nên trong lúc đang bán luôn có khoản chưa khớp mà không có lỗi gì.
3. **Hỏi lại thì đọc sổ, hỏi cổng, rồi đọc lại sổ.** Sổ không đổi trong khoảng đó thì hai câu trả lời là của cùng một thời điểm; đổi thì xem lại từ đầu.
4. **Thiếu một trang sao kê thì bỏ cả lần chạy**, không kết luận gì. Kết luận từ bản thiếu là báo lệch hàng loạt.
5. Job chạy mỗi giờ, nhìn lại 24 giờ; người trực chạy tay được với khoảng tối đa 31 ngày. Mỗi lúc chỉ một lần chạy trong cả hệ thống.

### Xử lý

| Thấy gì | `kind` | Làm gì |
|---|---|---|
| Cổng đã thu, đơn của ta vẫn chờ hoặc đã ghi hỏng | (không báo) | **Tự ghi nhận**, qua đúng đường của webhook đến muộn |
| Cổng đã thu, ta không biết khoản này | `UNKNOWN` | Báo. Người trực duyệt thì hoàn |
| Ta ghi đã hoàn, hoặc chờ hoàn hơn một giờ, mà cổng vẫn giữ | `REFUND_NOT_DONE` | Báo. Người trực duyệt thì hoàn |
| Ta ghi đã thu, cổng nói không | `MISSING_AT_GATEWAY` | Chỉ báo |
| Sai số tiền | `AMOUNT_MISMATCH` | Chỉ báo |
| Cổng đã hoàn mà khách vẫn giữ vé | `REFUNDED_BUT_KEPT` | Chỉ báo |
| Đã chuyển cho người bán khoản đang treo | `SENT_BUT_WITHHELD` | Chỉ báo |

6. **Không tự hoàn tiền.** Hàng nghìn khoản "không ai biết" thường có nghĩa là *ta* đang nhìn nhầm chỗ, như khôi phục nhầm bản sao lưu, chứ không phải cổng thu nhầm. Hoàn rồi thì không lấy lại
   được. Người trực xem danh sách rồi duyệt, mỗi lần tối đa 500 khoản; hệ thống ghi lại ai duyệt.
7. **Trước khi hoàn thì xem lại lần nữa**, và chờ vùng kia xác nhận (`Standby.awaitCopied()`, ADR-0024). Vùng chủ cũ đang bị cô lập không biết các đơn mới ở vùng kia, nên khoản nào của họ
   nó cũng thấy "không ai biết".
8. **Mỗi cụm chỉ xét khoản mang số cụm của mình.** Các cụm chung một tài khoản ở cổng, nên sao kê có cả khoản của cụm khác; chúng chỉ được đếm vào `other_cells`.

Khoản lệch nằm ở bảng `payment_issue`, đóng lại khi đã hoàn hoặc khi lần chạy sau thấy đã khớp. Có metric `ticketing.payment.issues{kind}` để đặt cảnh báo.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Hỏi cổng về mọi payment trong 24 giờ | Vẫn chỉ hỏi được khoản ta còn nhớ, và mỗi khoản một lời gọi |
| Tự hoàn mọi khoản không ai biết | Nhìn nhầm database là hoàn tiền của cả đợt bán |
| So trong bộ nhớ của app | Phải giữ cả hai bên trong heap, lớn dần theo số giao dịch (ước cỡ vài trăm MB với một triệu khoản). Bảng tạm trong Postgres thì join một lần là xong |
| Tính tổng tiền mỗi ngày rồi so tổng | Rẻ, nhưng chỉ biết là lệch, không biết của ai. Hai khoản lệch ngược nhau thì tổng vẫn đúng |
| Dựng lại đơn từ sao kê | Sao kê không có khách nào, ghế nào. Vé đó có thể đã bán cho người khác ở vùng mới |

## Hệ quả

- **Khách được hoàn không nhận được thư báo.** Ta không biết họ là ai: sao kê chỉ có mã giao dịch và số tiền. Họ thấy tiền về, hoặc hỏi tổng đài và người trực tra theo mã.
- Sao kê lọc theo giờ **tạo** giao dịch. Khoản cũ hơn 24 giờ mà mới đổi (hoàn muộn chẳng hạn) thì job không thấy; phải chạy tay với khoảng dài hơn. Khoản đang báo lệch thì lần nào cũng
  được hỏi lại, dù cũ tới đâu.
- Khoản tạo trước khi chia cụm không mang số cụm, nên bị bỏ qua khi chạy nhiều vùng.
- Mất đơn vẫn là mất đơn: đối chiếu trả lại tiền chứ không trả lại vé. Cách chờ ở ADR-0024 vẫn là lớp chặn chính.
- Chạy tay là một request HTTP chờ tới khi xong. Khoảng dài với nhiều triệu giao dịch có thể vượt giới hạn chờ của proxy; lần chạy vẫn tiếp tục, xem kết quả ở `GET /api/admin/statement-checks`.

## Kiểm chứng

- `VerdictTests`: từng cặp trạng thái hai bên. `StatementCheckTests`: mọi loại lệch, thanh toán và hoàn tiền xảy ra đúng lúc đang đối chiếu, cổng lỗi giữa chừng.
- `RegionFlowTests`: hai cụm chung tài khoản, và vùng bị cô lập không hoàn được tiền.
- `scripts/bench-regions.sh PART=outage`: phá vùng thật, đối chiếu, hoàn, rồi đếm lại khách mất trắng. `scripts/bench-statement.sh`: chi phí tới 1 triệu giao dịch.
