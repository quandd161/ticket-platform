# ADR-0003: Cách giữ ghế (seat hold)

- Trạng thái: Accepted — 2026-12-21

## Bối cảnh

Người mua chọn ghế, có ~10 phút thanh toán (Ticketmaster/BookMyShow 8–10'). Trong thời gian
đó ghế không được bán cho người khác. Hold phải: all-or-nothing khi giữ nhiều ghế, tự hết hạn,
chịu được request lặp, và không bao giờ để một ghế thuộc hai đơn.

## Quyết định

1. **Hold là thực thể riêng** (`hold`, `hold_item`) thuộc module `inventory`, tách khỏi `orders`.
   Đơn tham chiếu `hold_id UNIQUE`.
2. **Ghi trạng thái ghế bằng conditional UPDATE** (P1–P2):
   `UPDATE seat_inventory SET status='HELD', hold_id=:h WHERE performance_id=:p AND seat_id = ANY(:ids) AND status='AVAILABLE'`
   → `rowsUpdated == ids.length` thì commit, ngược lại rollback. Không `SELECT` trước.
3. **TTL 10 phút** tính bằng `now()` của DB. Đơn không kéo dài được hold.
4. **Hai cơ chế hết hạn** (HANDOFF §9): sweeper DB (`FOR UPDATE SKIP LOCKED`, mỗi 5s) là lưới
   an toàn bắt buộc; từ P2 v3 thêm Redis key TTL để availability phản ánh ngay.
5. **Chuyển trạng thái bằng CAS** trên cả `hold.status` và `seat_inventory.status`; chạy lặp an toàn.
6. **Ân hạn thanh toán**: hold có đơn đang `PAYMENT_PROCESSING` được giữ thêm tối đa 2' trước khi
   sweeper nhả, để giảm ca "tiền về sau khi ghế đã bán cho người khác".
7. **Idempotency**: `UNIQUE (user_id, idempotency_key)` trên `hold`; request lặp trả hold cũ.

## Phương án đã cân nhắc

| Phương án | Vì sao không |
|---|---|
| `SELECT ... FOR UPDATE` rồi `UPDATE` | Hai round-trip, giữ lock lâu hơn; sẽ đo như v1 trong P2 để thấy khác biệt |
| Optimistic lock (`version`) | Nhiều conflict khi tranh ghế VIP → retry storm; đo trong P2 |
| Advisory lock theo ghế | Không lưu được trạng thái, phải kèm bảng; phức tạp hơn mà không lợi |
| Chỉ Redis (SET NX PX) | Mất Redis = mất hold; để làm tầng trước DB ở P2 v3, không thay thế DB |
| Không có hold, bán thẳng khi thanh toán | Trải nghiệm tệ (trả tiền xong mới biết hết ghế), không giống hệ thống thật |

## Hệ quả

- Sweeper phải chạy đủ nhanh: kiểm tra metric "hold ACTIVE quá hạn" (`hold_overdue_count`).
- Ghế VIP hot: mọi request tranh nhau cùng vài dòng → đây là kịch bản 2 (10.000 user / 200 ghế)
  dùng để so các chiến lược.

## Kiểm chứng

`scripts/check-invariants.sql` + k6 kịch bản tranh ghế; không có ghế nào `SOLD` mà thuộc >1 đơn PAID.
