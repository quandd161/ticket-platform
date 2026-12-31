# ADR-0009: Đợt bán và giới hạn vé mỗi user

- Trạng thái: Accepted — 2026-12-22. Cài đặt phần `campaign` của P1 theo [data model §3](../design/01-data-model.md).
  Từ P5, bộ đếm `user_purchase` thuộc `inventory` ([ADR-0016](0016-split-services.md)).
  Không đổi chiến lược trừ kho mặc định.
- Dữ liệu: [chi phí của campaign trên đường giữ vé](../benchmarks/2026-12-22-p1-campaign-cost.md)

## Bối cảnh

Giới hạn vé mỗi user (invariant #2) phải được kiểm tra ngay lúc giữ vé, tức là trên đường nóng đã tối ưu ở P2. Nó không
được làm hỏng hai tính chất đang có: trừ kho là câu cuối trước COMMIT (v2b), và đường nóng không gọi Postgres (v3).

## Quyết định

1. **Không có đợt bán đang mở thì không bán** (`403 sale-not-open`), kể cả khi suất diễn chưa có đợt nào.
2. **Mỗi thời điểm có tối đa một đợt `GENERAL`**, do exclusion constraint trong DB đảm bảo. Presale và Verified Fan để P4.
3. **Danh sách đợt bán được cache 5 giây trong app.** Giờ mở/đóng so theo đồng hồ server ở từng request, nên cache không
   làm mở bán trễ. Chỉ một đợt mới tạo mới có thể bị instance khác thấy trễ tối đa 5 giây.
4. **Kiểm tra và cộng quota trong một câu** `INSERT ... ON CONFLICT DO UPDATE ... WHERE quantity + n <= limit`, trong
   transaction tạo hold.
5. **Thứ tự khoá luôn là quota → kho**, cả lúc giữ lẫn lúc trả vé (`HoldReturns`). Ngược lại thì một user vừa giữ vừa huỷ
   vé sẽ gây deadlock.
6. **v3: quota nằm trong cùng Lua script với kho** (`quota:<phase>:<user>`). `LedgerWriter` ghi `user_purchase` cùng
   transaction với hold, và từ chối hold vượt giới hạn nếu Redis mất bộ đếm.
7. **v3: key Kafka đổi từ `gaInventoryId` sang `performanceId`.** Quota trải trên nhiều khu của một suất. Nếu chia theo khu,
   event "huỷ ở khu A" có thể đến sau "giữ ở khu B", DB sẽ thấy user vượt giới hạn tạm thời và từ chối một hold hợp lệ.
8. **Sửa và xoá được một đợt cho tới 10 giây trước giờ mở** (thêm 2026-12-31). Các instance nhớ lịch bán 5 giây (mục 3), nên đổi sát hơn thì có nơi vẫn mở bán theo
   lịch cũ. Nhờ giới hạn này, đợt bị xoá chưa có hold, đơn hay bộ đếm quota nào trỏ tới. Đợt đã mở thì đứng yên; muốn dừng bán thì huỷ suất diễn (ADR-0026).
9. **Người sửa, người đặt nhắc và việc huỷ suất cùng khoá dòng đợt bán**, nên không có lời nhắc nào còn mang giờ cũ. `campaign` phát `SaleOpeningChanged` trong transaction,
   `notification` sửa lời nhắc theo ([ADR-0019](0019-notifications.md)).

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Đếm `SUM(hold_item)` của user mỗi lần giữ | Hai request song song cùng thấy số cũ rồi cùng lọt; muốn đúng vẫn cần khoá |
| Lấy quota sau khi trừ kho | Giữ lock dòng nóng lâu hơn, trái với ADR-0006 |
| v3: thiếu bộ đếm ở Redis thì đọc DB | Request đầu tiên của mọi user đều thiếu, nên cả đợt cao điểm sẽ dồn về Postgres |

## Hệ quả

- Bản tách: `core` chết ngay sau khi sửa, trước khi `inventory` đọc lại, thì `inventory` giữ lịch cũ tới khi `core` sống lại. Đây là cái giá của việc vẫn bán được khi `core` chết.
- Đổi giờ đợt bán không đổi giờ mở của phòng chờ; ban tổ chức phải tự sửa cả hai.
- Giới hạn tính theo **đợt bán**, không theo suất diễn: hai đợt `GENERAL` nối tiếp cho user hai lần hạn mức.
- Hold tạo trước ADR này có `sale_phase_id = NULL`, không chiếm quota.
- v3: thiếu bộ đếm được coi là 0. Khi Redis mất dữ liệu, hoặc khi chuyển sang v3 lúc user đang có hold từ chiến lược khác,
  một hold vượt giới hạn có thể đã nhận 201 rồi mới bị DB từ chối.
- v3: mọi event của một suất nằm trên một partition, nên ghi DB cho **một** suất không chạy song song được.
- v3: chưa có job đối soát bộ đếm quota ở Redis với `user_purchase` (`StockReconciler` chỉ đối soát kho).
- `order` (tiếp theo) khi chuyển hold sang `CONVERTED` phải giữ nguyên quota; khi hoàn vé mới trả.

## Kiểm chứng

- `SalePhaseIntegrationTests`: giờ mở bán, giới hạn, trả quota khi huỷ/hết hạn, gửi lại request cũ sau giờ đóng.
- `SalePhaseEditTests`: dời, đổi giới hạn, xoá, mở sớm; đặt nhắc hoặc sửa đúng lúc đợt đang bị dời, bị xoá hay suất đang bị huỷ.
- `QuotaConcurrencyTests`, trên v1–v2c: một user gửi song song, double-click cùng key, giữ/huỷ xen kẽ. Đã thử đảo thứ tự
  khoá ở quyết định 5: cả năm chiến lược đều deadlock.
- `RedisHoldServiceTests`: giới hạn ở Lua, chốt chặn ở DB, và mọi event của một suất nằm trên cùng partition.
- `/api/admin/invariants/{perfId}` có thêm `quotaViolations`: bộ đếm phải bằng tổng vé đang giữ và không vượt giới hạn.
