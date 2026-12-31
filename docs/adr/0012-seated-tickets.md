# ADR-0012: Vé có ghế: giữ ghế, chọn ghế tự động, cập nhật trực tiếp

- Trạng thái: Accepted — 2026-12-22. Cài đặt P3, theo [ADR-0003](0003-seat-hold-strategy.md) và
  [ADR-0006](0006-ga-lock-late-precheck.md).

## Bối cảnh

Vé đứng tranh nhau **một dòng đếm**. Ghế thì mỗi ghế một dòng, nên tranh chấp trải ra, nhưng có thêm ba vấn đề: một hold đụng
nhiều dòng (được hết hoặc không được gì, dễ deadlock), người mua cần thấy ghế nào còn trống, và mọi người cùng muốn những ghế
đẹp nhất.

## Quyết định

1. **Ghế luôn ghi thẳng Postgres, kể cả khi vé đứng chạy v3.** Redis ở v3 để gỡ điểm nóng một dòng; ghế không có điểm nóng đó.
   Đổi lại, `201` của ghế nghĩa là hold đã nằm trong Postgres.
2. **Thứ tự trong transaction: hold → quota → ghế.** Ghế là dòng bị tranh nên khoá sau cùng, ngay trước COMMIT. Trả ghế cũng theo
   thứ tự này. Deadlock giữa hai hold chồng ghế thì chạy lại transaction.
3. **Giữ ghế bằng conditional UPDATE** (ADR-0003), **cộng precheck không lock** như vé đứng (ADR-0006). Số ghế UPDATE được ít hơn
   số yêu cầu thì rollback và trả `409` kèm các ghế đã mất. `SELECT_FOR_UPDATE` và `SKIP_LOCKED` có trong code để đo.
4. **Precheck đọc hold cũ và trạng thái ghế trong cùng một câu.** Đọc bằng hai câu thì khi user bấm đúp, bản thứ hai thấy ghế đã
   bị giữ (bởi chính bản thứ nhất) và báo nhầm là mất ghế.
5. **v3: giới hạn mỗi user dùng chung một bộ đếm.** Vé đứng chỉ kiểm tra giới hạn ở Redis, nên hold ghế phải chiếm quota ở Redis
   trước rồi mới ghi DB, và trả lại nếu DB từ chối.
6. **Best available chọn ngẫu nhiên trong 16 nhóm ghế liền nhau tốt nhất.** Luôn trả nhóm tốt nhất thì mọi request cùng tranh
   một chỗ. Ghế bị mất giữa chừng thì chọn lại, tối đa 6 lần. Ghế tốt = hàng trên trước, trong hàng thì gần giữa trước.
7. **Tách sơ đồ tĩnh và trạng thái động.** `/seat-map` tạo và nén một lần, có `ETag`. `/availability` chỉ gồm id các ghế không còn
   trống, đọc qua ảnh chụp dùng chung cũ tối đa 1 giây.
8. **Cập nhật trực tiếp bằng SSE, server tự so ảnh chụp mỗi giây.** Mỗi suất diễn có người xem tốn vài câu đọc mỗi giây ở mỗi
   instance, bất kể bao nhiêu người xem. Người xem mạng chậm bị ngắt sau 16 thông báo tồn, trình duyệt nối lại và nhận ảnh mới.
9. **Không để ghế lẻ** (2026-12-31). Chọn ghế mà để lại đúng một ghế trống kẹp giữa thì nhận `422 orphan-seat` kèm id ghế đó; best available không đề nghị nhóm như vậy.
   Đoạn trống chỉ dài hơn số ghế cần mua đúng một ghế thì không ai tránh được, nên cho qua: luật này không bao giờ làm một đoạn ghế không bán được. Đọc từ ảnh chụp, chỉ
   đọc lại DB khi sắp từ chối, không khoá thêm dòng nào. Tắt bằng `ticketing.inventory.seats.avoid-orphans`.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Giữ ghế trong Redis ở v3 | Thêm một nguồn sự thật cho từng ghế, trong khi không có dòng nóng để gỡ |
| WebSocket | Chỉ cần một chiều; SSE là HTTP thường và trình duyệt tự nối lại |
| Phát event mỗi lần ghế đổi (LISTEN/NOTIFY, Kafka) | Trễ thấp hơn, nhưng lúc cao điểm số thông báo tăng theo số hold. Ảnh chụp gộp sẵn mọi thay đổi trong 1 giây |
| `inventory` hỏi `catalog` về vị trí ghế | Hai module phụ thuộc vòng. Vị trí không đổi nên chép sang `seat_inventory` (V7) |

## Hệ quả

- Người xem thấy ghế đổi màu trễ khoảng 1–2 giây. Trong khoảng đó họ có thể bấm vào ghế vừa mất và nhận `409`.
- Vẫn còn ghế lẻ khi hai người cùng giữ hai đầu của một đoạn trống trong cùng khoảnh khắc, hoặc khi một hold ở giữa được trả. Khoá cả hàng thì hết, nhưng mọi người mua
  trong hàng đó phải chờ nhau để cứu một ghế.
- v3: app chết giữa lúc chiếm quota ở Redis và ghi DB thì user mất một phần giới hạn cho tới hết đợt bán. Sai theo hướng an toàn
  (mua được ít hơn), chưa có job sửa.
- v3: vừa huỷ vé đứng rồi giữ ghế ngay có thể gặp `503 quota-not-settled` cho tới khi DB ghi kịp.
- `/availability` đổi định dạng từ mảng sang object. Danh sách ghế không còn trống dài theo số ghế đã bán; 50.000 ghế nên chuyển sang bitmap.
- Stream không cần đăng nhập và giới hạn 5.000 kết nối mỗi instance.

## Kiểm chứng

- `SeatHoldConcurrencyTests`: 300 user tranh 40 ghế với cả ba chiến lược, vừa giữ vừa trả, bấm đúp.
- `SeatFlowTests` chạy trên cả v2b và v3: giữ → trả tiền → ghế `SOLD`, huỷ, hết hạn, giới hạn chung với vé đứng, SSE.
- Invariant ghế: mỗi ghế `HELD` ứng với đúng một hold `ACTIVE`, mỗi ghế `SOLD` ứng với đúng một hold `CONVERTED` của cùng đơn.
- Đo: [báo cáo tranh ghế](../benchmarks/2026-12-22-p3-seats.md).
