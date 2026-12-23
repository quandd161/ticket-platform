# ADR-0017: Voucher số lượng có hạn

- Trạng thái: Accepted — 2026-12-23
- Liên quan: [ADR-0006](0006-ga-lock-late-precheck.md) (khoá muộn), [ADR-0010](0010-order-state-machine.md) (đơn hàng)

## Bối cảnh

Một mã giảm giá phát rộng là kho nóng thứ hai: mọi đơn dùng mã đó cùng trừ vào một con số. Phải bảo đảm không dùng quá số lượt, mỗi người dùng một
lần, và đơn không thành thì trả lại lượt.

## Quyết định

1. **Trừ lượt lúc checkout**, trong cùng transaction tạo đơn. Khách biết ngay số tiền phải trả; đến lúc trả tiền mới báo hết mã thì quá muộn.
2. **Dùng lại cách trừ kho vé đứng** (ADR-0006): đọc trước để loại mã đã hết, rồi `UPDATE ... SET remaining = remaining - 1 WHERE remaining > 0` là câu
   cuối trước COMMIT.
3. **Mỗi người một lần** bằng partial unique index `(voucher_id, user_id) WHERE released_at IS NULL`.
4. **Đơn huỷ hoặc hết hạn thì trả lượt** trong chính transaction đóng đơn. Người đó dùng lại mã được.
5. **Kiểm tra mã trước khi gắn hold với đơn.** Mã sai hoặc đã hết thì hold vẫn còn nguyên, huỷ được như thường.
6. Thứ tự khoá: đơn → lượt dùng → voucher. Một lô đóng nhiều đơn thì khoá các voucher theo id.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Đếm ở Redis | Nhanh hơn, nhưng phải đối soát với DB như v3. Checkout đã ghi Postgres nên chưa đáng |
| Chia lượt thành nhiều bucket | Giảm tranh nhau, nhưng thêm trường hợp "còn lượt lẻ ở bucket khác" |
| Trừ lượt lúc trả tiền xong | Đơn đã báo giá mà lại phải đổi giá |

## Hệ quả

- Mọi đơn dùng chung một mã phải lần lượt đi qua một dòng. Số đo: [báo cáo P6](../benchmarks/2026-12-23-p6-after-sale.md).
- Không đặt khoá ngoại từ lượt dùng tới voucher: mỗi lần chèn sẽ khoá thêm đúng dòng đang nóng. Voucher không bao giờ bị xoá.
- Mã hợp lệ nhưng không hợp với đơn (sai suất diễn, chưa đủ giá trị tối thiểu, đã dùng) chỉ biết sau khi hold đã gắn với đơn. Khách checkout lại
  không cần mã được, nhưng không tự huỷ hold được nữa mà phải chờ hết hạn.
- Đã có đơn thì không đổi mã được: phải huỷ đơn và giữ vé lại.
- Đơn giảm còn 0 đồng vẫn đi qua cổng thanh toán. Cổng thật thường từ chối số 0, khi nối cổng thật phải xử lý riêng.

## Kiểm chứng

`VoucherFlowTests`: 40 người tranh 7 lượt, một người bấm song song nhiều đơn, trả lượt và dùng lượt cùng lúc. `/api/admin/invariants` đối chiếu số lượt với đơn.
