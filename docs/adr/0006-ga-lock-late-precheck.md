# ADR-0006: Khoá muộn + precheck khi trừ kho vé đứng

- Trạng thái: Accepted — 2026-12-21. Thay thế phần "mặc định" của ADR-0005 (câu conditional UPDATE giữ nguyên).
- Dữ liệu: [benchmark P2 v2b](../benchmarks/2026-12-21-p2-v2b-lock-late.md)

## Bối cảnh

Với một dòng kho nóng, throughput bị chặn bởi thời gian giữ row lock (từ lúc trừ kho tới `COMMIT`).
v2 trừ kho ở đầu transaction nên lock bao trùm cả các `INSERT hold/hold_item` phía sau.

## Quyết định

Mặc định `V2B_LOCK_LATE_PRECHECK`:

1. **Precheck ngoài transaction**: `SELECT available` không lock; không đủ → `409 sold-out` ngay, không mở transaction.
2. **Khoá muộn**: trong transaction, `INSERT hold` + `hold_item` trước, conditional `UPDATE ga_inventory` là câu cuối,
   rồi `COMMIT`. `UPDATE` trả 0 dòng → rollback cả hold.

## Phương án đã cân nhắc (median req/s; A = còn vé, B = 90% hết vé)

| Phương án | A | B | Ghi chú |
|---|---|---|---|
| v2 (trừ kho trước) | 1.114 | 4.717 | Từ chối rẻ, nhưng lock dài |
| v2b (khoá muộn, không precheck) | 1.827 | 1.693 | Request hết vé phải INSERT rồi rollback |
| **v2b + precheck** | 1.591 | **6.950** | Tốt nhất khi phần lớn request đến sau lúc hết vé, như flash sale thật |

## Hệ quả

- Thêm một `SELECT` mỗi request khi còn vé (~13% chậm hơn v2b thuần ở A, gần mức nhiễu).
- Precheck có thể đọc số cũ → có thể báo hết vé hơi sớm khi kho sát 0 hoặc vừa được trả. Chấp nhận được:
  user thử lại sẽ thấy vé, và không bao giờ oversell.
- Thứ tự câu lệnh trong `HoldService` giờ là một phần của thiết kế (cờ `lockLate()` của chiến lược). Mọi thay đổi
  luồng tạo hold phải giữ "trừ kho là câu cuối trước COMMIT", và `HoldServiceConcurrencyTests` bảo vệ điều đó.
- Trần còn lại (~1.800 hold/s/dòng) là `UPDATE` + fsync commit; vượt nữa cần bucket (v2c) hoặc Redis (v3).
