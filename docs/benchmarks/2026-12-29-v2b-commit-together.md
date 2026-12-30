# v2b: gửi UPDATE và COMMIT trong một lượt (2026-12-29)

- Máy: `may-chinh` (i3-13100, 8 CPU), Postgres 2 CPU. Dữ liệu: `raw/20261229-v2b-commit/`
- Chạy lại: `STRATEGIES="V2B_LOCK_LATE_PRECHECK V2B_COMMIT_TOGETHER" scripts/bench-ga.sh` (thêm `DB_RTT_MS=1` cho mục 2);
  `INVENTORY_DB_POOL=7 HOLDS=400 PART=faults STRATEGY=V2B_COMMIT_TOGETHER scripts/bench-inventory-instances.sh` (~5 phút)
- Quyết định liên quan: [ADR-0006](../adr/0006-ga-lock-late-precheck.md), [ADR-0016](../adr/0016-split-services.md) mục 8

## Tóm tắt

- **Một instance treo không còn chặn được ai.** Dừng, giết, treo lần lượt ba instance: 4 lần giữ vé bị lỗi, vẫn bán ~430 vé/giây. v2b cũ trong cùng batch: 10.486 và 34.738 lỗi, có lúc không bán được vé nào.
- **Database cách app 1 ms thì nhanh gấp khoảng 3 lần** (~1.400 so với ~390–460 vé/giây). Database cùng máy với app thì không nhanh hơn.
- Thêm instance vẫn không làm v2b nhanh hơn: được độ bền, không được tốc độ.
- Mọi lượt đều đúng số vé; tiền, đơn và vé khớp.

Sau khi đo, `V2B_COMMIT_TOGETHER` thành mặc định, vì khoá không phụ thuộc app là tính chất của thiết kế ([ADR-0006](../adr/0006-ga-lock-late-precheck.md)).

## Đã làm gì

v2b cũ gửi `UPDATE ga_inventory`, chờ trả lời, rồi mới gửi `COMMIT`. Từ lúc `UPDATE` xong tới lúc `COMMIT` tới nơi, Postgres giữ khoá dòng kho mà không làm gì. App treo, JVM nguội hay mạng xa đều kéo dài đoạn chờ này, và mọi người mua khác xếp hàng
sau nó.

`V2B_COMMIT_TOGETHER` gửi `UPDATE ...; COMMIT` trong một lượt. App không còn được hỏi lại giữa chừng, nên câu `UPDATE` không kèm điều kiện "còn đủ vé" nữa mà để ràng buộc `available >= 0` chặn. Thiếu vé thì câu này lỗi, Postgres bỏ qua `COMMIT` phía sau,
và cả hold vừa ghi bị huỷ. Trả vé (user bỏ, hết hạn, huỷ đơn) cũng đi cách này.

## 1. Mất từng instance

Cách đo như [báo cáo trước](2026-12-29-inventory-instances.md): 3 instance × 7 kết nối, 400 lượt giữ vé và 30 người mua trọn vẹn mỗi giây trong 120 giây. Giây 10 dừng instance 1, giây 45 giết instance 2, giây 85 treo instance 3 trong 15 giây.
Chạy xen kẽ mới, cũ, mới, cũ.

| | v2b cũ, 2 lượt | Mới, 2 lượt |
|---|---|---|
| Lần giữ vé bị lỗi | 10.486 / 34.738 | 4 / 4 |
| Lần checkout bị lỗi | 1.531 / 5.110 | 0 / 0 |
| Vé giữ được (cần khoảng 51.600) | 42.104 / 32.428 | 51.600 / 51.598 |
| Trong 15 giây có instance treo | 72 / 1 vé | 6.422 / 6.446 vé |
| Chờ giữ vé, gồm cả gửi lại: p99 | 33 / 59 giây | 0,06 / 0,3 giây |
| Lâu nhất | 54 / 95 giây | 5,0 / 5,0 giây |

- Bản cũ sập từ giây 30, **trước** khi có instance nào bị treo: instance 1 vừa bật lại, JVM còn nguội, `UPDATE` xong mà lâu mới gửi được `COMMIT`.
- 5 giây lâu nhất ở bản mới là request đang nằm trên instance bị treo: gateway chờ 5 giây rồi hỏi instance khác.

## 2. Tốc độ khi không có sự cố

200 người giữ vé liên tục, luôn còn vé. Mỗi dòng là hai batch chạy ngược thứ tự nhau; số trong ngoặc là từng lượt.

| Vé/giây | v2b cũ | Mới |
|---|---|---|
| Database cùng máy (3 lượt) | 380 (380, 237, 1.083)<br>1.098 (639, 1.294, 1.098) | 1.072 (1.072, 522, 1.076)<br>1.082 (1.082, 1.095, 555) |
| Mạng tới database 1 ms (2 lượt) | 388 (325, 452)<br>459 (465, 453) | 1.391 (1.134, 1.648)<br>1.408 (1.154, 1.661) |

- **Cùng máy:** một lượt gửi chỉ tốn khoảng 0,01 ms còn ghi đĩa khoảng 0,6 ms, nên bớt một lượt gửi không đáng kể. Median 380 của batch đầu không phải là lợi thế của bản mới: các lượt tốt của hai bên ngang nhau.
- **5 trong 12 lượt cùng máy chỉ đạt một nửa hoặc ít hơn, ở cả hai bên, chưa rõ vì sao.** Script này chưa ghi fsync nên không kiểm tra được nghi vấn ổ đĩa. *(30/12: đo lại thì lượt nào sụp cũng trùng lúc SSD chậm, xem [báo cáo](2026-12-30-slow-disk.md).)*
- **Mạng 1 ms:** thời gian giữ khoá của bản cũ tăng thêm đúng 1 lượt gửi-nhận cho mỗi vé, nên trần còn khoảng 450. Bản mới không có đoạn đó.

Khi phần lớn request đến sau lúc hết vé (5.000 vé, 50.000 request, database cùng máy): cũ 2.383 / 5.080 / 5.702 request/giây, mới 2.247 / 4.442 / 5.086. Mới thấp hơn 6–13% ở cả ba lượt, nhưng chỉ có một thứ tự chạy (cũ trước), nên chưa biết là thật hay
nhiễu.

Nhiều instance, 400 người liên tục, database cùng máy, từng vòng 15 giây:

| Vé/giây | 1 instance × 7 kết nối | 3 instance × 7 kết nối |
|---|---|---|
| v2b cũ | 1.432 / 1.504 | 1.308 / 1.394 |
| Mới | 1.727 / 1.861 | 1.369 / 1.230 |

Ba instance không nhanh hơn một ở cả hai bản: trần nằm ở Postgres.

## Giới hạn

- **Máy không yên lúc đo.** Hai container của dự án khác (`pixel-canvas-app-*`) tự khởi động lại liên tục, khoảng 45 giây một lần, và một phiên làm việc khác có dựng một stack tạm, có thể trùng với batch hết vé hay lượt sự cố đầu tiên. Cả hai
  bản cùng chịu, nhiễu này không phải lý do của những lượt chậm ([đo ngày 30/12](2026-12-30-slow-disk.md)). Khác biệt ở mục 1 và ở mạng 1 ms lặp lại qua các lượt xen kẽ nên không đến từ đây.
- Monolith: huỷ đơn và trả vé đã bán gọi vào kho từ transaction của đơn, nên ở đó **vẫn giữ khoá theo cách cũ**; `COMMIT` sớm sẽ chốt luôn việc dở dang của đơn. Giữ vé, user tự bỏ và hết hạn thì đi cách mới.
- Chưa áp dụng cho v2c (bucket) và ghế ngồi. Ghế vẫn chờ client, nhưng chỉ chặn người tranh cùng ghế.
- Mạng 1 ms là giả lập bằng toxiproxy, chỉ đo với monolith.
- Request thua ở vé cuối cùng để lại một dòng ERROR trong log Postgres; precheck chặn gần hết các request khác.
