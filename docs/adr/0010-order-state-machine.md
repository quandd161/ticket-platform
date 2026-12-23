# ADR-0010: Đơn hàng và quan hệ đơn ↔ hold

- Trạng thái: Accepted — 2026-12-22. Từ P5 có thêm trạng thái `CONFIRMING` ([ADR-0016](0016-split-services.md)). Cài đặt phần `order` của P1 theo [data model §5](../design/01-data-model.md) và
  [ADR-0003](0003-seat-hold-strategy.md).

## Bối cảnh

Một đơn và hold của nó có vòng đời riêng, nằm ở hai module, và ở v3 còn nằm ở hai kho dữ liệu. Nhiều bên cùng muốn kết thúc
chúng: user huỷ, tiền về, sweeper hết hạn. Phải tránh hai lỗi: đã trả tiền mà vé bị bán cho người khác, và vé kẹt mãi trong
một đơn chết.

## Quyết định

```mermaid
stateDiagram-v2
    [*] --> RESERVED: checkout
    RESERVED --> PAYMENT_PROCESSING: bắt đầu trả tiền
    PAYMENT_PROCESSING --> PAID: tiền về, hold → CONVERTED
    PAYMENT_PROCESSING --> PAYMENT_FAILED
    PAYMENT_FAILED --> PAYMENT_PROCESSING: thử lại
    PAYMENT_FAILED --> PAID: thông báo đến sai thứ tự
    RESERVED --> CANCELLED: user huỷ
    PAYMENT_FAILED --> CANCELLED: user huỷ
    RESERVED --> EXPIRED
    PAYMENT_FAILED --> EXPIRED
    PAYMENT_PROCESSING --> EXPIRED: hết ân hạn
```

1. **Hold quyết định vé thuộc về ai.** Đơn chỉ thành `PAID` nếu chuyển được hold `ACTIVE → CONVERTED`. Không được thì đơn
   thành `EXPIRED` và `payment` nhận `TOO_LATE` để hoàn tiền. Chưa thử giữ lại vé cho người trả tiền muộn.
2. **Một hold có tối đa một đơn.** Checkout ghi id đơn lên hold (`hold.order_id`, ở v3 là field trong Redis). Checkout lại
   luôn trả về đơn cũ, kể cả với Idempotency-Key khác.
3. **Hold đã checkout không huỷ thẳng được** (`409 hold-in-checkout`), phải huỷ đơn. Điều kiện nằm trong cùng câu CAS với
   việc huỷ, nên không đua với checkout.
4. **Không huỷ đơn khi đang trả tiền** (`409 payment-in-progress`), vì tiền có thể đang về.
5. **Ân hạn 2 phút** cho đơn `PAYMENT_PROCESSING`. `inventory` khai báo interface `HoldExpiryGuard`, `order` cài đặt nó, nên
   `inventory` không phụ thuộc ngược vào `order`. Hạn hiển thị cho user không đổi.
6. **Huỷ đơn: đổi trạng thái đơn trước, trả vé sau.** Chết ở giữa thì vé về kho muộn (khi hold hết hạn) chứ không có đơn
   sống mà mất vé.
7. **v3: chỉ nhận tiền khi hold đã nằm trong Postgres.** Trước đó `LedgerWriter` vẫn có thể từ chối hold. Chưa ghi xong thì
   trả `503 hold-not-settled` để bên gọi thử lại. Nhờ vậy điểm yếu "201 rồi mới bị từ chối" của ADR-0008 không lan sang đơn
   đã trả tiền.
8. **v3: sweeper hoàn tất đơn dở.** Redis đã `CONVERTED` nhưng transaction ghi `PAID` hỏng thì đơn được chuyển sang `PAID`
   thay vì `EXPIRED`.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Bán vé (`CONVERTED`) ngay lúc checkout | Đơn bỏ dở phải "mua lại" vé vào kho; mất hạn tự động của hold |
| Gia hạn `hold.expires_at` khi bắt đầu trả tiền | Ở v3 phải đồng bộ hạn mới qua Redis, event và DB |
| `inventory` gọi thẳng `order` để hỏi trạng thái | Hai module phụ thuộc vòng, `ModularityTests` chặn |

## Hệ quả

- `payment` (tiếp theo) phải thử lại khi gặp `503`, và hoàn tiền khi gặp `TOO_LATE`.
- Đơn hết hạn và hold hết hạn do hai sweeper khác nhau xử lý, nên có thể lệch nhau vài giây.
- v3: nếu checkout hỏng sau khi đánh dấu Redis mà chưa ghi đơn, hold không huỷ được cho tới khi checkout lại hoặc hết hạn.
- v3: nếu Redis mất dữ liệu sau checkout, dấu `order_id` cũng mất và user huỷ thẳng được hold. Đơn khi đó nhận `TOO_LATE`.
- Sửa kèm một lỗi có từ ADR-0008: sweeper v3 coi mọi hold đã kết thúc ở Redis là hết hạn. Nếu giữ nguyên, vé đã bán sẽ quay
  lại kho khi DB trễ hơn 1 phút.

## Kiểm chứng

- `OrderFlowTests` chạy trên cả v2b và v3: checkout song song với huỷ, tiền về đúng lúc hết hạn, ân hạn, đơn dở dang.
- `RedisOrderFlowTests` thêm tình huống Postgres chậm hơn Redis.
- Invariant mới `orderMismatches`: hold `CONVERTED` khi và chỉ khi có đơn đã trả tiền.
- Chưa đo hiệu năng checkout; luồng giữ vé (đường nóng) không thêm câu lệnh nào.
