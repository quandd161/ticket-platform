# Nhiều instance cho cả `core`, `inventory` và `queue`: mất nguyên một máy

- Ngày đo: 2026-12-29, batch `raw/20261229-all-instances/` (máy: `machine.json`)
- Chạy lại: `SERVICE=all PART=faults REPLICAS=3 scripts/bench-inventory-instances.sh` (~5 phút), `PART=scale REPLICAS="3 1"` (~4 phút); thêm `STRATEGY=V3_REDIS_KAFKA` để đo v3,
  `BUYS=40 HOLDS=10 BROWSE=100` cho nửa tải
- Quyết định liên quan: [ADR-0016](../adr/0016-split-services.md) mục 10

## Tóm tắt

- **Mất nguyên một trong ba máy thì vẫn bán được vé**, với cả v2b và v3. Mỗi lượt có 7–80 lần gọi lỗi, không ai phải bỏ cuộc. Tiền, đơn, vé và kho khớp ở mọi lượt.
- **`core` chạy được với v3.** Trước đây chưa đo.
- **3 máy bán nhanh gấp khoảng 3 lần 1 máy.** v3 không nhanh hơn v2b khi tính trọn một lượt mua.
- **Tìm ra và đã sửa một lỗi** chỉ gặp khi `inventory` và `queue` cùng khởi động: `inventory` từ chối giữ vé, lâu nhất 12,4 giây.
- Lúc một máy **bị treo**, có người chờ tới 13–18 giây để mua xong. Đây là chỗ yếu nhất còn lại.
- **Một dự án khác chạy trên cùng máy đã làm sai lệch số đo**, vì bài đo này cần gần hết CPU (mục 5).

## Cách đo

Bản tách service trong một project riêng. Có ba "máy", mỗi máy gồm một `core` (1 CPU, 7 kết nối Postgres), một `inventory` (1 CPU, 7 kết nối) và một `queue` (0,5 CPU).
Gateway 1 CPU, Postgres 2 CPU, Redis và Redpanda mỗi thứ một.

Tải đầy đủ, mỗi giây: 80 người mua trọn vẹn, 20 lượt chỉ giữ vé, 200 lượt xem sự kiện, trong 120 giây. Mọi người đều **đi qua phòng chờ**, mất khoảng 2 giây. Nửa tải là một nửa số đó.
Bước nào lỗi thì client gửi lại sau 1 giây.

Sự cố đánh vào cả ba service của một máy cùng lúc. Giây 10: dừng hẳn hoi máy 1 rồi bật lại. Giây 45: `kill -9` máy 2, bật lại ở giây 52. Giây 85: treo máy 3 trong 15 giây.

## 1. Mất cả máy

| | v2b, nửa tải | v3, nửa tải (2 lượt) | v2b, đủ tải (trước / sau khi sửa mục 3) | v3, đủ tải (trước / sau) |
|---|---|---|---|---|
| Lần gọi lỗi | 7 | 13 / 16 | 48 / 66 | 80 / 63 |
| Trong đó: giữ / checkout / trả tiền / xem | 3 / 0 / 3 / 1 | 1 / 1 / 10 / 1 và 4 / 3 / 4 / 5 | 10 / 10 / 19 / 9 và 0 / 9 / 46 / 11 | 0 / 2 / 45 / 33 và 2 / 6 / 49 / 6 |
| Người bỏ cuộc | 0 | 0 | 0 | 0 |
| Đơn trả tiền (đều có vé) | 4.710 | 4.733 / 4.741 | 9.270 / 9.237 | 9.227 / 9.298 |
| Lượt k6 không kịp gửi | 91 | 68 / 60 | 386 / 495 | 632 / 372 |
| Checkout, gồm cả gửi lại: p99 / lâu nhất (giây) | 0,5 / 6,1 | 0,6 / 6,4 và 0,7 / 6,2 | 2,7 / 8,0 và 3,8 / 8,5 | 4,2 / 8,1 và 2,5 / 6,8 |
| Mua xong lâu nhất, gồm ~2 giây phòng chờ (giây) | 16 | 13 / 13 | 18 / 14 | 16 / 14 |
| Từ lúc mở thanh toán tới lúc có vé: p99 / lâu nhất (giây) | 9 / 12 | 11 / 12 và 12 / 16 | 13 / 64 và 14 / 94 | 14 / 68 và 12 / 62 |

- Ở đủ tải, có những đoạn máy đo chỉ còn rảnh dưới 0,6 trên 8 nhân, nên cột đó **xấu hơn khả năng thật**. Nửa tải còn dư 0,6–5 nhân.
- `queue` không gây lần lỗi nào mà khách thấy được. Phòng chờ nằm ở Redis, mất một instance không mất chỗ của ai.
- Máy bật lại mất 17–31 giây để `core` và `inventory` trả lời, `queue` 33–41 giây vì chỉ có 0,5 CPU. Hệ thống bán tiếp bằng hai máy còn lại, tốc độ không sụp như bản `core` cũ.
- Với v3, máy đang giữ quyền chuyển event từ Redis sang Postgres mà chết thì event dồn lại khoảng 10 giây (nhiều nhất 1.104), rồi máy khác làm tiếp. Không mất event nào.

## 2. Còn lại lỗi gì

- **Máy bị treo (giây 85–100):** kết nối vẫn mở nên gateway phải chờ đủ 2–6 giây rồi mới hỏi máy khác. Một lượt mua có nhiều bước nên có thể trúng nhiều lần.
- **Trả tiền** chiếm phần lớn lỗi ở đủ tải. Nhiều khả năng do **cách đo**: cổng thanh toán giả nằm ngay trong tiến trình `core`, nên dừng `core` là dừng luôn cổng đang xử lý. Cổng thật nằm ngoài.
- **Vé tới muộn hơn 60 giây**, chỉ ở đủ tải: webhook của cổng giả cũng nằm trong bộ nhớ của `core` và chết theo nó. Khi đó phải chờ job đối soát, chạy sau 60–90 giây. Con số khớp, nhưng đây là suy ra từ code, chưa lần theo từng đơn.
- Đơn thuộc phần Kafka của máy chết phải chờ hết session của consumer (10 giây), nên p99 của "có vé" nằm ở 9–14 giây.

## 3. Lỗi đã sửa: `inventory` bật lại nhưng từ chối giữ vé

Lúc khởi động, `inventory` hỏi `queue` xem suất nào đang có phòng chờ. Chưa biết thì nó từ chối mọi lượt giữ vé, đúng như thiết kế. Nhưng nó hỏi thẳng qua DNS (`http://queue:8080`), nên có thể trúng đúng instance `queue`
cũng đang khởi động. Gateway thấy nó trả 503 chứ không phải mất kết nối, nên không hỏi instance khác.

Khởi động lại 3 `inventory` cùng lúc với 1 trong 3 `queue`, 4 lượt (`raw/20261229-all-instances/rooms-restart.txt`):

| | Cũ | Mới |
|---|---|---|
| Số lần `inventory` từ chối giữ vé sau khi đã nhận request | 4 / 12 | 0 / 12 |
| Lâu nhất | 12,4 giây | – |

**Sửa:** `inventory` hỏi qua cổng nội bộ 8083 của gateway, không trả lời thì gateway hỏi instance `queue` khác. Ở bài mất cả máy, 3 và 8 lượt giữ vé lỗi lúc máy 1 quay lại (v2b) nay còn 0. **Tổng số lỗi thì không giảm rõ**, vì phần lớn
lỗi không đến từ đây.

## 4. Thêm máy thì nhanh hơn bao nhiêu

150 người mua liên tục, 20 giây mỗi vòng, 200 lượt xem mỗi giây. Phần này **không qua phòng chờ**, vì vài giây chờ tới lượt sẽ thành trần của số đo.

| | v2b, 1 máy | v2b, 3 máy | v3, 1 máy | v3, 3 máy |
|---|---|---|---|---|
| Người mua xong/giây (vòng 1 / 2) | 51 / 70 | 151 / 186 | 47 / 60 | 153 / 186 |
| CPU `core` (trần 1 CPU mỗi instance) | hết | cả ba đều hết | hết | cả ba đều hết |
| CPU Postgres đã dùng (trần 40 CPU-giây) | 16–20 | 27–31 | 15–17 | 25–28 |
| Máy đo còn rảnh | 61–65% | 17–21% | 61–67% | 15–19% |

- **Chỗ nghẽn là CPU của `core`**, không phải kho. Vì vậy v3 không giúp gì cho trọn lượt mua; nó chỉ có lợi khi rất nhiều người giữ vé mà ít người mua.
- Báo cáo [`core`](2026-12-29-core-instances.md) cùng ngày kết luận Postgres là trần và instance thứ ba không giúp thêm. Ở đây Postgres mới dùng 62–77%, và cả ba `core` đều hết CPU. Hai batch khác nhau (`inventory` 1 so với 3 instance,
  máy đo bận khác nhau) và lần này không đo mức 2 máy, nên **chưa kết luận được** instance thứ ba đáng giá bao nhiêu.
- Vòng 2 luôn nhanh hơn vòng 1 khoảng 20–40%: JVM vẫn còn nóng dần lên.

## 5. Số đo bị một dự án khác làm lệch

Hai container của dự án `pixel-canvas` trên cùng máy khởi động lại liên tục vì Kafka của chúng đã tắt: mỗi cái khoảng 600 lần trong 23 giờ, không giới hạn CPU, có lúc một cái dùng 3,7 trên 8 nhân.
Cùng bản code, cùng đủ tải v2b:

| | Lúc chúng còn chạy (`r1`) | Sau khi dừng (`full`) |
|---|---|---|
| Lần gọi lỗi | 781 | 48 |
| Đơn trả tiền | 8.318 | 9.270 |
| Checkout p99 | 7,8 giây | 2,7 giây |

Mỗi bên chỉ một lượt. Chúng bắt đầu khoảng 17:45 ngày 28/12, nên **mọi batch đo ngày 29/12 trước 17:03 đều chạy trong tình trạng này**. Chúng chỉ đáng ngại với bài dùng gần hết CPU như bài này.
Các lượt chậm chưa rõ nguyên nhân ở những báo cáo khác cùng ngày thì **không phải do chúng** mà rất có thể do ổ đĩa ([đo ngày 30/12](2026-12-30-slow-disk.md)).

Script giờ ghi số nhân máy còn rảnh ở từng giây.

`load80`, `load40` (không sự cố) và `half1-…-V2B` cũng dính một phần nên không dùng trong bảng nào.

## Giới hạn

- Ba "máy" là ba nhóm container trên cùng một máy thật, k6 cũng vậy. Chưa có mạng thật giữa các máy.
- Mỗi tình huống một hoặc hai lượt.
- Gateway, Postgres, Redis, Redpanda vẫn chỉ có một, nên máy chứa chúng mà chết thì vẫn dừng bán.
- Ở lượt v2b sau khi sửa, gateway ghi 11.933 lần "no live upstreams" (các lượt khác: 0–173). Các bước đo được không có lỗi tương ứng nên có thể nằm ở phần làm nóng, nhưng chưa xác nhận. `queue` vẫn bị gạch tên sau một lần lỗi
  (`max_fails=1`), điều `inventory` đã phải bỏ vì lúc quá tải thì cả ba cùng bị gạch: nghi phạm đầu tiên. *(30/12: đúng là quá tải gây ra kiểu lỗi này, đã sửa, xem [báo cáo](2026-12-30-queue-overload.md); riêng lượt nói trên thì không kiểm tra lại được.)*
- Chưa thử ghế ngồi, bán lại, soát vé.
