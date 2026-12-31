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
7. **Quanh giờ mở, app hẹn giờ hỏi lại theo chỗ đứng trong hàng** (thêm 2026-12-28): người thứ *r* hỏi lúc *r* / `asks-per-second` giây sau giờ mở. Trước giờ mở thì hàng
   càng dài hỏi càng thưa. `asks-per-second` là sức chịu của mọi instance cộng lại; nếu tốc độ cho vào cao hơn thì dùng tốc độ cho vào, để không ai tới lượt mà chưa biết.
8. **Gateway cache `/queue/progress` 1 giây** (thêm 2026-12-28), và trả bản cũ khi service `queue` chết.
9. **`queue` chạy được nhiều instance** (thêm 2026-12-29, `QUEUE_REPLICAS`): trạng thái nằm ở Redis nên không cần instance chính. Gateway chia cho instance ít việc nhất; instance không trả lời trong 5 giây
   thì hỏi instance khác đúng một lần. Chỉ các đường của hàng đợi được gửi lại, vì gửi hai lần vẫn cho cùng kết quả. Thêm CPU cho `queue` thì mới tăng `asks-per-second`.
10. **Quá tải thì từ chối sớm** (thêm 2026-12-30): gateway giới hạn số request cùng lúc của mỗi instance `queue` (`max_conns`), phần dư nhận 503 ngay và client hẹn lại. Để request xếp hàng thì chúng quá giờ hết, và phòng chờ
    chỉ nhận được 1/10 sức của nó ([đo](../benchmarks/2026-12-30-queue-overload.md)). Giữ `max_fails=1` để né instance chết; có `max_conns` thì quá tải không còn làm nó gạch oan.
    Chỗ được chia hai: 100 cho người xin vào hàng (`POST`), 200 cho người đã ở trong hàng. Cùng với việc hạ `asks-per-second` xuống 750, số người lấy được pass ngay sau giờ mở tăng gần gấp đôi với 1 instance
    ([đo](../benchmarks/2026-12-30-queue-reserve.md)).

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
- 500.000 người thì người cuối hàng biết số thứ tự sau giờ mở tới 100 giây (5.000 lượt/giây). `pollAfterMs` trong lần hỏi cuối trước giờ mở để lộ gần đúng chỗ đứng.
- `asks-per-second` là mức nhắm tới, không phải trần: hàng còn dài ra nhanh ngay trước giờ mở thì những giây đầu đông hơn tới ~3 lần (đã đo). Đặt nó bằng khoảng 1/3 sức chịu thật.
  Lúc quá tải thì 1/3 vẫn là nhiều: `queue` 0,25 CPU dùng 750, và 500.000 người thì người cuối hàng biết số thứ tự sau ~11 phút.
- Pass hết hạn thì gửi lại request giữ vé cũ (cùng Idempotency-Key) cũng bị `403`.
- Redis mất dữ liệu thì mất hàng đợi, mọi người phải xếp lại. Bật/tắt phòng chờ có hiệu lực ở instance khác sau tối đa 2 giây.
- Huỷ suất diễn thì phòng chờ tự đóng (ADR-0026).
- Phòng chờ không kiểm tra quyền mua: ở đợt presale, người không có mã vẫn xếp hàng được rồi mới bị từ chối.

## Kiểm chứng

- `WaitingRoomTests`: xáo trộn trước giờ mở, FIFO sau đó, số thứ tự không đổi, 8 luồng cùng cho vào mà không vượt tốc độ và sức chứa, pass giả/của
  người khác/hết hạn.
- Đo: [báo cáo phòng chờ](../benchmarks/2026-12-22-p4-waiting-room.md), [500.000 người cùng hỏi](../benchmarks/2026-12-28-queue-crowd.md),
  [nhiều instance](../benchmarks/2026-12-29-queue-instances.md), [quá tải](../benchmarks/2026-12-30-queue-overload.md), [giữ chỗ lấy pass](../benchmarks/2026-12-30-queue-reserve.md).
