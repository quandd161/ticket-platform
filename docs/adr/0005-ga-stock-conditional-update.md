# ADR-0005: Trừ kho vé đứng bằng conditional UPDATE (v2)

- Trạng thái: Accepted — 2026-12-21. Phần chọn mặc định được thay bởi [ADR-0006](0006-ga-lock-late-precheck.md) (khoá muộn + precheck, vẫn dùng câu UPDATE này).
- Dữ liệu: [benchmark P2 v1 vs v2](../benchmarks/2026-12-21-p2-v1-v2.md)

## Bối cảnh

Kho vé đứng (GA) là một counter `ga_inventory.available` — một dòng bị mọi request ghi. v0 (đọc rồi ghi giá trị
tuyệt đối) oversell ~4× ([benchmark v0](../benchmarks/2026-12-21-p1-v0-oversell.md)).

## Quyết định

Mặc định `V2_CONDITIONAL_UPDATE`:
`UPDATE ga_inventory SET available = available - :q WHERE id = :id AND available >= :q`, 1 dòng = thành công.
Kèm `CHECK (available >= 0)` (migration V2). Các chiến lược khác giữ sau interface `GaReservationStrategy`
để đo đối chiếu, chọn bằng `ticketing.inventory.ga-strategy`.

## Phương án đã cân nhắc

| Phương án | Kết quả đo | Lý do |
|---|---|---|
| v0 read-modify-write | oversell | Sai |
| v1 `SELECT … FOR UPDATE` | đúng; ≈ v2 khi còn vé; chậm hơn ~13% và chờ lock ~2,7× khi hết vé | Request bị từ chối vẫn phải xếp hàng chờ lock |
| Optimistic lock (`version`) + retry | chưa đo | Trên dòng nóng gần như mọi lần đều conflict → retry storm; để dành nếu cần minh hoạ |

## Hệ quả

- Trần ~1.000 hold/s trên một dòng (thời gian giữ lock tới commit). Đủ cho P1; P2 tiếp tục với
  khoá muộn (v2b), chia bucket (v2c), Redis (v3).
- Nhánh 0 dòng cần thêm một truy vấn để phân biệt "hết vé" và "id sai" — chỉ chạy ở nhánh từ chối, rẻ.
