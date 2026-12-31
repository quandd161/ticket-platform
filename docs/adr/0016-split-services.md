# ADR-0016: Tách service core / inventory / queue

- Trạng thái: Accepted — 2026-12-22. Làm theo lộ trình P5 (HANDOFF §7); bản monolith vẫn chạy được và vẫn là mặc định.

## Bối cảnh

`inventory` và `waitingroom` chịu tải khác hẳn phần còn lại (ADR-0001). Khi tách, luồng "tiền về → bán vé → đơn `PAID`" không còn nằm
trong một transaction được nữa. Đây là bài học chính của P5.

## Quyết định

**1. Một repo, một image, chọn vai bằng Spring profile.** Hai kiểu triển khai chạy cùng một code nên so sánh được với nhau.

| Service | Module | Database |
|---|---|---|
| `core` | catalog, campaign, identity, order, payment, audit | `core` |
| `inventory` | inventory, cổng chặn phòng chờ (`QueueGate`) | `inventory` |
| `queue` | waitingroom | `queue` (cấu hình phòng), Redis (hàng đợi) |
| `monolith` | tất cả | `ticketing` |

`DeploymentFilter` là bảng duy nhất nói class nào chạy ở đâu. Module mới chưa có trong bảng thì app không khởi động.
Gateway nginx chia đường theo URL và không cho `/internal/**` đi từ ngoài vào.

**2. Mỗi service một database**, không service nào đọc bảng của service khác. Ba database hiện nằm chung một server Postgres.
Monolith và bản tách dùng chung Redis và Kafka trên máy dev, nên mỗi bên có số Redis DB và tiền tố topic riêng (`REDIS_DB`, `TOPIC_PREFIX`).
Khoá Redis đặt theo id của Postgres; trùng id là bên này sửa kho của bên kia.

**3. Bộ đếm vé mỗi user chuyển từ `campaign` sang `inventory`.** Nó phải cùng transaction với kho, để giữ vé không cần giao dịch phân tán.
`campaign` vẫn sở hữu luật bán (đợt nào mở, giới hạn bao nhiêu). Giới hạn được chép vào `user_purchase.per_user_limit` lúc giữ vé.

**4. HTTP khi người gọi cần câu trả lời ngay, Kafka khi việc bắt buộc phải xảy ra.**

| Lời gọi | Cách | Bên kia chết thì sao |
|---|---|---|
| inventory → core: đợt bán | HTTP, có cache | Dùng lịch đã biết; suất chưa từng hỏi thì `503` |
| inventory → core: quyền vào presale | HTTP | `503` |
| inventory → core: hold nào phải giữ lại | HTTP | Sweeper dừng: trả vé muộn, không thu vé của người đang trả tiền |
| inventory → queue: danh sách phòng | HTTP, có cache | Dùng danh sách đã biết; vừa khởi động mà chưa hỏi được thì đường giữ vé trả `503`, các việc khác vẫn chạy |
| core → inventory: checkout, tạo kho, số vé còn | HTTP | `503`, client gọi lại với cùng Idempotency-Key |
| core → inventory: bán vé, trả vé | Kafka qua outbox | Lệnh nằm chờ, inventory sống lại thì làm tiếp |
| inventory → core: đã bán hay không | Kafka | Như trên |

**5. Saga cho bước bán vé.** Thêm trạng thái đơn `CONFIRMING` và trạng thái giao dịch `RECEIVED` (tiền đã về, chưa biết có vé không):

```
tiền về   → [core]      payment RECEIVED, đơn CONFIRMING, outbox CONFIRM_SALE   (một transaction)
          → [inventory] hold ACTIVE → CONVERTED, trả lời sold = true / false
sold      → [core]      đơn PAID, payment SUCCEEDED
không     → [core]      đơn EXPIRED, payment REFUND_PENDING → hoàn tiền
```

- Bước không đảo được (bán vé) nằm giữa, và chỉ có một phép bù: hoàn tiền. Không có trạng thái "đã trả tiền mà vé chưa rõ" kéo dài vô hạn.
- Đơn `CONFIRMING` không bị hết hạn, và hold của nó được giữ lại.
- **Đối soát:** đơn ở `CONFIRMING` quá 30 giây thì gửi lại lệnh. Đối soát với cổng thanh toán giữ như ADR-0011.
- **Message lỗi:** DB hay Kafka chết thì thử lại mãi. Message hỏng, hoặc nói về đơn không tồn tại, thì ghi log rồi bỏ qua: thử lại sẽ chặn mọi
  đơn nằm sau nó, còn bỏ qua thì đối soát vẫn gửi lại được.
- **Một đồng hồ cho việc thu hồi vé.** Sweeper của inventory lấy giờ trước, gửi giờ đó sang core để hỏi "hold nào phải giữ", rồi dọn theo đúng
  giờ đó. Mỗi bên dùng đồng hồ của mình thì mạng chậm hoặc đồng hồ lệch là vé của người đang trả tiền bị thu hồi.
- Monolith đi qua đúng các trạng thái này, nhưng trong một transaction.

**6. Outbox chỉ ở phía core.** Inventory không cần: nó commit offset sau khi đã trả lời, nên chết ở giữa thì lệnh đến lại, và bán lại một hold
đã bán vẫn trả lời "đã bán". Mọi message đều có thể đến trùng; compare-and-set lo việc đó. Key Kafka là `holdId`.

**7. Checkout gọi inventory ngoài transaction** của core, để không giữ kết nối DB trong lúc chờ mạng.

**8. Nhiều instance cho `inventory`** (2026-12-29): `INVENTORY_REPLICAS=3 INVENTORY_DB_POOL=7`, với v3 hoặc v2b mặc định (`V2B_COMMIT_TOGETHER`).
- Gateway chia cho instance đang ít việc nhất, và hỏi instance khác đúng một lần khi không có trả lời. Trước đây gateway không tự gửi lại; nay được vì giữ vé bắt buộc có Idempotency-Key. Tạo kho thì vẫn không gửi lại.
- `core` và `queue` gọi `inventory` qua cổng nội bộ 8081 của gateway, không qua DNS. Đổi lại, gateway chết thì checkout cũng chết; nhưng khi đó khách cũng không vào được.
- Không gạch tên instance theo số lần lỗi (`max_fails=0`): lúc quá tải thì cả ba cùng bị gạch.
- Tổng kết nối tới Postgres giữ khoảng 20, bất kể số instance.
- Với v2b, thêm instance chỉ để bền hơn, không nhanh hơn ([đo](../benchmarks/2026-12-29-v2b-commit-together.md)). Các chiến lược Postgres khác (v0–v2, `V2B_LOCK_LATE*`, v2c) thì chạy một instance: khoá dòng kho chờ client gửi `COMMIT`,
  nên một instance treo hay nguội làm mọi instance khác đứng theo.

**9. Nhiều instance cho `core`** (2026-12-29): `CORE_REPLICAS=3 CORE_DB_POOL=7`. Không phải sửa code Java: job nào cũng đã chịu được nhiều instance (khoá trong Postgres, `SKIP LOCKED`, hoặc compare-and-set).
- Gateway chia cho instance đang ít việc nhất, và hỏi instance khác đúng một lần. `POST` chỉ được gửi lại ở những API mà gửi hai lần vẫn ra một kết quả: checkout, trả tiền, mua vé bán lại, webhook thanh toán, soát vé.
  API admin và cổng thanh toán giả thì không gửi lại, trừ khi chưa nối được tới instance.
- `inventory` gọi `core` qua cổng nội bộ 8082 của gateway, cùng lý do với cổng 8081 ở mục 8.
- Tốc độ gửi thư (`NOTIFICATION_RATE`, 200 thư/giây) tính riêng cho từng instance. Nhà cung cấp thư có trần thì chạy N instance phải chia nó cho N.
- Từ 2 instance trở lên thì Postgres là chỗ nghẽn ([đo](../benchmarks/2026-12-29-core-instances.md)). Instance thứ ba chỉ để bền hơn.
- Instance bị treo mà chưa chết: đơn thuộc phần Kafka của nó phải chờ ít nhất 10 giây (hết session của consumer) mới có instance khác nhận.

**10. Nhiều instance cho cả ba service** (2026-12-29): `CORE_REPLICAS=3 INVENTORY_REPLICAS=3 QUEUE_REPLICAS=3 CORE_DB_POOL=7 INVENTORY_DB_POOL=7`, với v2b hoặc v3.
- Mất nguyên một máy (mỗi máy một instance của từng service) thì vẫn bán được: vài chục lần gọi lỗi, không ai phải bỏ cuộc, tiền và vé khớp ([đo](../benchmarks/2026-12-29-all-instances.md)).
- `inventory` hỏi danh sách phòng chờ của `queue` qua cổng nội bộ 8083 của gateway. Hỏi thẳng qua DNS thì có thể trúng instance cũng đang khởi động, và `inventory` từ chối giữ vé tới 12 giây. Vậy là **mọi lời gọi HTTP giữa các service đều qua gateway**.
- Mua trọn vẹn thì nghẽn ở CPU của `core`, nên chọn v3 không làm nó nhanh hơn.

**11. Giới hạn số request cùng lúc, và tách cửa cho người đang mua** (2026-12-30): không có giới hạn thì 2.000 kết nối đủ làm JVM của `inventory` hay `core` hết heap và chết ([đo](../benchmarks/2026-12-30-many-connections.md)).
- Gateway đặt `max_conns` cho mỗi instance, quá thì trả 503 ngay. Tổng hai cửa không quá 500, mức đã đo là chịu được với heap 320 MB.
- `inventory_crowd` 200 (giữ vé, xem số vé còn), `inventory` 100 (hold của mình, lời gọi nội bộ). `core_crowd` 200 (xem sự kiện, giá, đăng nhập...), `core` 300 (checkout, trả tiền, đơn, vé, soát vé, admin, nội bộ).
- API mới mặc định rơi vào cửa đám đông của `core`. API mà người đã có vé hay đơn phải gọi thì thêm vào cửa riêng trong `nginx.conf`.
- Đổi lại: đông vừa phải (500 kết nối) cũng đã có người bị bảo quay lại sau vài giây.
- SSE không bị giới hạn ở gateway; app tự chặn ở 5.000 người xem mỗi instance, mức này chưa đo với heap 320 MB.

**12. Monolith tự làm việc đó trong app** (2026-12-30): nó không có gateway đứng trước, nên 5.000 kết nối làm người mua chờ hơn 20 giây và 10.000 thì app chết ([đo](../benchmarks/2026-12-30-monolith-crowd.md)).
- `shared/InFlightLimit` đếm request đang xử lý theo hai nhóm như gateway: đám đông 200 (`CROWD_LIMIT`), người đã giữ được vé 300 (`MEMBERS_LIMIT`). Quá thì trả `503 too-busy` ngay. `DeploymentFilter` chỉ bật nó ở monolith.
- Cách chia nhóm phải giống `nginx.conf`; `InFlightLimitTests` so hai nơi. Riêng hàng đợi phòng chờ ở monolith tính là đám đông.
- Heap 60% thay vì 70%: 10.000 kết nối và v3 cần thêm RAM ngoài heap, để 70% thì container bị giết.
- Kết quả ([đo](../benchmarks/2026-12-30-monolith-limit.md)): 10.000 kết nối app vẫn sống, một lượt mua khi có 5.000 người cùng giữ vé từ 22,5 giây còn 3,6 giây (p50).
- Không dùng `max-connections` của Tomcat: nó không phân biệt được ai đang trả tiền, và người đến sau chờ mà không được báo.
- Bản nhiều vùng tắt giới hạn đám đông trong app và đếm ở cửa vào ([ADR-0024](0024-multi-region.md) mục 13): cửa vào coi 503 của app là vùng hỏng và dồn người xem sang vùng kia.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Ba repo / ba project Gradle | Không còn so được monolith và bản tách trên cùng code; một người làm |
| 2PC / XA | Một bên chết là bên kia giữ khoá trên dòng kho nóng |
| Bán vé qua HTTP đồng bộ | Hết giờ thì không biết vé đã bán hay chưa; vẫn cần đối soát, và webhook phải chờ inventory |
| Debezium đọc outbox | Thêm một hệ thống phải vận hành; CDC thuộc P7 |
| Giữ bộ đếm user ở campaign | Mỗi lần giữ vé thêm một lượt mạng, và phải bù khi một bên thất bại |
| Tách `campaign` khỏi core | Lộ trình chỉ yêu cầu Inventory + Queue; phần nóng của nó (bộ đếm) đã đi theo inventory |

## Hệ quả

- **Tiền về rồi nhưng đơn chưa `PAID` ngay.** Client phải coi `CONFIRMING` là "đang xử lý".
- Lỗi được cô lập một phần: core chết thì suất diễn đã biết lịch vẫn giữ được vé, nhưng không checkout được.
- **Tốn RAM hơn:** ba JVM, mỗi JVM cần khoảng 200–280 MB ngoài heap. Vì vậy heap chỉ đặt 50% giới hạn của container; đặt 70% thì inventory
  từng bị giết vì hết RAM.
- Service chết thì tự khởi động lại (`restart: unless-stopped`) và làm tiếp các lệnh đang chờ. Kafka chờ hết session của consumer cũ (10 giây) rồi
  mới giao việc.
- JVM hết heap thì thoát hẳn (`ExitOnOutOfMemoryError`) để được bật lại, thay vì sống dở. `queue` chỉ nhận 1.000 kết nối cùng lúc.
- Mặc định `queue` có 0,25 CPU, chịu ~500 người/giây. Trước đợt mở bán lớn phải tăng `QUEUE_CPUS`.
- **Chưa cô lập hạ tầng.** Postgres, Redis và Redpanda vẫn dùng chung; một cái chết là cả ba service dính.
- `/api/admin/invariants` giờ ghép số từ hai DB, không cùng một thời điểm. Chỉ chính xác khi hệ thống đã yên.
- `INTERNAL_TOKEN` là khoá chung, mặc định dùng cho dev. Chạy thật phải đặt giá trị khác; chưa có mTLS.
- Chưa có tracing xuyên service. Gateway, Postgres, Redis, Redpanda vẫn chỉ có một.
- **Không chuyển dữ liệu** từ DB monolith sang ba DB mới. Bản tách bắt đầu với DB trống.
- Số migration dùng chung cho mọi thư mục (`db/migration`, `db/core`, `db/inventory`).

## Kiểm chứng

- `SplitFlowTests` (v2b và v3): chạy ba service thật trong test, gồm mất lệnh, message trùng và trái ngược, inventory không nghe, vé đã bị thu hồi.
- `ServiceSchemaTests`: schema ba DB khớp với monolith. `ModularityTests`: ranh giới module.
- `scripts/bench-split.sh`: giữ vé, cô lập tải, giết inventory và core lúc tiền đang về ([báo cáo](../benchmarks/2026-12-23-p5-split.md)). Tóm tắt: cùng 2 CPU thì v3 chậm hơn
  monolith ~3 lần, v2b ngang nhau; người xem sự kiện không còn bị bão giữ vé làm chậm; giết service không làm lệch tiền và vé.
- `scripts/bench-inventory-instances.sh`: nhiều instance `inventory`, dừng, giết, treo từng cái ([báo cáo](../benchmarks/2026-12-29-inventory-instances.md)); `SERVICE=core` làm vậy với `core` ([báo cáo](../benchmarks/2026-12-29-core-instances.md)), `SERVICE=all` làm mất cả máy ([báo cáo](../benchmarks/2026-12-29-all-instances.md)).
