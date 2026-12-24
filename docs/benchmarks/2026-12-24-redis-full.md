# Redis đầy giữa lúc đang bán

- Ngày đo: 2026-12-24, batch `raw/20261224-redis-full/` và `raw/20261224-redis-headroom/` (máy: `machine.json`)
- Chạy lại: `SCENARIOS="v3:redis-full" scripts/chaos.sh` (~80 giây), `scripts/bench-redis-headroom.sh` (~1 phút)
- Quyết định liên quan: [ADR-0027](../adr/0027-redis-memory-limit.md)

## Tóm tắt

- **Trước:** Redis đầy là bị giết. Nếu bộ nhớ vẫn tiếp tục bị chiếm thì nó chết đi chết lại; 25 khách đã trả tiền mà 90 giây sau vẫn chưa có vé.
- **Sau:** Redis sống. Khách mới nhận 503, khách đang mua dở vẫn trả tiền và nhận vé được. 0 hold mất, invariant đúng.
- **Chỉ đặt `maxmemory` là chưa đủ:** suốt 12 giây Redis đầy, không ai checkout hay trả tiền được, và khách nhận 500.
- **Redis chỉ nên dùng nửa RAM của container.** Ở container 512 MB, từ 60% trở lên Redis bị giết khi ghi lại AOF, 9/9 lượt.

## 1. Đầy 12 giây trong lúc bán (v3)

Hai instance app, 40 khách mua liên tục 25 giây. Giữa chừng, dữ liệu rác chiếm hết bộ nhớ Redis (container 512 MB), 12 giây sau thì được dọn.

| Cấu hình | Lúc đầy: hold mới / đơn / trả tiền | Lỗi khách thấy lúc đầy | Trả tiền → có vé | Yên sau |
|---|---|---|---|---|
| Code cũ, không `maxmemory`, rác vẫn tiếp tục tới | 6 / 25 / 25 | 586 × 503 | 1.518 → **1.493** | **không yên sau 90 s** |
| Code cũ, không `maxmemory`, rác ngừng khi Redis chết | 142 / 165 / 165 | 160 × 503 | 1.099 → 1.099 | 18 s |
| Code cũ, chỉ đặt `maxmemory` | 0 / **0** / **0** | 1.433 × **500** | 1.188 → 1.188 | 25 s |
| **Bản mới** | 0 / 5 / 22 | 1.397 × 503 | 1.113 → 1.113 | 24 s |

- Bản mới chỉ có 22 lần trả tiền lúc đầy vì chỉ còn bấy nhiêu khách đang mua dở; những người còn lại đang đứng ở bước giữ vé.
- Hàng 2: Redis chết một lần, nạp lại AOF, và may là không đầy lại. Con số 142 hold là sau khi nó sống lại.
- Hàng 1 chạy bằng bản đầu của kịch bản (rác ghi liên tục 12 giây), các hàng sau bằng bản cuối (ghi rác tới khi đầy, rồi hạ trần xuống 90% mức đang dùng để không còn khe hở).
  Vì vậy hàng 1 chỉ cho thấy chuyện gì có thể xảy ra, không so từng con số với các hàng khác.
- Mỗi cấu hình chạy một lần. Tổng số hold khác nhau do thời gian khách phải chờ, không dùng để so tốc độ.

Chạy lại ba kịch bản cũ với cấu hình Redis mới: bật lại từ AOF, failover, máy Redis biến mất. Cả ba 0 hold mất, 0 khách mất tiền, invariant đúng. Với v2b, Redis đầy không ảnh
hưởng tới việc bán: kho nằm ở Postgres (rate limit tắt trong stack này; lượt v2b chạy bằng một bản kịch bản trước đó, Redis chỉ sát trần chứ không đầy hẳn).

### Lỗi mà lượt chạy trên không thấy

`EventRelay` giữ khoá trong Redis bằng `SET NX`, lệnh bị từ chối khi đầy. Trong 12 giây khoá chưa hết hạn vì `EXPIRE` vẫn chạy được, nên relay sống. Nhưng nếu instance giữ khoá
khởi động lại đúng lúc đó thì không ai lấy được khoá nữa, và hold không tới Postgres. `RedisHoldServiceTests` xoá khoá lúc Redis đầy để bắt lỗi này. Bỏ cờ `allow-oom` khỏi từng
script trong 10 script của kho (kể cả khoá relay) thì đều có test đỏ.

## 2. Chừa bao nhiêu RAM

Nạp hold giống v3 tới khi Redis từ chối, rồi ghi lại AOF trong lúc sửa liên tục các hold ngẫu nhiên. Đây là trường hợp xấu: tốc độ sửa cao hơn nhiều so với lúc bán thật.

| `maxmemory` | Container 512 MB: đỉnh RAM | Container 1.536 MB: đỉnh RAM | Số hold chứa được (1.536 MB) |
|---|---|---|---|
| **50%** | 83%, sống 3/3 | 78%, sống 2/2 | **1,51 triệu** |
| 60% | bị giết 3/3 | 93%, sống 2/2 | 1,75 triệu |
| 70% | bị giết 3/3 | chưa đo | |
| 80% | bị giết 3/3 (một lần chỉ tiến trình ghi AOF chết) | chưa đo | |

Mỗi hold tốn khoảng 520 byte, gồm hold, key chống trùng và bộ đếm giới hạn của user.

### AOF buffer không tính vào `maxmemory`

Đĩa chậm thì lệnh ghi dồn trong RAM chờ fsync, và phần này nằm ngoài `maxmemory`. Bóp đĩa còn 15 MB/s, container 512 MB, mức 50%:

| Tốc độ | AOF buffer đỉnh | RAM đỉnh |
|---|---|---|
| 10.000 hold/giây | 20 MB | 273 MB (53%) |
| Hết tốc độ của Redis | 80 MB | 322 MB (63%) |

## 3. Điều chưa giải thích được

Một lượt trong một batch trước (không giữ số liệu), container 50% bị giết ngay trong lúc nạp hết tốc độ có bật AOF. Nghi là AOF buffer cộng với một lần tự ghi lại AOF đúng lúc SSD chậm, nhưng chạy lại 5
lần (3 lần đĩa thường, 2 lần đĩa bị bóp) thì không tái hiện được. Tốc độ nạp lúc đó cao hơn nhiều lần tốc độ bán của v3.

## 4. Còn hở

- Đầy **vì hold** thì lâu mới vơi: hold đã trả vẫn nằm trong Redis tới 1 giờ sau hạn giữ vé. Chưa đo kịch bản này.
- Cảnh báo trước khi đầy: làm ngay sau đó, xem [báo cáo riêng](2026-12-24-redis-alert.md).
