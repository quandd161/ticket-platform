# Hướng dẫn toàn bộ hệ thống đặt vé

Tài liệu này giải thích dự án từ đầu cho người chưa biết gì về nó: hệ thống làm gì, vì sao thiết kế như vậy, chạy thử ra sao, và đọc code từ đâu.
Mỗi phần chỉ giữ ý chính và dẫn link tới nơi ghi chi tiết.

> Nội dung theo trạng thái ngày 2026-12-29. Tiến độ mới nhất ở [HANDOFF.md §10](../HANDOFF.md). Nếu tài liệu này và code khác nhau thì code đúng.

| Bạn muốn | Đọc |
|---|---|
| Hiểu dự án trong 10 phút | Phần 1, 2, 3 |
| Tự tay mua một tấm vé | Phần 4 |
| Học cách chống bán vượt vé | Phần 5, 6 |
| Hiểu luồng tiền | Phần 8 |
| Biết hệ thống chịu lỗi thế nào | Phần 11, 12 |
| Bắt đầu sửa code | Phần 13, 14 |

**Mục lục**

1. [Dự án này là gì](#1-dự-án-này-là-gì)
2. [Các khái niệm cần biết](#2-các-khái-niệm-cần-biết)
3. [Bức tranh tổng thể](#3-bức-tranh-tổng-thể)
4. [Chạy thử: mua một tấm vé từ đầu tới cuối](#4-chạy-thử-mua-một-tấm-vé-từ-đầu-tới-cuối)
5. [Lõi của hệ thống: không bán vượt vé](#5-lõi-của-hệ-thống-không-bán-vượt-vé)
6. [Vé có ghế](#6-vé-có-ghế)
7. [Trước khi mua: đợt bán, phòng chờ, tài khoản](#7-trước-khi-mua-đợt-bán-phòng-chờ-tài-khoản)
8. [Đơn hàng và thanh toán](#8-đơn-hàng-và-thanh-toán)
9. [Sau khi mua](#9-sau-khi-mua)
10. [Các cách triển khai](#10-các-cách-triển-khai)
11. [Khi có thứ bị hỏng](#11-khi-có-thứ-bị-hỏng)
12. [Làm sao biết hệ thống đúng và nhanh](#12-làm-sao-biết-hệ-thống-đúng-và-nhanh)
13. [Đọc code từ đâu](#13-đọc-code-từ-đâu)
14. [Sửa và mở rộng](#14-sửa-và-mở-rộng)
15. [Những chỗ còn hở](#15-những-chỗ-còn-hở)
16. [Tra cứu nhanh](#16-tra-cứu-nhanh)

---

## 1. Dự án này là gì

Đây là phần backend của một nền tảng bán vé sự kiện (concert, thể thao) có **flash sale**: hàng chục nghìn người cùng bấm mua trong vài giây đầu.
Dự án làm để học thiết kế hệ thống và tối ưu hiệu năng, lấy ý từ Ticketmaster, Queue-it, Taobao và Shopee. Có một trang
mua vé đơn giản để bấm thử; mọi việc trang làm được đều đi qua HTTP API.

### Vì sao bán vé lại khó

Trang bán hàng thường có hàng nghìn mặt hàng, và người mua trải đều. Bán vé thì mọi người dồn vào **cùng một con số**: "khu đứng còn bao nhiêu vé".
Từ đó sinh ra các câu hỏi mà dự án này trả lời:

| Câu hỏi | Trả lời ở |
|---|---|
| Hai người cùng thấy còn 1 vé và cùng bấm mua thì ai được? | Phần 5 |
| Khách giữ vé rồi bỏ đi thì vé về kho thế nào? | Phần 8 |
| Cổng thanh toán báo tiền về hai lần, hoặc không bao giờ báo? | Phần 8 |
| 500.000 người tới cùng lúc thì phục vụ ai trước? | Phần 7 |
| Máy quét vé ở cổng mất mạng thì có cho khách vào không? | Phần 9 |
| Đang bán mà Redis, Kafka hay Postgres chết? | Phần 11 |

### Năm điều không bao giờ được sai

Cả hệ thống xoay quanh năm **invariant**, tức là những điều phải luôn đúng dù tải cao tới đâu hay máy nào chết:

1. **Không bán vượt.** Vé đã bán + vé đang giữ + vé còn lại = tổng số vé. Một ghế không bao giờ thuộc hai đơn.
2. **Không ai mua quá giới hạn**, và request gửi trùng không tạo đơn trùng.
3. **Giữ vé hoặc đơn hết hạn thì vé về lại kho.**
4. **Không đơn nào bị thu tiền hai lần.** Tiền đã thu thì hoặc khách có vé, hoặc được hoàn.
5. **Redis và Postgres khớp nhau** sau khi đối soát.

### Cách làm việc của dự án

Dự án cố ý bắt đầu bằng bản ngây thơ, đo xem nó hỏng ở đâu, sửa, rồi đo lại. Vì vậy trong code có nhiều phiên bản của cùng một việc (ví dụ v0 tới v3 ở
phần 5). Mỗi quyết định được ghi lại thành một ADR trong [docs/adr](adr/README.md), mỗi lần đo có một báo cáo trong [docs/benchmarks](benchmarks).

---

## 2. Các khái niệm cần biết

### Từ của nghiệp vụ

| Từ | Nghĩa | Ví dụ |
|---|---|---|
| **Venue** | Địa điểm, gồm nhiều khu (`section`) | Phú Thọ Arena |
| **Event** | Sự kiện | Concert mùa hè |
| **Performance** (suất diễn) | Một buổi cụ thể của sự kiện. Kho vé thuộc về suất diễn | Tối 1/3, 20:00 |
| **Vé đứng / GA** | Vé theo số lượng, không có chỗ cố định | Khu standing, 5.000 vé |
| **Vé có ghế** | Mỗi vé là một ghế | Hàng A ghế 12 |
| **Price zone** (khu giá) | Nhóm chỗ có cùng giá | VIP 3.000.000đ |
| **Sale phase** (đợt bán) | Khoảng thời gian được mua, kèm giới hạn vé mỗi người | Presale 9–10h, tối đa 2 vé |
| **Hold** (giữ vé) | Vé tạm thuộc về một khách trong 10 phút để họ trả tiền | |
| **Order** (đơn) | Ý định mua, tạo ra từ một hold | |
| **Quota** | Số vé một khách đang chiếm trong một đợt bán | |

Hold và đơn là hai thứ khác nhau. Hold trả lời "vé này đang của ai"; đơn trả lời "khách trả bao nhiêu và đã trả chưa". Một hold có tối đa một đơn.

### Từ của kỹ thuật

| Từ | Nghĩa trong dự án này |
|---|---|
| **Dòng nóng** | Một dòng trong database mà mọi request cùng muốn ghi, nên phải xếp hàng chờ nhau |
| **Idempotent** | Làm hai lần cho cùng kết quả như làm một lần. Cần có vì mạng có thể mất câu trả lời và client phải gửi lại |
| **Idempotency-Key** | Mã do client sinh cho mỗi ý định. Gửi lại cùng mã thì nhận lại kết quả cũ |
| **Compare-and-set (CAS)** | Đổi trạng thái chỉ khi nó đang đúng như ta nghĩ: `UPDATE ... SET status = 'PAID' WHERE status = 'CONFIRMING'`. 0 dòng đổi nghĩa là đã có người làm trước |
| **Sweeper** | Job chạy nền để dọn hold và đơn quá hạn |
| **Đối soát** | Job so hai nơi giữ cùng một thông tin và sửa chỗ lệch |
| **Outbox** | Ghi "việc phải gửi đi" vào database trong cùng transaction với việc chính, rồi mới gửi. App chết giữa chừng cũng không quên |

---

## 3. Bức tranh tổng thể

### Các thành phần

```mermaid
flowchart LR
    C[Khách / k6] --> APP
    GATE[Máy quét ở cổng] --> APP
    subgraph APP[App Spring Boot]
        direction TB
        M[18 module]
        J[Các job nền]
    end
    APP -->|sổ cái: kho, đơn, tiền, vé| PG[(Postgres)]
    APP -->|phòng chờ, rate limit,<br/>kho vé đứng ở v3| R[(Redis)]
    APP -->|event kho ở v3,<br/>lệnh giữa các service| K[[Kafka / Redpanda]]
    APP <-->|tạo giao dịch, webhook, hoàn tiền| PAY[Cổng thanh toán giả lập]
    APP -->|email| MAIL[Hộp thư giả lập]
    PG -.->|Debezium đọc WAL| K
    K -.-> D[Dashboard ban tổ chức]
    APP -.-> P[Prometheus + Grafana]
```

| Thành phần | Dùng để làm gì | Nếu không có |
|---|---|---|
| **Postgres** | Nguồn sự thật cho kho, đơn, tiền, vé | Không chạy được |
| **Redis** | Hàng đợi phòng chờ, rate limit; ở chiến lược v3 còn trừ kho vé đứng | Mất phòng chờ, rate limit cho qua hết. Bản mặc định (v2b) vẫn bán vé được |
| **Kafka** (Redpanda) | Ở v3 chuyển thay đổi kho từ Redis về Postgres; ở bản tách service chuyển lệnh bán vé; ở dashboard chuyển số liệu | Bản mặc định không dùng tới |
| **Cổng thanh toán và email giả lập** | Nằm trong app nhưng chỉ nói chuyện qua HTTP như thật. Chỉnh được độ trễ và tỉ lệ lỗi; cổng thanh toán còn gửi trùng, gửi trễ hoặc làm mất webhook | |

Công nghệ: Java 25 với virtual threads, Spring Boot 4.2, Spring Modulith, `JdbcClient` với SQL viết tay (không dùng JPA, vì bài học nằm ở chính câu SQL;
[ADR-0004](adr/0004-stack-java25-gradle-jdbc.md)), Flyway, Gradle, k6 để tạo tải.

### Các module

App là một **modular monolith**: chạy thành một tiến trình, nhưng code chia thành các module có ranh giới rõ. Module khác chỉ được dùng các type public ở
package gốc; phần trong `internal/` là riêng tư, và test `ModularityTests` sẽ đỏ nếu ai vi phạm ([ADR-0001](adr/0001-modular-monolith.md)).

| Nhóm | Module | Việc |
|---|---|---|
| Trước khi mua | `catalog` | Venue, sự kiện, suất diễn, sơ đồ ghế, bảng giá |
| | `campaign` | Đợt bán, presale, bốc thăm |
| | `waitingroom` | Phòng chờ |
| | `identity` | Tài khoản, JWT, rate limit |
| | `pricing` | Giá động |
| Lúc mua | **`inventory`** ⭐ | Kho vé, giữ vé, giới hạn mỗi người. Phần nóng nhất |
| | `order` | Đơn hàng |
| | `payment` | Giao dịch, webhook, hoàn tiền, đối chiếu sao kê |
| | `promotion` | Voucher |
| Sau khi mua | `ticketing` | Vé QR, soát vé |
| | `notification` | Hàng đợi email |
| | `resale` | Chợ bán lại vé |
| | `transfer` | Tặng vé cho người khác |
| | `changes` | Huỷ, dời suất diễn, trả vé |
| Vận hành | `dashboard` | Số liệu cho ban tổ chức |
| | `audit` | Kiểm tra invariant |
| | `remote` | Nối các service khi chạy tách |
| | `region` | Chạy ở nhiều vùng |
| | `shared` | ID, định dạng lỗi, đồng hồ, lịch chạy job |

### Hành trình của một tấm vé

```mermaid
sequenceDiagram
    autonumber
    actor U as Khách
    participant A as App
    participant G as Cổng thanh toán

    U->>A: Giữ 2 vé
    Note over A: Đợt bán đang mở? Còn giới hạn? Còn vé?<br/>Đủ cả thì trừ kho, hold ACTIVE trong 10 phút
    A-->>U: holdId, hạn giữ
    U->>A: Checkout
    Note over A: Tạo đơn RESERVED, chốt số tiền
    U->>A: Mở thanh toán
    A->>G: Tạo giao dịch
    A-->>U: Link trả tiền
    U->>G: Trả tiền
    G->>A: Webhook "đã thu"
    Note over A: Hold ACTIVE thành CONVERTED (vé đã bán),<br/>đơn thành PAID
    Note over A: Job phát vé, khoảng nửa giây sau:<br/>ký mã QR, xếp email, đơn thành TICKET_ISSUED
    U->>A: Xem vé và mã QR
```

Khách bỏ ngang ở bất kỳ bước nào thì hold hết hạn và vé về kho.

---

## 4. Chạy thử: mua một tấm vé từ đầu tới cuối

### Chuẩn bị

Cần Docker (Compose v2 trở lên), một JDK bất kỳ (Gradle tự tải JDK 25 nếu thiếu), `curl` và `jq`.

```sh
cp .env.example .env        # lần đầu: đổi cổng nếu bị chiếm, đặt MACHINE_LABEL
docker compose up -d        # Postgres, Redis, Redpanda, Prometheus, Grafana
./gradlew bootRun           # app ở cổng 8080, tự tạo bảng
```

Chờ tới khi `curl localhost:8080/actuator/health` trả về `UP`, rồi mở một terminal `bash` khác và chạy lần lượt các lệnh dưới đây.

Mặc định app chạy ở chế độ dev: nó tin header `X-User-Id`, nên không cần đăng nhập. App cũng in cảnh báo về điều này lúc khởi động.

### Cách nhanh: bấm trên trình duyệt

```sh
scripts/demo-data.py        # tạo 3 sự kiện mẫu: bán thường, có mã mời, có phòng chờ, chưa mở bán
```

Mở http://localhost:8080, tạo tài khoản, bấm "Xem hộp thư giả lập" để lấy mã xác minh, rồi chọn ghế và trả tiền ở cổng giả lập. Mở thêm một cửa sổ ẩn danh với tài
khoản khác để thử tặng vé hoặc bán lại. Code của trang ở [static/](../src/main/resources/static).

Muốn tự dựng sự kiện thì mở http://localhost:8080/admin.html (trang ban tổ chức): tạo địa điểm, sự kiện, suất diễn, rồi mở đợt bán. Ở chế độ dev, tài khoản nào cũng vào được trang này.
Tắt chế độ dev thì admin thấy mọi sự kiện, còn mỗi ban tổ chức chỉ thấy sự kiện của mình ([ADR-0031](adr/0031-organizer-permissions.md)).

Các bước dưới đây làm cùng việc đó bằng `curl`, để thấy từng lời gọi API.

### Bước 1. Dựng một buổi diễn

```bash
API=http://localhost:8080
# Gửi POST với tư cách khách $ME. Mỗi lần gọi là một ý định mới, trừ khi đặt KEY
post() { curl -sS -X POST "$API$1" -H 'Content-Type: application/json' -H "X-User-Id: ${ME:-42}" \
              -H "Idempotency-Key: ${KEY:-$(uuidgen)}" -d "${2:-}"; }
get()  { curl -sS "$API$1" -H "X-User-Id: ${ME:-42}"; }

VENUE=$(post /api/admin/venues '{ "name": "Phú Thọ Arena", "city": "HCM", "sections": [
  { "code": "GA",  "name": "Standing", "kind": "GA",     "capacity": 100 },
  { "code": "VIP", "name": "VIP",      "kind": "SEATED", "rows": 10, "seatsPerRow": 20 } ] }' | jq .id)

EVENT=$(post /api/admin/events '{ "name": "Concert thử", "organizer": "Me" }' | jq .id)

SHOW=$(post /api/admin/performances '{ "eventId": '$EVENT', "venueId": '$VENUE',
  "startsAt": "'$(date -u -d '+60 days' +%FT%TZ)'", "priceZones": [
  { "code": "GA",  "name": "Vé đứng", "price": 800000,  "sectionCodes": ["GA"] },
  { "code": "VIP", "name": "VIP",     "price": 3000000, "sectionCodes": ["VIP"] } ] }')
PERF=$(jq .id <<<"$SHOW")
GA=$(jq '.gaInventories[0].gaInventoryId' <<<"$SHOW")
VIP=$(jq '.priceZones[] | select(.code == "VIP") | .id' <<<"$SHOW")

# Mở bán: tối đa 4 vé mỗi người. Bỏ bước này thì giữ vé nhận 403 sale-not-open
post /api/admin/performances/$PERF/sale-phases '{ "startsAt": "'$(date -u -d '-1 hour' +%FT%TZ)'",
  "endsAt": "'$(date -u -d '+30 days' +%FT%TZ)'", "perUserLimit": 4 }' | jq
```

(`date -d` là cú pháp của Linux. Trên macOS dùng `date -u -v+60d +%FT%TZ`.)

### Bước 2. Giữ vé

```bash
HOLD=$(KEY=giu-$PERF post /api/performances/$PERF/holds '{ "gaInventoryId": '$GA', "quantity": 2 }' | jq -r .holdId)
echo "hold: $HOLD"

# Mạng chập chờn, client gửi lại đúng request đó: nhận lại hold cũ, không giữ thêm vé
KEY=giu-$PERF post /api/performances/$PERF/holds '{ "gaInventoryId": '$GA', "quantity": 2 }' | jq -c '{holdId, status}'

# Giữ thêm 3 vé: 2 + 3 > 4 nên bị từ chối
post /api/performances/$PERF/holds '{ "gaInventoryId": '$GA', "quantity": 3 }' | jq -c '{title, status}'

# Khách khác nhờ hệ thống chọn hai ghế VIP liền nhau
ME=43 post /api/performances/$PERF/holds '{ "bestAvailable": { "priceZoneId": '$VIP', "quantity": 2 } }' | jq -c .items

sleep 1    # số vé còn được cache 1 giây
get /api/performances/$PERF/availability | jq -c '{conLai: .ga[0].available, gheDaMat: .unavailableSeatIds}'
```

Còn 98 vé đứng và 2 ghế đã mất. Request giữ thêm 3 vé nhận `422 limit-exceeded`.

### Bước 3. Đặt đơn và trả tiền

```bash
ORDER=$(post /api/holds/$HOLD/checkout | jq -r .orderId)
PAY=$(post /api/orders/$ORDER/payments | jq -r .redirectUrl)
get /api/orders/$ORDER | jq -c '{status, totalAmount}'      # PAYMENT_PROCESSING, 1600000

post "$PAY?outcome=SUCCESS" | jq -c .status                 # khách bấm "trả tiền" ở cổng
sleep 2
get /api/orders/$ORDER | jq -c .status                      # TICKET_ISSUED
```

### Bước 4. Xem vé và vào cổng

```bash
QR=$(get /api/orders/$ORDER/tickets | jq -r '.tickets[0].qr')
TICKET=$(get /api/orders/$ORDER/tickets | jq -r '.tickets[0].id')
get /api/tickets/$TICKET/qr.svg > ve.svg                    # mở bằng trình duyệt

scan() { post /api/gate/check-ins '{ "performanceId": '$PERF', "device": "'$1'",
         "scans": [{ "scanId": "'$(uuidgen)'", "qr": "'$QR'", "admitted": false }] }' | jq -c '.results[0] | {result, usedBy}'; }
scan cong-A      # ACCEPTED
scan cong-B      # ALREADY_USED, usedBy cong-A

curl -sS "$API/mock-mail/inbox?to=user-42@dev.invalid" | jq -c '.[].subject'
```

### Bước 5. Kiểm tra sổ sách

```bash
get /api/admin/invariants/$PERF | jq '{ok, ga, quotaViolations, orderMismatches, paymentMismatches, ticketMismatches}'
```

`ok: true` nghĩa là vé, đơn, tiền và mã QR khớp nhau. Bạn nên chạy lệnh này sau mọi thử nghiệm.

### Thử làm hỏng nó

Cho cổng thanh toán "quên" gửi webhook, rồi mua lại:

```bash
curl -sS -X PUT $API/mock-gateway/config -H 'Content-Type: application/json' -d '{ "latencyMs": 50, "failureRate": 0,
  "duplicateWebhookRate": 0, "webhookDelayMs": 0, "dropWebhookRate": 1 }' > /dev/null
H2=$(ME=44 post /api/performances/$PERF/holds '{ "gaInventoryId": '$GA', "quantity": 1 }' | jq -r .holdId)
O2=$(ME=44 post /api/holds/$H2/checkout | jq -r .orderId)
post "$(ME=44 post /api/orders/$O2/payments | jq -r .redirectUrl)?outcome=SUCCESS" | jq -c .status
ME=44 get /api/orders/$O2 | jq -c .status                   # vẫn PAYMENT_PROCESSING dù tiền đã bị trừ
```

Khoảng một đến một phút rưỡi sau, xem lại đơn đó: nó thành `TICKET_ISSUED`. Job đối soát đã tự hỏi cổng và tìm ra khoản tiền. Trả cổng về bình thường
bằng cách gửi lại lệnh `PUT` với `dropWebhookRate` bằng 0.

Nhiều ví dụ hơn (voucher, phòng chờ, đăng ký tài khoản) ở [http/holds.http](../http/holds.http). Mô tả đầy đủ API ở [design/02-api.md](design/02-api.md).

---

## 5. Lõi của hệ thống: không bán vượt vé

Đây là phần đáng học nhất. Kho của một khu vé đứng là **một dòng** trong bảng `ga_inventory`, và mọi người mua cùng ghi vào dòng đó. Dự án đi qua bảy
phiên bản, mỗi phiên bản là một class cài interface
[`GaReservationStrategy`](../src/main/java/com/ticketing/inventory/internal/GaReservationStrategy.java) (riêng v3 đi đường khác hẳn). Chọn bằng cấu hình
`ticketing.inventory.ga-strategy`, hoặc biến `GA_STRATEGY` khi chạy trong Docker.

### v0: ngây thơ, và sai

```sql
SELECT available FROM ga_inventory WHERE id = 7;        -- đọc được 1
-- Java: 1 >= 1, còn vé
UPDATE ga_inventory SET available = 0 WHERE id = 7;     -- ghi đè
```

Hai request cùng đọc thấy 1, cùng ghi 0, và một vé bán cho hai người. Đo với 1.000 vé và 5.000 người: **khoảng 5.000 người giữ được vé**. Đáng sợ hơn là cột
`available` lúc đó vẫn dương, nên nhìn riêng nó thì không biết đã bán vượt; phải đối chiếu với tổng số vé đã giữ.

### v1: khoá trước khi đọc

```sql
SELECT available FROM ga_inventory WHERE id = 7 FOR UPDATE;   -- người khác phải chờ
UPDATE ga_inventory SET available = available - 1 WHERE id = 7;
```

Đúng, nhưng cả người sẽ bị báo hết vé cũng phải xếp hàng chờ khoá mới biết là hết.

### v2: kiểm tra và trừ trong một câu

```sql
UPDATE ga_inventory SET available = available - 1 WHERE id = 7 AND available >= 1;
```

Đổi 1 dòng là được vé, 0 dòng là hết. Không còn khe hở giữa đọc và ghi. Có thêm ràng buộc `CHECK (available >= 0)` làm lớp chặn cuối.

### v2b: khoá muộn (mặc định)

Khi một transaction ghi vào dòng kho, nó giữ khoá dòng đó **tới lúc COMMIT**. Mọi việc nằm giữa hai thời điểm này đều bắt người khác chờ. Vì vậy chỉ cần
đổi thứ tự câu lệnh:

```mermaid
flowchart LR
    subgraph v2[v2: giữ khoá lâu]
        direction LR
        A1[Trừ kho 🔒] --> A2[Ghi hold 🔒] --> A3[COMMIT 🔓]
    end
    subgraph v2b[v2b: giữ khoá ngắn]
        direction LR
        B0[Xem còn vé không,<br/>không khoá] --> B1[Ghi hold] --> B2[Trừ kho 🔒] --> B3[COMMIT 🔓]
    end
```

Bước xem trước (**precheck**) loại ngay người đến khi đã hết vé, mà không mở transaction. Số nó đọc có thể hơi cũ, nhưng không sao: câu `UPDATE` ở cuối mới
là nơi quyết định.

Bản mặc định còn gửi câu trừ kho và `COMMIT` tới Postgres **trong cùng một lượt**. Nhờ vậy khoá không bao giờ phải chờ app: app có treo đúng lúc đó thì
người khác vẫn mua được. Thiếu vé thì ràng buộc `CHECK (available >= 0)` làm câu trừ kho lỗi, và Postgres bỏ luôn `COMMIT` phía sau. Tên trong cấu hình là
`V2B_COMMIT_TOGETHER`; bản gửi hai lượt là `V2B_LOCK_LATE_PRECHECK` ([ADR-0006](adr/0006-ga-lock-late-precheck.md),
[đo](benchmarks/2026-12-29-v2b-commit-together.md)).

> **Quy tắc phải giữ:** trừ kho luôn là câu cuối trước COMMIT. Thêm một câu lệnh sau nó là làm chậm mọi người mua.

### v2c: chia kho thành nhiều dòng

Thay một dòng 10.000 vé bằng 16 dòng (**bucket**), mỗi request chọn ngẫu nhiên một dòng. Khó ở chỗ vé lẻ: tổng còn 2 vé nhưng nằm ở hai bucket thì phải
gom lại mới bán được cho người mua 2 vé. Cách này chỉ có lợi khi Postgres còn dư CPU ([ADR-0007](adr/0007-ga-stock-buckets.md)).

### v3: trừ kho ở Redis, ghi sổ sau

```mermaid
flowchart LR
    U[Khách] --> S[Lua script ở Redis<br/>kiểm tra trùng, giới hạn, kho<br/>rồi trừ kho và ghi event]
    S -->|trả lời 201 ngay| U
    S --> R[EventRelay] --> K[[Kafka]] --> W[LedgerWriter<br/>ghi theo lô] --> P[(Postgres)]
    X[StockReconciler<br/>mỗi 60 giây] -.->|so và sửa lệch| S
    X -.-> P
```

- Redis chạy mỗi Lua script trọn vẹn rồi mới chạy cái khác, nên kiểm tra và trừ kho không bị chen ngang. Script đó cũng ghi luôn event, nên không
  có chuyện trừ kho mà quên event.
- `LedgerWriter` gom hàng trăm hold vào một transaction, nên dòng nóng ở Postgres chỉ bị ghi một lần mỗi lô.
- Event có thể đến trùng. `INSERT ... ON CONFLICT DO NOTHING` và CAS làm cho lần thứ hai không đổi gì.

**Cái giá của v3:** khách nhận "giữ được vé" trước khi hold nằm trong Postgres. Redis chết đúng lúc đó thì có thể mất khoảng một giây hold. Khách đã trả
tiền thì không mất tiền: app chỉ nhận tiền khi hold đã vào Postgres, còn không thì hoàn ([ADR-0008](adr/0008-ga-redis-kafka-pipeline.md),
[ADR-0010](adr/0010-order-state-machine.md)).

### So sánh bằng số

Số request mỗi giây, trung vị ba lần đo. **Chỉ so các số trong cùng một dòng**: các dòng đo ở những phiên khác nhau, và số của cùng một chiến lược lệch
nhau nhiều giữa các phiên.

| Lần đo | Kịch bản | v2 | v2b không precheck | v2b có precheck | v2c, 16 bucket | v3 |
|---|---|---|---|---|---|---|
| [Khoá muộn](benchmarks/2026-12-21-p2-v2b-lock-late.md) | Còn vé | 1.114 | 1.827 | 1.591 | | |
| | 90% đến lúc đã hết | 4.717 | 1.693 | **6.950** | | |
| [v3](benchmarks/2026-12-22-p2-v3-redis-kafka.md) | Còn vé | | | 1.129 | 1.222 | **5.271** |
| | Phần lớn đến lúc đã hết | | | 6.755 | 5.097 | **10.663** |
| [Bucket, Postgres 4 CPU](benchmarks/2026-12-22-p2-v2c-buckets.md) | Còn vé | | | 2.558 | **5.561** | |

**Nên chọn gì?** Mặc định v2b đơn giản và `201` nghĩa là đã ghi chắc vào Postgres. v3 dành cho đỉnh rất cao và chấp nhận rủi ro nói trên; lúc vắng khách nó
còn tốn CPU hơn v2b.

---

## 6. Vé có ghế

Ghế khác vé đứng: mỗi ghế là một dòng riêng, nên tranh chấp trải ra. Vì vậy ghế **luôn ghi thẳng Postgres**, kể cả khi vé đứng chạy v3
([ADR-0012](adr/0012-seated-tickets.md)).

```sql
UPDATE seat_inventory SET status = 'HELD', hold_id = :h
WHERE performance_id = :p AND seat_id = ANY(:ids) AND status = 'AVAILABLE';
```

- **Được hết hoặc không được gì.** Xin 3 ghế mà câu trên chỉ đổi 2 dòng thì rollback, và báo cho khách ghế nào đã mất.
- **Chọn ghế tự động** (`bestAvailable`): hệ thống tìm các ghế liền nhau tốt nhất, rồi chọn **ngẫu nhiên trong 16 nhóm đầu**. Nếu luôn trả nhóm tốt nhất thì
  mọi người lại tranh nhau một chỗ.
- **Không để lại ghế lẻ.** Chọn ghế mà bỏ lại đúng một ghế trống kẹt giữa thì bị từ chối (`422 orphan-seat`), vì gần như không ai mua ghế đó. Chỉ còn cách ấy thì vẫn cho.
- **Sơ đồ ghế tách làm hai.** `/seat-map` nặng nhưng không đổi, cache cả ngày. `/availability` nhẹ và đổi liên tục, chỉ gồm ghế không còn trống.
- **Cập nhật trực tiếp** qua Server-Sent Events: mỗi giây server so ảnh chụp mới với ảnh cũ và gửi phần khác nhau. Số câu SQL không tăng theo số người xem.

Đo 10.000 người tranh 200 ghế: không ghế nào bán trùng. Cho hệ thống chọn ghế thì bán hết sạch, còn để khách bấm mò mà không xem sơ đồ thì sót lại toàn ghế lẻ
([báo cáo](benchmarks/2026-12-22-p3-seats.md)).

---

## 7. Trước khi mua: đợt bán, phòng chờ, tài khoản

### Đợt bán

Không có đợt bán đang mở thì không ai giữ được vé. Mỗi thời điểm một suất diễn chỉ có một đợt mở, nên câu hỏi "áp dụng giới hạn nào" luôn có một đáp án.

Đợt chưa mở thì sửa hoặc xoá được ở trang ban tổ chức. Từ 10 giây trước giờ mở thì chỉ còn đổi được giờ đóng, vì các instance còn nhớ lịch cũ tới 5 giây.
Đợt đang mở thì kéo dài hoặc kết thúc ngay được; người đang giữ vé vẫn trả tiền được. Đợt đã đóng thì không mở lại, hãy tạo đợt mới.

| Loại | Ai mua được |
|---|---|
| `GENERAL` | Mọi người |
| `PRESALE` | Ai đã nhập đúng mã (nhập một lần, không gửi kèm từng request) |
| `VERIFIED_FAN` | Ai đăng ký trước và trúng thăm |

**Bốc thăm kiểm chứng được:** lúc tạo đợt, hệ thống công bố `sha256(seed)`. Bốc xong thì công bố `seed`. Ai cũng tính lại được kết quả, và ban tổ chức không
đổi được `seed` sau khi đã có người đăng ký ([ADR-0013](adr/0013-presale-and-verified-fan.md)).

**Giới hạn mỗi người** là một bộ đếm trong `user_purchase`, tăng bằng đúng một câu có điều kiện trong cùng transaction với việc giữ vé. Thứ tự khoá luôn là
**giới hạn trước, kho sau**, cả lúc giữ lẫn lúc trả; đảo lại là deadlock ([ADR-0009](adr/0009-sale-phase-and-user-quota.md)).

### Phòng chờ

Bật cho từng suất diễn. Khi bật, giữ vé phải kèm một **pass**, và muốn có pass thì phải xếp hàng ([ADR-0014](adr/0014-waiting-room.md)).

```mermaid
flowchart LR
    A[Vào trước giờ mở] -->|xếp ngẫu nhiên| Q
    B[Vào sau giờ mở] -->|ai tới trước đứng trước| Q
    Q[Hàng đợi ở Redis] -->|N người mỗi giây| P[Nhận pass có chữ ký] --> H[Được giữ vé]
```

- **Vào sớm không có lợi**, nên không ai cần tải lại trang liên tục trước giờ mở.
- **Mỗi người chỉ nhận số thứ tự một lần.** Sau đó họ hỏi một con số chung: "đã gọi tới số mấy". Con số này giống nhau với mọi người nên gateway cache
  được; 500.000 người hỏi mà app chỉ nhận vài request mỗi giây.
- **App hẹn giờ hỏi lại** theo chỗ đứng trong hàng, để 500.000 người không cùng hỏi vào đúng giây mở bán.
- **Đông quá sức thì từ chối sớm.** Gateway chỉ giao cho mỗi instance 300 request cùng lúc, phần dư được bảo hỏi lại sau. Hai phần ba số chỗ dành cho người đã ở trong hàng, để người tới lượt lấy được pass. Để tất cả chen vào thì ai cũng quá giờ, và số người vào được hàng chỉ còn khoảng 1/5 tới 1/10
  ([đo quá tải](benchmarks/2026-12-30-queue-overload.md), [đo giữ chỗ](benchmarks/2026-12-30-queue-reserve.md)).
  `inventory` và `core` cũng có giới hạn như vậy: không có nó thì 2.000 người cùng bấm đủ làm service hết bộ nhớ và chết ([đo](benchmarks/2026-12-30-many-connections.md)).
  Monolith không có gateway đứng trước nên tự từ chối bớt ngay trong app ([đo](benchmarks/2026-12-30-monolith-limit.md)).
- Pass có chữ ký nên kiểm tra không cần Redis. Redis chết thì người đã vào vẫn mua tiếp được.

Phòng chờ không làm khách mua xong sớm hơn. Nó đổi việc chờ mù lấy việc chờ có số thứ tự, và giữ cho Postgres không bị dồn.

### Tài khoản và chống spam

Đăng ký và đăng nhập trả về JWT. `IdentityFilter` đổi token thành header `X-User-Id`; các module khác chỉ đọc header này. **Rate limit** là token bucket ở Redis,
theo người và theo IP, khai báo trong [application.yaml](../src/main/resources/application.yaml). Redis lỗi thì rate limit cho qua: nó để giảm tải, không phải
luật bán hàng ([ADR-0015](adr/0015-identity-and-rate-limit.md)).

Muốn lấy vé thì phải **xác minh email** bằng mã 6 số, để một người khó tạo hàng trăm tài khoản. Chế độ dev không bắt.

---

## 8. Đơn hàng và thanh toán

### Vòng đời của đơn

```mermaid
stateDiagram-v2
    [*] --> RESERVED: checkout
    RESERVED --> PAYMENT_PROCESSING: mở thanh toán
    PAYMENT_PROCESSING --> PAYMENT_FAILED: thẻ bị từ chối
    PAYMENT_FAILED --> PAYMENT_PROCESSING: thử lại
    PAYMENT_PROCESSING --> CONFIRMING: tiền về
    CONFIRMING --> PAID: vé đã bán
    CONFIRMING --> EXPIRED: vé không còn, hoàn tiền
    PAID --> TICKET_ISSUED: job phát vé
    TICKET_ISSUED --> REFUNDED: suất diễn bị huỷ
    RESERVED --> CANCELLED: khách huỷ
    RESERVED --> EXPIRED: quá hạn
    PAYMENT_PROCESSING --> EXPIRED: quá hạn + 2 phút
```

(Sơ đồ bỏ bớt vài nhánh hiếm; bản đủ ở [ADR-0010](adr/0010-order-state-machine.md) và [ADR-0026](adr/0026-cancel-reschedule-return.md).) Khi chạy một tiến trình,
`CONFIRMING` chỉ tồn tại bên trong một transaction. Khi tách service, đơn dừng ở đó trong lúc chờ `inventory` trả lời.

Hai luật quan trọng nhất:

1. **Hold quyết định vé thuộc về ai.** Đơn chỉ thành `PAID` khi đổi được hold từ `ACTIVE` sang `CONVERTED`. Không đổi được, tức là vé đã bị thu hồi, thì hoàn tiền.
2. **Ân hạn 2 phút.** Đơn đang trả tiền dở thì vé được giữ thêm 2 phút sau hạn, vì tiền có thể đang trên đường về.

### Cổng thanh toán không đáng tin

Dự án coi cổng là thứ có thể sai theo mọi cách ([ADR-0011](adr/0011-payment-webhook-and-reconciliation.md)):

| Chuyện xảy ra | Cách xử lý |
|---|---|
| Gọi cổng bị timeout, không biết đã tạo giao dịch chưa | Ghi `payment` vào DB trước, dùng id của nó làm mã tham chiếu. Gọi lại không tạo giao dịch thứ hai |
| Cổng chết hẳn | 16 trong 20 lần gọi gần nhất lỗi thì app ngừng gọi nó 5 giây rồi mới thử lại (**circuit breaker**), để khách nhận lỗi ngay thay vì cùng chờ timeout. Có cảnh báo `PaymentGatewayDown` |
| Webhook đến hai lần | Lưu `eventId`, trùng thì bỏ qua. Việc lưu và việc xử lý nằm trong cùng một transaction |
| Webhook giả mạo | Kiểm tra chữ ký HMAC |
| Webhook không bao giờ đến | Sau 1 phút, job đối soát tự hỏi cổng, mỗi 30 giây một vòng |
| Tiền về khi đơn đã hết hạn, hoặc trả hai lần cho một đơn | Tự động hoàn tiền |
| Cổng đã thu mà ta không còn nhớ khoản đó | Mỗi giờ so sổ với **sao kê** của cổng; khoản lạ chờ người trực duyệt rồi mới hoàn ([ADR-0025](adr/0025-gateway-statement.md)) |

Cả webhook lẫn đối soát đi qua cùng một hàm `applyResult`, nên chỉ có một nơi cần đúng. Thử với 3.000 đơn, một nửa số webhook gửi hai lần, 10% bị mất: số khoản cổng
đã thu bằng đúng số đơn đã trả tiền ([báo cáo](benchmarks/2026-12-22-p1-payment-storm.md)).

**Vì sao không tự hoàn các khoản lạ ở sao kê?** Hàng nghìn khoản "không ai biết" thường nghĩa là ta đang nhìn nhầm database, chứ không phải cổng thu nhầm. Hoàn rồi
thì không lấy lại được.

### Voucher

Mã giảm giá có số lượt giới hạn cũng là một dòng nóng, nên dùng lại đúng cách của v2b: xem trước, rồi trừ lượt ở câu cuối trước COMMIT. Đơn không thành thì trả
lượt ([ADR-0017](adr/0017-voucher.md)).

---

## 9. Sau khi mua

### Vé QR và soát vé khi mất mạng

Mã QR chứa id vé, suất diễn, chỗ ngồi và **chữ ký Ed25519**. Máy quét chỉ giữ khoá công khai, nên kiểm tra được vé thật hay giả mà không cần mạng, và mất một
máy quét cũng không ai in được vé giả ([ADR-0018](adr/0018-qr-tickets-and-gate.md)).

- Có mạng: server đổi vé sang `CHECKED_IN`; quét lần hai bị từ chối.
- Mất mạng: máy tự cho vào nếu chữ ký đúng và nó chưa biết vé này đã dùng. Có mạng lại thì gửi bù.
- Lúc còn mạng, cứ 5 giây máy tải thêm các vé vừa dùng ở cổng khác. Vé đã vào ở cổng khác trước lúc mất mạng thì máy vẫn từ chối được.
- **Cái giá:** ảnh chụp mã QR có thể lọt qua hai cổng nếu nó vào cổng kia sau lúc cổng này mất mạng. Server phát hiện sau và ghi thành sự cố, vì người đã vào rồi thì không từ chối
  được nữa.

Người soát mở `/gate.html` trên điện thoại ([ADR-0034](adr/0034-gate-page.md)):

1. Ở trang ban tổ chức, mục Nhân sự, thêm một máy quét. Mở `/gate.html` trên điện thoại, đăng nhập bằng tên và khoá vừa hiện ra.
2. **Lúc còn mạng**, chọn suất diễn, đặt tên cổng, bấm "Bắt đầu soát vé" và cho phép dùng camera.
3. Đưa mã vào khung. Xanh "MỜI VÀO" thì tự quét tiếp, đỏ thì đọc lý do rồi bấm "Quét tiếp".
4. Mất mạng thì cứ soát tiếp, kể cả khi lỡ đóng trang. Nhãn phía trên cho biết còn bao nhiêu lượt chưa báo về; **đừng xoá dữ liệu trình duyệt khi số đó khác 0**.

Trình duyệt chỉ cho dùng camera khi trang mở bằng HTTPS hoặc `localhost`. Hai cách thử với app đang chạy trên máy tính:

- Android, qua cáp USB: bật gỡ lỗi USB, chạy `adb reverse tcp:8080 tcp:8080`, rồi mở `http://localhost:8080/gate.html` trên điện thoại.
- iPhone hoặc Android, qua Wi-Fi: xem [HTTPS](#https).

### Gửi email

Thư được ghi vào bảng `notification` **trong cùng transaction** với việc chính: đơn có vé thì chắc chắn có thư. Một job gửi dần, thư gấp (báo vé) đi trước thư hàng
loạt (nhắc giờ mở bán). Mỗi thư có một mã riêng để nhà cung cấp không gửi trùng ([ADR-0019](adr/0019-notifications.md)).

### Bán lại vé

Khách không đi được có thể đăng bán, **không cao hơn số tiền đã trả** ([ADR-0022](adr/0022-resale.md)).

- Tiền về thì trong một transaction: mã cũ chết (`REISSUED`), vé mới ra đời với mã mới, ghi nợ tiền cho người bán. Người bán còn giữ ảnh mã cũ cũng không vào được cửa.
- Người bán nhận tiền 24 giờ sau buổi diễn, khi máy quét offline đã đồng bộ. Mã cũ từng được dùng ở cổng thì khoản đó bị treo lại.
- Người mua nên để server chọn vé rẻ nhất. Nếu ai cũng tự bấm vào tin rẻ nhất thì mỗi người phải thử trung bình 32 lần mới được một vé.

### Tặng vé

Mua hộ bạn thì tặng vé qua email: người nhận đồng ý, mã cũ chết, họ có mã mới ([ADR-0028](adr/0028-ticket-transfer.md)). Vé được tặng chỉ để vào cửa hoặc trả về cho người
đã mua, không bán lại được; nếu không, tặng sẽ thành đường vòng qua trần giá của chợ. Suất diễn bị huỷ thì tiền về người đã trả.

### Giá động

Hệ thống so tốc độ vừa bán với tốc độ cần có để hết vé đúng hạn: nhanh quá thì tăng giá, chậm thì giảm, luôn trong khoảng ban tổ chức đặt. Khách trả
**giá thấp nhất trong 60 giây trước lúc giữ vé**, nên không ai bị tăng giá khi đang chọn chỗ. Giá mới chỉ có hiệu lực sau 2 giây và bảng giá chỉ ghi thêm, nên giá ở mọi
thời điểm trong quá khứ luôn tính lại được ([ADR-0023](adr/0023-dynamic-pricing.md)).

### Huỷ, dời suất diễn, trả vé

| Việc | Diễn ra thế nào |
|---|---|
| **Huỷ** | Một transaction nhỏ ngừng bán ngay. Sau đó job hoàn tiền từng lô 500 đơn; app chết giữa chừng thì làm tiếp, không hoàn hai lần |
| **Dời** | Vé giữ nguyên. Tự mở thời hạn trả vé không mất phí |
| **Trả vé** | Từng vé một, trong thời hạn ban tổ chức cho phép. Vé về kho và bán lại được |

Mã của lệnh hoàn chính là id của vé, nên mỗi vé được hoàn tối đa một lần do khoá chính của bảng bảo đảm ([ADR-0026](adr/0026-cancel-reschedule-return.md)).

### Dashboard cho ban tổ chức

Cộng doanh thu bằng SQL ngay lúc mở bán thì rất đắt: 10 người xem làm số đơn mỗi giây giảm khoảng 80%. Vì vậy Debezium đọc nhật ký ghi (WAL) của Postgres, đẩy vào Kafka,
rồi Kafka Streams cộng dồn. Dashboard không hỏi Postgres câu nào, đổi lại số liệu trễ khoảng 1,5 giây ([ADR-0020](adr/0020-organizer-dashboard-cdc.md)).
Mỗi ban tổ chức chỉ thấy suất diễn của mình.

---

## 10. Các cách triển khai

Cùng một image chạy được nhiều kiểu. Vai của tiến trình chọn bằng Spring profile, và [`DeploymentFilter`](../src/main/java/com/ticketing/DeploymentFilter.java) là bảng
duy nhất nói module nào chạy ở đâu.

| Kiểu | Lệnh | Dùng khi |
|---|---|---|
| App trên máy | `./gradlew bootRun` | Viết code hằng ngày |
| App trong container, giới hạn 2 CPU | `./gradlew bootJar && docker compose --profile app up -d --build app` | Benchmark |
| Tách service | `./gradlew bootJar && docker compose --profile split up -d --build` | Học saga, cô lập tải |
| Thêm dashboard | `./gradlew bootJar && scripts/dashboard.sh up` | Xem số liệu bán vé |
| Hai vùng | `./gradlew bootJar && scripts/region.sh up` | Học chuyển vùng |

Dừng container `app` trước khi chạy bản tách, vì hai bên dùng chung cổng. Tắt dashboard bằng `scripts/dashboard.sh down`, không chỉ stop container: để sót replication slot thì
Postgres giữ WAL lại chờ nó.

### Tách service

```mermaid
flowchart LR
    U[Khách] --> G[Gateway nginx]
    G -->|giữ vé, số vé còn| I[inventory]
    G -->|phòng chờ| Q[queue]
    G -->|còn lại| C[core]
    I --> DI[(DB inventory)]
    Q --> DQ[(DB queue)]
    C --> DC[(DB core)]
    C -->|lệnh bán vé, trả vé<br/>qua outbox| K[[Kafka]] --> I
    I -->|đã bán hay chưa| K
    C <-->|HTTP: checkout, đợt bán| I
```

"Tiền về" và "bán vé" giờ nằm ở hai database, nên không còn gói trong một transaction được. Thay vào đó là một **saga**: `core` ghi nhận tiền và gửi lệnh bán vé;
`inventory` trả lời bán được hay không; không được thì `core` hoàn tiền. Đơn chờ quá 30 giây thì lệnh được gửi lại ([ADR-0016](adr/0016-split-services.md)).

| Được | Mất |
|---|---|
| Người xem sự kiện không bị bão giữ vé làm chậm (p50 từ 93–380 ms còn 1–2 ms với v2b) | v3 chậm khoảng 3 lần nếu giữ nguyên tổng CPU |
| Chạy nhiều instance `queue`, `core`, và `inventory` (với v3 hoặc v2b mặc định): [mất nguyên một trong ba máy vẫn bán được vé](benchmarks/2026-12-29-all-instances.md) | Thêm khoảng 1 GB RAM, tốn CPU hơn mỗi đơn |
| Một service chết không kéo theo cả hệ thống | Khó hiểu và khó gỡ lỗi hơn |

Bản một tiến trình vẫn là mặc định.

### Nhiều vùng

Mỗi suất diễn thuộc về một vùng chủ và có bản sao ở vùng kia. Ý chính: **chỉ chờ vùng kia trước những việc không rút lại được**, như nhận tiền hay cho xem mã QR. Nếu chờ ở
mọi COMMIT thì một dòng kho chỉ bán được khoảng 5 vé mỗi giây thay vì 540. Khi thử giết vùng chủ hoặc cắt mạng, không khách nào trả tiền mà mất vé
([ADR-0024](adr/0024-multi-region.md)). Kiểu này chỉ chạy với bản một tiến trình và kho nằm trong Postgres.

---

## 11. Khi có thứ bị hỏng

`scripts/chaos.sh` giết từng thứ trong lúc 40 khách đang mua, rồi đối chiếu mọi điều đã hứa với khách.

| Thứ hỏng | Khách thấy gì | Có mất gì không |
|---|---|---|
| App chết | Gửi lại sang instance khác | Không. Job làm tiếp khi app sống lại |
| Postgres chết | Lỗi vài giây tới khi nó trở lại | Không |
| Redis chết (v2b) | Phòng chờ ngừng, rate limit cho qua | Không mất vé hay đơn. Hàng đợi còn hay mất tuỳ Redis có giữ được dữ liệu không |
| Redis chết rồi bật lại (v3) | Không giữ được vé trong vài giây | Có thể mất khoảng một giây hold |
| Redis chuyển sang máy dự phòng (v3) | Như trên | Có thể mất hold chưa kịp sao chép. Ai đã trả tiền thì được hoàn |
| Kafka chết (v3) | Không thấy gì | Không, event nằm chờ ở Redis |
| Redis đầy (v3) | Người giữ vé mới nhận 503 | Không. Việc đang dở (trả tiền, trả vé) vẫn chạy ([ADR-0027](adr/0027-redis-memory-limit.md)) |
| Cổng thanh toán chập chờn | Đơn chờ lâu hơn | Không |

Các nguyên tắc rút ra ([ADR-0021](adr/0021-failure-handling.md)):

- **Mọi kết nối phải có giới hạn chờ.** Một máy mất điện không báo cho ai biết, và Linux mặc định đợi nó khoảng 15 phút. Test chỉ `docker kill` thì không thấy lỗi này,
  phải rút mạng của container.
- **Postgres có tiếng nói cuối** về việc vé đã bán hay chưa.
- **Lỗi `503` nghĩa là gửi lại được**, miễn là dùng cùng `Idempotency-Key`.

---

## 12. Làm sao biết hệ thống đúng và nhanh

**Test tự động:** `./gradlew test` chạy khoảng 400 test. Test tích hợp dùng Postgres, Redis và Redpanda thật qua Testcontainers, nên cần Docker. Nhiều test cố tình tạo tranh chấp, ví
dụ 300 luồng tranh 50 vé.

**Kiểm tra invariant:** `GET /api/admin/invariants/{performanceId}` đối chiếu kho, giới hạn, đơn, tiền, vé QR, voucher, bán lại, giá và hoàn tiền. Chỉ kết luận khi hệ thống đã yên, vì
lúc đang bán thì số liệu có thể lệch tạm thời.

**Load test:** kịch bản k6 nằm trong [k6/](../k6), gọi qua các script `scripts/bench-*.sh`. Danh sách lệnh ở [README](../README.md). Vài script hay dùng:

| Lệnh | Đo gì |
|---|---|
| `scripts/bench-ga.sh` | So các chiến lược trừ kho v0 → v3 |
| `scripts/bench-seats.sh` | 10.000 người tranh 200 ghế |
| `scripts/bench-payment-storm.sh` | Webhook trùng, trễ, mất |
| `scripts/bench-waiting-room.sh` | 500.000 người vào hàng |
| `scripts/chaos.sh` | Giết từng thứ lúc đang bán |

**Theo dõi lúc chạy:** Grafana ở http://localhost:53000 (dashboard "Ticketing — Overview"), Prometheus ở http://localhost:59090. Prometheus báo khi app hay từng service chết, Postgres, Redis hoặc
Redpanda có chuyện, cổng thanh toán hỏng hoặc có khoản tiền lệch, và **Alertmanager** gửi thư đi. Mặc định thư vào hộp thư thử Mailpit ở http://localhost:58025; đặt `ALERT_EMAIL` và `SMTP_*` trong `.env` để nhận thật.
Prometheus hoặc Alertmanager chết thì container `watchdog` gửi thư thay. Chủ động tắt service mà không muốn bị báo thì chặn trước ở trang Alertmanager ([ADR-0030](adr/0030-alert-delivery.md)).

### Đọc số đo cho đúng

- Chỉ so các số trong **cùng một batch, trên cùng một máy**. Cùng một cấu hình có thể lệch 20–30% giữa hai phiên, có khi hơn.
- JVM vừa khởi động thì chậm hơn nhiều lần. Phải chạy nóng trước khi đo.
- Nhanh mà invariant sai thì kết quả đó vô nghĩa. Luôn kiểm tra invariant sau khi đo.
- Báo cáo ghi cả kết quả xấu và điều chưa giải thích được. Ví dụ, mục tiêu p99 dưới 200 ms khi tranh ghế **chưa đạt**.

---

## 13. Đọc code từ đâu

Nên đi theo đúng hành trình của tấm vé:

| Thứ tự | File | Xem gì |
|---|---|---|
| 1 | [HoldController](../src/main/java/com/ticketing/inventory/internal/HoldController.java) | Cửa vào của việc giữ vé |
| 2 | [HoldService](../src/main/java/com/ticketing/inventory/internal/HoldService.java) | Transaction giữ vé (v0 → v2c), thứ tự câu lệnh, chạy lại khi deadlock |
| 3 | [NaiveGaReservation](../src/main/java/com/ticketing/inventory/internal/NaiveGaReservation.java), rồi các class `*GaReservation` cạnh nó | Từng chiến lược trừ kho |
| 4 | [SeatHoldService](../src/main/java/com/ticketing/inventory/internal/SeatHoldService.java) | Giữ ghế |
| 5 | [OrderService](../src/main/java/com/ticketing/order/internal/OrderService.java) | Checkout, huỷ đơn, tiền về |
| 6 | [PaymentService](../src/main/java/com/ticketing/payment/internal/PaymentService.java) | `applyResult`: nơi duy nhất nhận kết quả thanh toán |
| 7 | [TicketIssuer](../src/main/java/com/ticketing/ticketing/internal/TicketIssuer.java) | Dùng bảng `orders` làm hàng đợi với `SKIP LOCKED` |
| 8 | [RedisStock](../src/main/java/com/ticketing/inventory/internal/RedisStock.java), [EventRelay](../src/main/java/com/ticketing/inventory/internal/EventRelay.java), [LedgerWriter](../src/main/java/com/ticketing/inventory/internal/LedgerWriter.java) | Đường ống v3 |

Các bảng dữ liệu ở [design/01-data-model.md](design/01-data-model.md), sơ đồ trình tự chi tiết ở [design/03-sequences.md](design/03-sequences.md).

### Các job chạy nền

| Job | Nhịp mặc định | Việc |
|---|---|---|
| `HoldSweeper` | 5 giây | Thu hồi hold quá hạn |
| `OrderSweeper` | 5 giây | Đóng đơn quá hạn |
| `TicketIssuer` | 0,5 giây | Phát vé cho đơn đã trả tiền |
| `NotificationSender` | 0,1 giây | Gửi email |
| `PaymentJobs` | 30 giây; sao kê mỗi giờ | Hỏi cổng về giao dịch treo, gửi lệnh hoàn, đối chiếu sao kê |
| `ChangeWorker` | 2 giây | Hoàn tiền khi huỷ suất, báo khách khi dời |
| `ResaleJobs` | 5 giây; trả tiền mỗi 60 giây | Dọn đơn mua lại, trả tiền người bán |
| `WaitingRoomService` | 0,5 giây | Cho người trong hàng vào |
| `PricingService` | 1 giây | Tìm khu tới lượt xét giá |
| `StockReconciler` (chỉ v3) | 60 giây | So Redis với Postgres |

---

## 14. Sửa và mở rộng

Quy ước đầy đủ nằm ở [CLAUDE.md](../CLAUDE.md). Những điều dễ vi phạm nhất:

1. **Đổi trạng thái bằng CAS**, không đọc rồi ghi. Mọi thao tác phải chịu được việc chạy hai lần.
2. **Trừ kho là câu cuối trước COMMIT.** Thứ tự khoá: hold → giới hạn → kho hoặc ghế.
3. **Không gọi mạng trong transaction**: không gọi cổng thanh toán, nhà cung cấp email hay service khác.
4. **Module chỉ ghi vào bảng của mình** và chỉ dùng type public ở package gốc của module khác.
5. **Tiền chỉ đi một đường.** Thêm một thứ trả tiền được thì cài `PaymentTarget`, không viết luồng tiền mới.
6. **Đơn đã trả tiền gồm cả `PAID` lẫn `TICKET_ISSUED`.** Quên trạng thái thứ hai là lỗi hay gặp.
7. **Thứ gì có thể biến mất thì phải có giới hạn chờ.**

| Muốn | Làm |
|---|---|
| Thêm bảng hoặc cột | Migration mới trong `db/core` hoặc `db/inventory`, số tiếp theo là V31. `db/migration` đã đóng |
| Thêm API quản lý (`/api/admin/...`) | Mặc định chỉ admin gọi được. Ban tổ chức cũng cần thì gắn `@ForOrganizers`; test liệt kê mọi API loại này sẽ đỏ cho tới khi bạn ghi rõ nó thuộc nhóm nào |
| Thêm module | Tạo package dưới `com.ticketing`, khai báo trong `DeploymentFilter`. Quên thì app không khởi động |
| Thêm API cho `inventory` hoặc `queue` | Thêm đường dẫn vào [nginx.conf](../infra/gateway/nginx.conf) để bản tách service gửi đúng nơi |
| Thêm API cho người đã có đơn hay vé | Thêm vào cửa riêng của `core` trong cùng file, và vào `InFlightLimit` cho monolith (test sẽ đỏ nếu hai nơi lệch nhau), để đám đông đang xem sự kiện không chen mất chỗ ([lý do](benchmarks/2026-12-30-many-connections.md)) |
| Thêm chiến lược trừ kho | Cài `GaReservationStrategy`, thêm vào enum và vào các test tranh chấp |
| Ra quyết định kiến trúc | Viết ADR theo mẫu trong [docs/adr](adr/README.md) |
| Tối ưu một chỗ | Đo trước, sửa, đo lại, ghi báo cáo vào `docs/benchmarks` |

### HTTPS

Gateway của bản tách service có HTTPS ([ADR-0035](adr/0035-https.md)). Chạy `./gradlew bootJar`, dừng `app` nếu đang chạy, rồi `scripts/https.sh up`. Lệnh này in ra địa chỉ, và mặc định chỉ máy tính này
vào được.

**Cho điện thoại cùng Wi-Fi vào:**

1. `scripts/https.sh secrets >> .env`: tạo khoá riêng và tắt chế độ dev. Khoá ký vé cũng đổi, nên vé phát trước đó sẽ bị báo là vé giả. File `.env` này cũng được `./gradlew bootRun` đọc.
2. Chuẩn bị dữ liệu lúc còn đóng với bên ngoài: `TRUST_USER_HEADER=true scripts/https.sh up`, rồi `scripts/demo-data.py`. Trong trang quản lý, tạo một ban tổ chức, giao sự kiện cho ban đó và thêm một máy quét.
   Mua thử vài vé.
3. Thêm `HTTPS_BIND=0.0.0.0` vào `.env`, chạy `scripts/https.sh up`. Còn thiếu khoá nào thì cổng không mở, và lệnh nói thiếu gì.
4. Trên điện thoại, mở `http://<địa chỉ máy tính>:8088/ca.crt` để tải CA của máy này, rồi cài. So dấu vân tay với dòng lệnh đã in.
   - iPhone: mở bằng Safari; Cài đặt → Đã tải về hồ sơ → Cài đặt; sau đó Cài đặt chung → Giới thiệu → Cài đặt tin cậy chứng nhận → bật cho CA này.
   - Android: Cài đặt → tìm "chứng chỉ CA" → Cài đặt chứng chỉ → chọn file vừa tải.
5. Mở `https://<địa chỉ máy tính>:8443/gate.html`.

Không vào được thì thường là tường lửa của máy tính chặn cổng 8443 và 8088, hoặc Wi-Fi không cho các máy thấy nhau. Thử xong thì gỡ CA khỏi điện thoại và bỏ `HTTPS_BIND` khỏi `.env`.
CA này chỉ ký được cho địa chỉ mạng riêng và tên `.local`. Vẫn đừng đưa `infra/gateway/tls-ca/` cho ai.

**Có tên miền thật:** trỏ tên miền về máy chủ, mở cổng 80 và 443, chạy `scripts/https.sh secrets >> .env`, rồi đặt trong `.env`:

```bash
HTTPS_BIND=0.0.0.0
HTTPS_PORT=443
HTTPS_REDIRECT_PORT=80
HTTPS_DOMAIN=ve.example.com
HTTPS_EMAIL=ban@example.com
# Bản thử của Let's Encrypt
ACME_DIRECTORY=https://acme-staging-v02.api.letsencrypt.org/directory
```

Chạy `scripts/https.sh up`. Nhận được chứng chỉ thử rồi thì xoá dòng `ACME_DIRECTORY` và chạy lại, vì bản thật giới hạn số lần xin. Gateway tự gia hạn; hỏng thì có thư cảnh báo khi còn 10 ngày.

### Trước khi chạy thật

Giá trị mặc định trong repo chỉ dành cho dev. Tối thiểu phải đặt:

| Biến | Vì sao |
|---|---|
| HTTPS | Xem [mục trên](#https). `scripts/https.sh secrets` in sẵn phần lớn các dòng dưới đây |
| `TRUST_USER_HEADER=false` | Mặc định ai cũng tự xưng là bất kỳ khách nào, và API admin mở cho mọi người |
| `RATE_LIMIT_ENABLED=true` | Compose tắt nó để benchmark |
| `JWT_SECRET`, `QUEUE_PASS_SECRET`, `PAYMENT_WEBHOOK_SECRET` | Khoá mặc định nằm trong repo |
| `TWO_FACTOR_KEY` | Mã hoá khoá đăng nhập hai lớp trong DB, tối thiểu 32 byte. Cất kỹ: mất hoặc đổi nó thì mọi người phải cài lại |
| `TICKET_PRIVATE_KEY`, `TICKET_PUBLIC_KEY` | Ai có khoá riêng thì in được vé |
| `INTERNAL_TOKEN` (bản tách), `REGION_TOKEN` (nhiều vùng) | Như trên |
| Tắt cổng thanh toán và email giả lập | `ticketing.payment.mock-gateway-enabled`, `ticketing.notification.mock-mail-enabled` |
| `ADMIN_EMAIL` | Tài khoản đầu tiên được làm admin. Đăng ký email này, xác minh, bật đăng nhập hai lớp, rồi vào trang ban tổ chức, mục Tài khoản: thêm từng ban, cấp quyền cho người đầu tiên của ban đó. Họ tự mời những người còn lại và thêm máy quét ở mục Nhân sự |
| `ALERT_EMAIL`, `SMTP_*` | Không đặt thì cảnh báo chỉ nằm trong Mailpit |
| `ALERT_CHAT_URL` | Kênh cảnh báo thứ hai (webhook của Slack hoặc Discord), để hòm thư hỏng thì vẫn nhận được |
| `HEARTBEAT_URL` | Cả máy chết thì chỉ dịch vụ canh nhịp tim bên ngoài báo được |

---

## 15. Những chỗ còn hở

Đây là dự án học, chưa phải sản phẩm. Các điểm nên biết trước khi dựa vào nó:

- **Bên ngoài chỉ là giả lập**: chưa nối cổng thanh toán hay nhà cung cấp email thật. Hai trang web chỉ đủ để thử.
- **v3 có thể mất hold** khi Redis chuyển sang máy dự phòng. Có một lượt chaos test và một lượt đo nhiều instance cho kết quả xấu mà chưa rõ nguyên nhân.
- **Chuyển sang máy dự phòng là do script hoặc người trực**, chưa có Sentinel hay Patroni.
- **Với v2b, thêm instance `inventory` chỉ để bền hơn, không nhanh hơn**: trần nằm ở Postgres.
- **Vết request bị đứt** ở đường ghi sổ của v3 và ở các job nền ([ADR-0029](adr/0029-tracing.md)).
- Chưa đặt `ALERT_CHAT_URL` mà hòm thư hỏng thì không có cảnh báo nào tới: mọi thư đi chung một tài khoản SMTP. Cả máy chết thì chỉ được báo nếu đã đặt `HEARTBEAT_URL`.
- **Trang soát vé chưa thử trên điện thoại thật**, chỉ mới thử bằng Chrome trên máy tính với camera giả lập ([ADR-0034](adr/0034-gate-page.md)).

Danh sách đầy đủ ở [HANDOFF.md §10, "Việc tiếp theo"](../HANDOFF.md).

---

## 16. Tra cứu nhanh

### Lỗi hay gặp khi gọi API

Lỗi có dạng `application/problem+json`; trường `title` là mã ổn định để client phân loại.

| Mã | Nghĩa | Làm gì |
|---|---|---|
| `403 sale-not-open` | Không có đợt bán đang mở, hoặc suất đã huỷ | Tạo đợt bán, kiểm tra giờ |
| `403 queue-required` | Suất này có phòng chờ | Xếp hàng, gửi `X-Queue-Pass` |
| `403 sale-access-required` | Chưa có quyền ở presale hoặc Verified Fan | Nhập mã, hoặc chờ đợt sau |
| `403 email-not-verified` | Tài khoản chưa xác minh email | Nhập mã trong thư, dùng token mới |
| `403 not-your-event` | Sự kiện này không thuộc ban tổ chức của bạn, hoặc không tồn tại | Admin giao sự kiện cho ban đó |
| `403 two-factor-not-set-up` | Admin chưa bật đăng nhập hai lớp ([ADR-0032](adr/0032-two-factor.md)) | Bật ở trang Tài khoản |
| `403 account-locked` | Tài khoản bị khoá | Admin mở khoá ở trang ban tổ chức |
| `422 orphan-seat` | Cách chọn để lại một ghế lẻ | Lấy thêm ghế trong `seatIds` hoặc dời sang bên |
| `409 sold-out`, `409 seat-unavailable` | Hết vé, ghế đã mất | Chọn chỗ khác |
| `422 limit-exceeded` | Quá giới hạn mỗi người | |
| `409 hold-in-checkout` | Hold đã có đơn | Huỷ đơn thay vì huỷ hold |
| `410 hold-expired` | Quá 10 phút | Giữ lại từ đầu |
| `429 rate-limited` | Gửi quá nhanh | Chờ theo `Retry-After` |
| `503` | Quá tải hoặc một phần hệ thống đang chết | Gửi lại với cùng `Idempotency-Key` |

### Khi chạy thử gặp trục trặc

| Hiện tượng | Nguyên nhân thường gặp |
|---|---|
| Giữ vé luôn trả về cùng một hold | Dùng lại `Idempotency-Key` cũ |
| Kết quả benchmark chậm bất thường | JVM chưa nóng, sweeper đang dọn hold cũ, hoặc ổ đĩa đang chậm (`timeout 15 python3 scripts/bench_fsync.py`) |
| Sửa `infra/prometheus/*.yml` mà không thấy đổi | Cần `docker compose restart prometheus` |
| Dừng nhầm cả Postgres lẫn Grafana | `docker compose stop` phải kèm tên service |
| Test chết với mã 139 | Quá nhiều Redpanda chạy cùng lúc |

### Địa chỉ mặc định

| Dịch vụ | Địa chỉ |
|---|---|
| App, trang mua vé | http://localhost:8080 |
| Trang ban tổ chức | http://localhost:8080/admin.html |
| Trang soát vé | http://localhost:8080/gate.html |
| HTTPS (sau `scripts/https.sh up`) | https://localhost:8443 |
| Jaeger (profile `tracing`) | http://localhost:56686 |
| Grafana / Prometheus | http://localhost:53000 / http://localhost:59090 |
| Alertmanager / hộp thư thử Mailpit | http://localhost:59093 / http://localhost:58025 |
| Dashboard doanh thu trực tiếp | http://localhost:58081/dashboard |
| Postgres | `localhost:55432`, tên DB, user và mật khẩu đều là `ticketing` |
| Redis / Kafka | `localhost:56379` / `localhost:59092` |

### Tài liệu khác

| File | Nội dung |
|---|---|
| [README](../README.md) | Lệnh chạy và cấu trúc thư mục |
| [HANDOFF](../HANDOFF.md) | Bối cảnh, lộ trình, tiến độ từng phiên |
| [CLAUDE.md](../CLAUDE.md) | Quy ước code và các bẫy đã gặp |
| [design/](design) | Mô hình dữ liệu, API, sơ đồ trình tự |
| [adr/](adr/README.md) | 29 quyết định kiến trúc, kèm phương án đã loại và lý do |
| [benchmarks/](benchmarks) | 35 báo cáo đo |
