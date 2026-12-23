# P7 — Dashboard cho ban tổ chức: CDC so với hỏi thẳng database

- Ngày đo: 2026-12-23, batch `raw/20261223-dashboard/` và `raw/20261223-dashboard-crash/` (máy: `machine.json`; Postgres 2 CPU, app 2 CPU, Connect 1 CPU, dashboard 1 CPU)
- Chạy lại: `scripts/bench-dashboard.sh` (~9 phút)
- Quyết định liên quan: [ADR-0020](../adr/0020-organizer-dashboard-cdc.md)

## Tóm tắt

- **10 người xem dashboard bằng câu SQL cộng lại từ đầu làm tốc độ bán giảm khoảng 80%** (từ 409–541 xuống 97–99 đơn/giây), và mỗi lượt xem mất hơn 7 giây.
- **Qua CDC, tốc độ bán còn 404–416 đơn/giây**, người xem chờ 9–21 ms (p50).
- Đổi lại: số liệu trễ khoảng 1,5 giây, thêm hai tiến trình dùng khoảng 1 GB RAM.
- Giết cả Debezium lẫn dashboard giữa lúc đơn đang đổi trạng thái: tổng cuối cùng khớp SQL từng đồng.

## 1. Ảnh hưởng tới việc bán

Một tour đã bán 200.000 vé. 64 người ảo giữ vé rồi checkout liên tục 15 giây; 10 người xem, mỗi người một lượt mỗi giây.

| | Đơn/giây (vòng 1 / 2 / 3) | Checkout p50 (vòng 2–3) | Người xem p50 / p99 (vòng 2–3) |
|---|---|---|---|
| Không ai xem | 228 / 541 / 409 | 39–61 ms | |
| Xem bằng SQL | 31 / 99 / 97 | 222–223 ms | 7,3–7,4 / 11,4–11,8 giây |
| Xem qua CDC | 137 / 416 / 404 | 62–63 ms | 9–21 / 20–46 ms |

- Câu SQL dùng hết phần CPU còn lại của Postgres, nên người xem và người mua cùng chậm. Trong 15 giây chỉ có 48–68 lượt xem được trả lời, thay vì 150.
- **Vòng 1 chậm ở cả ba cách**, và chờ đĩa ghi WAL lâu hơn hẳn (2–17 ms mỗi lần fsync, so với 0,6–3,3 ms). Lượt đo đó chạy ngay sau khi nạp 400.000 dòng. Đừng
  dùng số của vòng 1.
- CDC có làm chậm việc bán hay không thì chưa kết luận được: vòng 2 thấp hơn 23%, vòng 3 bằng nhau. Postgres chạm trần 2 CPU ở cả hai cách, nên việc đọc WAL cho
  Debezium chắc chắn lấy đi một phần, nhưng nhỏ hơn mức dao động giữa các vòng.

## 2. Độ trễ và chạy bù

| | Kết quả |
|---|---|
| Từ lúc commit tới lúc dashboard thấy | p50 1,4–1,5 giây, tối đa 2,0 giây; lúc đang bán cũng vậy |
| Bật lần đầu, chụp 400.000 dòng | 75–81 giây, trong đó 17–18 giây là khởi động |
| Debezium dừng 15 giây giữa lúc bán (31–38 MB WAL) | 18–21 giây thì đuổi kịp |

Phần lớn độ trễ là do Kafka Streams gom kết quả thành transaction mỗi 0,5 giây, và số liệu đi qua ba bước như vậy. Giảm chu kỳ này thì nhanh hơn nhưng nhiều
transaction hơn; trang chỉ hỏi mỗi giây nên để nguyên.

## 3. Giết giữa chừng

200 lượt thay đổi mỗi giây trong 40 giây: đơn mới, hoàn tiền, khách vào cổng. Giây thứ 8 giết Debezium, giây 12 giết dashboard, giây 16 bật lại cả hai.

Sau khi ngừng thay đổi 21,6 giây, dashboard khớp SQL ở cả bốn con số: 200.347 đơn, 192.300.022.892 ₫, 208.009 vé đã phát, 7.716 vé đã vào cổng. Trong số đơn có
7.712 đơn được hoàn tiền và đã được trừ ra.

## Lỗi tìm thấy khi làm

- **Kafka Streams dừng hẳn mà tiến trình vẫn sống.** Topic bị tạo lại thì bảng trên đĩa không còn khớp; Streams xoá bảng rồi đứng ở trạng thái `ERROR`, API trả 500
  mãi. Giờ service tự khởi động lại phần này, và trả 503 "đang nạp" trong lúc chờ.
- **Dashboard trống trơn sau khi bật lại.** Offset của connector còn sau khi xoá connector, nên Debezium tưởng đã chụp dữ liệu rồi. `scripts/dashboard.sh` xoá offset
  khi không có replication slot.
- **Kafka Connect mất 88 giây để khởi động** vì quét class của mọi plugin; đổi cách tìm plugin thì còn 12 giây.

## Giới hạn

- Câu SQL đối chứng không có cache và không có chỉ mục riêng cho nó. Cache vài giây sẽ giảm tải nhiều, nhưng mỗi lần tính lại vẫn tốn theo số vé đã bán.
- Mọi thứ chạy trên một máy, nên Connect và dashboard cũng tranh CPU và đĩa với Postgres.
- Chỉ thử một instance dashboard.
