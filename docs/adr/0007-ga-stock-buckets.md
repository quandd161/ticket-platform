# ADR-0007: Chia kho vé đứng thành bucket (v2c)

- Trạng thái: Accepted — 2026-12-22, là một bước trong lộ trình P2 (v0 → v3). ADR này chỉ chốt *cách làm* v2c,
  không chọn chiến lược mặc định.
- Dữ liệu: [benchmark P2 v2c](../benchmarks/2026-12-22-p2-v2c-buckets.md)

## Bối cảnh

Với v2b, mọi request trừ cùng một dòng `ga_inventory`, nên throughput bị chặn bởi thời gian giữ lock của dòng đó.

## Quyết định

1. Thêm chiến lược `V2C_BUCKETED`: kho mới tạo được chia vào `ga-buckets` dòng `ga_inventory_bucket`.
2. **Chọn bucket trước khi mở transaction**; câu cuối trước COMMIT vẫn chỉ là `UPDATE` một dòng.
3. Bucket vừa hết → rollback, chọn lại. Trượt lần hai, hoặc vé lẻ (tổng đủ nhưng không bucket nào đủ) → khoá mọi
   bucket theo thứ tự `bucket_no`, gom vé rồi trừ.
4. `hold_item.bucket_no` ghi lại nơi đã trừ để trả kho đúng chỗ. Không đưa ra API.
5. Không đổi mặc định và không chọn "bản thắng" từ một batch đo: số liệu phụ thuộc cấu hình (CPU Postgres) và dao động
   giữa các phiên. Lộ trình đi tiếp sang v3 như ADR-0002.

## Phương án đã cân nhắc (median req/s, kịch bản còn vé)

| Phương án | Postgres 2 CPU | Postgres 4 CPU | Ghi chú |
|---|---|---|---|
| v2b, một dòng | 1.165 | 2.558 | Đơn giản nhất |
| v2c, 4 bucket | 1.156 | 4.461 | |
| v2c, 16 bucket | 1.139 | 5.561 | |
| v2c, chọn bucket trong câu trừ kho (CTE + `SKIP LOCKED`) | — | — | Chậm hơn v2b, từng gây deadlock; đã bỏ |

## Hệ quả

- Vé còn lại = `ga_inventory.available` + tổng các bucket. Mọi chỗ đọc tồn kho phải cộng cả hai.
- Số bucket cố định lúc tạo kho. Kho tạo trước khi bật v2c vẫn chạy như v2b. Ngược lại, **không đổi từ v2c về chiến
  lược cũ khi còn kho có bucket**: chiến lược cũ chỉ nhìn dòng chính (bằng 0) nên sẽ báo hết vé.
- Mọi chỗ khoá nhiều bucket (gom vé, trả kho) phải theo thứ tự `(ga_inventory_id, bucket_no)` để tránh deadlock.
  `HoldService` vẫn chạy lại transaction nếu gặp deadlock.
- `ga-buckets` mặc định 16, chỉ có tác dụng khi bật v2c.

## Cách kiểm chứng

`BucketedGaReservationTests`, `HoldServiceConcurrencyTests`; `POSTGRES_CPUS=4 scripts/bench-ga.sh` với
`STRATEGIES="V2B_LOCK_LATE_PRECHECK V2C_BUCKETED:16"`.
