# ADR-0014: Phòng chờ ảo

- Trạng thái: Accepted — 2026-12-22. Theo [ADR-0002](0002-redis-and-kafka.md) (hàng đợi là sorted set ở Redis) và cách của Queue-it
  (HANDOFF §3).

## Bối cảnh

Lúc mở bán, số người tới nhiều hơn hẳn số người hệ thống phục vụ kịp. Phòng chờ giữ họ ở ngoài, cho vào theo tốc độ đã định và cho biết còn bao lâu.

## Quyết định

1. **Bật theo từng suất diễn** (bảng `waiting_room`): giờ mở, số người vào mỗi giây, số người ở trong cùng lúc, hạn của pass.
2. **Vào trước giờ mở thì xếp ngẫu nhiên, vào sau thì ai tới trước đứng trước.** Vào sớm không có lợi, nên không cần tải lại trang liên tục trước giờ mở.
3. **Số thứ tự không đổi.** Số của một người = số người đã cho vào + vị trí trong hàng. Sau giờ mở không ai chen lên trước được. Client nhận số
   một lần, rồi hỏi `/queue/progress`: một con số giống nhau với mọi người, app trả từ bộ nhớ và CDN cache được. Tới lượt mới hỏi trạng thái riêng.
4. **Cho vào bằng token bucket nằm trong Redis**, tính theo đồng hồ của Redis. Mỗi instance đều chạy job này mà tổng tốc độ không đổi.
5. **Pass là chuỗi có chữ ký HMAC** gồm suất diễn, user và hạn. Kiểm tra không cần Redis: request không có pass bị chặn rất rẻ, và Redis chết thì
   người đã vào vẫn mua được.
6. **Phòng chờ là interceptor đứng trước `inventory`.** Không module nào phụ thuộc vào nó, nên P5 tách ra được.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Mỗi người giữ một kết nối SSE để nhận vị trí | 500.000 kết nối chỉ để gửi cùng một con số |
| Mỗi người hỏi vị trí riêng (`ZRANK`) | Đúng nhưng mỗi lượt hỏi tốn Redis; con số công khai thì không |
| Kafka làm hàng đợi | Không tra được vị trí của một người |
| Trả chỗ ngay khi mua xong | Pass không thu hồi được nên người đó vẫn mua tiếp được trong khi chỗ đã cho người khác |

## Hệ quả

- **Người đã bỏ đi vẫn được gọi tới lượt** và chiếm một chỗ tới khi pass hết hạn. Đặt `max_active` cần tính phần này.
- Chỉ chặn việc giữ vé. Xem sơ đồ ghế, checkout và trả tiền không cần pass.
- Pass hết hạn thì gửi lại request giữ vé cũ (cùng Idempotency-Key) cũng bị `403`.
- Redis mất dữ liệu thì mất hàng đợi, mọi người phải xếp lại. Bật/tắt phòng chờ có hiệu lực ở instance khác sau tối đa 2 giây.
- Phòng chờ không kiểm tra quyền mua: ở đợt presale, người không có mã vẫn xếp hàng được rồi mới bị từ chối.

## Kiểm chứng

- `WaitingRoomTests`: xáo trộn trước giờ mở, FIFO sau đó, số thứ tự không đổi, 8 luồng cùng cho vào mà không vượt tốc độ và sức chứa, pass giả/của
  người khác/hết hạn.
- Đo: [báo cáo phòng chờ](../benchmarks/2026-12-22-p4-waiting-room.md).
