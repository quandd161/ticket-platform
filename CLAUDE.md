# CLAUDE.md

Dự án cá nhân để học system design / performance: bán vé sự kiện có flash sale. User làm trên nhiều máy và nhiều
session; **repo này là nguồn ngữ cảnh duy nhất** (memory/session của Claude không đi theo giữa các máy).

## Đầu và cuối mỗi phiên

- **Đầu phiên:** `git pull`, đọc `HANDOFF.md` §10 (tiến độ + việc tiếp theo). Đọc thêm phần khác của HANDOFF khi cần.
- **Cuối phiên** (hoặc sau một mốc lớn): cập nhật `HANDOFF.md` §10, rồi hỏi user trước khi commit/push.
- Quyết định kiến trúc → ADR trong `docs/adr/`. Kết quả đo → `docs/benchmarks/` (báo cáo `.md` + `raw/<batch>/`).

## Giao tiếp

- Trả lời user bằng **tiếng Việt**, giữ thuật ngữ kỹ thuật tiếng Anh. Tài liệu trong repo cũng viết tiếng Việt.
- **Bám lộ trình HANDOFF §7/§10.** Kết quả của một batch đo dùng để học và ghi lại, không dùng để đổi lộ trình hay chốt
  quyết định kiến trúc.
- Mỗi bước tối ưu phải **đo được**: làm → đo → ghi số liệu + lý do. Báo cả kết quả xấu và điều chưa giải thích được.

## Lệnh thường dùng

```bash
cp .env.example .env              # lần đầu trên máy mới: chỉnh cổng, MACHINE_LABEL
docker compose up -d              # hạ tầng
./gradlew test                    # cần Docker (Testcontainers); Gradle tự tải JDK 25 nếu thiếu
./gradlew bootRun                 # app trên host, trang mua vé ở http://localhost:8080
scripts/demo-data.py              # dữ liệu mẫu cho trang mua vé (cần chế độ dev)
docker compose --profile tracing up -d jaeger   # rồi chạy app với TRACING_ENABLED=true, xem vết ở http://localhost:56686 (ADR-0029)
TICKETS=60000 REQUESTS=50000 STRATEGIES="..." scripts/bench-ga.sh   # benchmark chiến lược trừ kho (DB_RTT_MS=1: database cách app 1 ms)
scripts/bench-seats.sh            # 10.000 người tranh 200 ghế, nhiều cách khoá (~10 phút)
scripts/bench-payment-storm.sh    # bão webhook thanh toán + kiểm tra tiền ↔ đơn ↔ vé (~5 phút)
docker compose --profile split up -d --build   # core + inventory + queue + gateway; dừng `app` trước (chung cổng), chạy bootJar trước
scripts/https.sh up|status|secrets|down   # HTTPS cho gateway của bản tách, để điện thoại vào được (ADR-0035; chạy bootJar trước)
scripts/bench-split.sh            # monolith so với tách service + giết service, DB riêng bench_* (~30 phút; PART=load|chaos)
scripts/bench-after-sale.sh       # phát vé, giờ mở cổng, gửi thư, voucher nóng (~6 phút; PART=gate|notify|voucher)
scripts/bench-resale.sh           # chợ bán lại: tranh vé rẻ nhất, tranh một vé, mua trọn vẹn (~4 phút)
scripts/bench-pricing.sh          # giá động (PART=cost ~5 phút, PART=market ~33 phút)
scripts/bench-waiting-room.sh     # phòng chờ, 500.000 người vào hàng, bốc thăm (~4 phút)
scripts/bench-queue-crowd.sh      # 500.000 người trong phòng chờ cùng hỏi tiến độ (~4,5 phút; ARRIVE="-60:0" = tự vào hàng trong 60 giây trước giờ mở;
                                  # REPLICAS="3 2" = nhiều instance, FAULTS=1 = giết và treo từng instance)
scripts/bench-inventory-instances.sh   # nhiều instance inventory, SERVICE=core, hoặc SERVICE=all (mất cả máy, mọi người qua phòng chờ): dừng, giết, treo từng cái (PART=faults ~4 phút, PART=scale ~4 phút; STRATEGY=, INVENTORY_DB_POOL=7)
                                  # PART=crowd CROWDS="2000 5000" = hàng nghìn kết nối cùng lúc trong khi có người mua (~1,5 phút mỗi mức)
scripts/bench-monolith-crowd.sh   # monolith với 500–5.000 kết nối trong khi có người mua (~12 phút; RUNS="hold:2000 browse:10000", thêm ":CROWD_LIMIT=0,MEMBERS_LIMIT=0" để bỏ giới hạn)
scripts/dashboard.sh up|status|down [db]   # Debezium + service dashboard
scripts/bench-dashboard.sh        # dashboard qua CDC so với SQL (~8 phút)
scripts/bench-cost.sh             # CPU/RAM/commit mỗi đơn và lúc yên (~2 phút mỗi cấu hình; JFR=1 ghi hồ sơ CPU)
scripts/region.sh up|status|cut|kill|failover|rejoin|down   # hai vùng trên một máy, stack riêng (chạy bootJar trước)
scripts/bench-regions.sh          # nhiều vùng: PART=latency|hot|outage|crowd (outage ~2 phút mỗi kịch bản, SCENARIOS="kill split"; crowd ~1,5 phút mỗi lượt, RUNS="hold:2000 browse:5000:65535")
scripts/bench-statement.sh        # đối chiếu sao kê cổng thanh toán (PART=scale ~2 phút, PART=sale ~3 phút)
scripts/bench-cancel.sh           # huỷ suất diễn 50.000 đơn lúc suất khác đang bán, giết app giữa chừng, 10.000 người trả vé (~15 phút; PART=sale|rush|crash)
scripts/bench-redis-headroom.sh   # Redis dùng bao nhiêu phần RAM thì ghi lại AOF không bị giết (~1 phút)
scripts/bench-redis-alert.sh      # cảnh báo Redis sắp đầy đến trước lúc đầy bao lâu (~3,5 phút)
scripts/bench-redis-release.sh    # Redis đầy vì hold thì bao lâu sau bán lại được (~3 phút)
docker compose run --rm --no-deps -v ./infra/prometheus:/rules:ro --entrypoint promtool prometheus test rules /rules/alerts.test.yml   # test luật cảnh báo
python3 -B infra/watchdog/watchdog_test.py   # test người canh Prometheus và Alertmanager
scripts/check-alerts.sh           # giết từng thứ của bản tách, xem cảnh báo nào tới sau bao lâu (~15 phút, stack riêng; PARTS="services watchers mail all")
scripts/chaos.sh                  # giết từng thứ lúc đang bán (~80 giây mỗi kịch bản, SCENARIOS="v3:redis-failover")
```

## Quy ước code

- Spring Boot 4 / Java 25 / Spring Modulith. Module = package top-level dưới `com.ticketing`; phần riêng tư trong
  `internal/`. Module khác chỉ dùng type public ở package gốc (`ModularityTests` kiểm tra).
- Truy cập DB bằng `JdbcClient` + SQL viết tay, không JPA (ADR-0004). Tham số mảng dùng `SqlArrayValue`.
- Chuyển trạng thái bằng compare-and-set (`UPDATE ... WHERE status = :from`), mọi thao tác phải idempotent.
- Chiến lược trừ kho vé đứng: interface `GaReservationStrategy`, chọn bằng `ticketing.inventory.ga-strategy`.
  Mặc định `V2B_COMMIT_TOGETHER` (ADR-0006): trừ kho phải là **câu cuối trước COMMIT**, và chỉ là
  một `UPDATE` đơn giản. `V2C_BUCKETED` (ADR-0007) chỉ có lợi khi Postgres còn dư CPU.
- `V2B_COMMIT_TOGETHER`: câu kho nối `InventoryRepository.THEN_COMMIT`. Chỉ dùng khi `status.isNewTransaction()` và không còn gì phải ghi sau nó; câu trừ kho phải lỗi khi thiếu vé, không được trả 0 dòng.
- Ghế (ADR-0012) luôn ghi thẳng Postgres, kể cả với v3; thứ tự khoá hold → quota → ghế. Hold ghế tạo ở `SeatHoldService`, sau đó đi
  chung vòng đời qua `Holds`. Ở v3, code đụng hold phải xét `hold.seated()` trước khi gọi `RedisStock`.
- Tách service (ADR-0016): một image, vai chọn bằng profile (`core`, `inventory`, `queue`, `dashboard`; mặc định `monolith`). Module mới phải khai báo trong
  `DeploymentFilter`. `inventory` và `waitingroom` không được gọi thẳng bean của core: đi qua interface có bản HTTP/Kafka trong `remote`.
- Migration: bảng của core vào `db/core`, của inventory vào `db/inventory`; `db/migration` đã đóng (V1–V10). Số thứ tự dùng chung, tiếp theo là V31.
- Không gọi service khác trong transaction (trừ API admin tạo suất diễn). Việc bắt buộc phải xảy ra ở inventory thì đi qua `InventorySteps` (outbox), không gọi HTTP.
- Thu hồi hold: lấy `now` **trước** khi hỏi `HoldExpiryGuard` và dùng đúng `now` đó để dọn. Tên topic luôn đi qua `shared/Topics`.
- Quota mỗi user (bộ đếm ở `inventory`, luật ở `campaign`, ADR-0009): thứ tự khoá luôn là **quota → kho**, cả khi giữ lẫn khi trả vé (dùng `HoldReturns`).
  Suất diễn phải có đợt bán đang mở mới giữ được vé; test dùng `SaleFixtures.openSale`.
- Mọi đường giữ vé hỏi `CampaignApi.openPhase(performanceId, userId, at)`: đợt bán hạn chế cần có quyền trong `sale_phase_access` (ADR-0013).
- Sửa, xoá đợt bán (ADR-0009 mục 8–11) chỉ khi còn hơn 10 giây mới mở, vì `OpenPhases` nhớ lịch 5 giây; sau đó chỉ đổi được giờ đóng, qua `changeEnd` (nhớ `earliest_end`: ở v3, thứ gì trong Redis có hạn sống theo giờ đóng thì mất sớm khi đợt được kéo dài). Việc gì dựa vào giờ mở (như lời nhắc) thì nghe `SaleOpeningChanged`, và đọc đợt bằng `SalePhaseLookup.phase` trong
  transaction để không ghi lại giờ cũ.
- Controller đọc `X-User-Id`, do `IdentityFilter` gắn từ JWT; không tự đọc token. Chặn theo hàng đợi (`QueueGate`) và rate limit là interceptor,
  không đưa vào service (ADR-0014, 0015). Rate limit tắt trong test (`src/test/resources/config`).
- Job `@Scheduled` mỗi cái một luồng (`shared/SchedulingConfig`), nên các job chạy đồng thời với nhau.
- Tiền về: đơn `CONFIRMING`, payment `RECEIVED`, rồi `PaymentApi.saleDecided` chốt; monolith làm trong một transaction, bản tách qua Kafka.
- Đơn chỉ thành `PAID` khi chuyển được hold `ACTIVE → CONVERTED` (ADR-0010). Hold đã checkout chỉ trả vé qua huỷ đơn.
  `inventory` không phụ thuộc `order`; cần hỏi ngược thì khai báo interface ở `inventory` (xem `HoldExpiryGuard`).
- Tiền đã về chỉ có hai kết cục: `SUCCEEDED` (đơn nhận) hoặc hoàn lại (ADR-0011). Gọi cổng thanh toán ngoài transaction.
  Test đi từ hold tới thanh toán thì kế thừa `SaleFlowTest`.
- Voucher (ADR-0017): dòng `voucher` là điểm nóng, nên trừ lượt là câu cuối trước COMMIT của checkout. Thứ tự khoá: đơn → lượt dùng → voucher.
- Vé (ADR-0018): job phát vé lấy đơn `PAID` từ bảng `orders`, chuyển thành `TICKET_ISSUED`. Code hỏi "đơn đã trả tiền chưa" phải tính cả hai trạng thái.
  Job này tắt trong test (`ticketing.tickets.issuing: false`), test nào cần thì tự bật.
- Bán lại (ADR-0022): vé chỉ đổi chủ ở `ResaleService.paymentSucceeded`, qua `TicketingApi.reissue`. Vé cũ thành `REISSUED`: đếm vé của một đơn hay một chỗ phải bỏ
  trạng thái này; hỏi "mã đã chết chưa" phải tính cả `VOID` lẫn `REISSUED`. Thứ tự khoá: đơn → quota → vé → tin đăng.
- Thêm một thứ trả tiền được thì cài `PaymentTarget` (module `payment`), không viết luồng tiền riêng. `payment.order_id` có thể trỏ tới `orders` hoặc
  `resale_order`, xem `payment.kind`.
- Đối chiếu sao kê (ADR-0025): so hai nơi thì đọc sổ ta, hỏi cổng, đọc lại sổ (`StatementCheck.look`), đừng kết luận từ một lần đọc. Hoàn khoản lệch phải do người trực duyệt.
  Thêm một thứ chuyển tiền ra thì phải thấy được qua `PayoutLedger`.
- Huỷ, dời, trả vé (ADR-0026, module `changes`): đường nào nhận tiền hoặc giữ chỗ mới thì phải hỏi `PerformanceInfo.cancelled()` trước khi **mở** giao dịch; tiền đã về thì cứ nhận, job sẽ hoàn.
  Hoàn khoản đã nhận chỉ qua `PaymentApi.refundPart`/`refundRest` (ghi lệnh trong transaction, job gửi sau), khoá tiền trước, đơn sau. Suất diễn huỷ thì đơn `REFUNDED` mà hold vẫn `CONVERTED`.
  Doanh thu là `total_amount - refunded_amount`. Trả vé về kho không được ném lỗi khi sổ lệch (chặn hàng lệnh của inventory).
- Tặng vé (ADR-0028, module `transfer`): tìm khoản tiền của một vé theo `OwnedTicket.paidAs`, không theo id vé. Vé có `giftFrom` thì không bán, không tặng tiếp, không hoàn tiền.
- Ghế lẻ (ADR-0012 mục 9): test và script giữ ghế rải rác thì tắt bằng `SEAT_AVOID_ORPHANS=false`, nếu không nhận `422 orphan-seat`.
- Xác minh email (ADR-0015 mục 6): API mới cho người ta lấy vé thì thêm đường dẫn vào `AccessConfig.VerifiedOnly`. Không áp dụng khi `TRUST_USER_HEADER=true`.
- Thu hồi token (ADR-0015 mục 7): việc gì làm phiên cũ không còn đúng (đổi quyền, khoá, đổi mật khẩu) thì gọi `AccountSessions.end` trong cùng transaction. Token bị từ chối sau tối đa ~2 giây, qua `EndedSessionCache`; đừng hỏi DB theo từng request.
- Phân quyền theo ban tổ chức (ADR-0031): API dưới `/api/admin/` mặc định chỉ `ADMIN`. Cho ban tổ chức gọi thì gắn `@ForOrganizers` và đặt tên biến đường dẫn là `eventId`, `performanceId`, `priceZoneId` hoặc `organizerId`; không có biến nào như vậy thì nhận tham số `OrganizerScope` và tự lọc. Đừng nhớ đệm chủ của sự kiện.
- Đăng nhập hai lớp (ADR-0032): mọi token cấp ở `AccountSessions.open`, chỉ truyền `passedTwoFactor = true` khi vừa gõ đúng mã hoặc đổi từ phiên đã qua. `TwoFactor.check` gọi ngoài transaction. Test cần token admin thì đặt `twoFactor = true` trong `Tokens.Identity`.
- Nhân sự của ban (ADR-0033): thêm người chỉ qua lời mời mà người đó tự nhận. Máy quét là dòng `user_account` có `scanner_name`: không có hộp thư, không xoá mà khoá; chỗ nào liệt kê người thì bỏ nó ra.
- Theo vết (ADR-0029): URL gọi đi dùng tham số mẫu (`/holds/{id}`), không cộng chuỗi. Việc ghi vào DB để luồng khác làm tiếp thì cất `TraceLink.current()` rồi `resume`. Tắt khi benchmark.
- Cảnh báo (ADR-0030): service mới thì thêm vào `prometheus.yml` với nhãn `service`, và vào luật `ServiceDown`. `Watchdog` luôn kêu, không phải sự cố: chỗ nào đếm cảnh báo thì bỏ nó ra. Cảnh báo đi hai kênh, thư và `ALERT_CHAT_URL` (không bắt buộc): tắt hay thêm kênh thì sửa cả `alertmanager.yml` lẫn `watchdog.py`.
- Trang mua vé (`app.js`), trang ban tổ chức (`admin.js`) và trang soát vé (`gate.js`) trong `static/`, dùng chung `ui.js` và `api.js`: JS thuần, không có bước build. Dựng DOM bằng `h()`/`put()`, không dùng `innerHTML`; CSP cấm script và style viết thẳng trong HTML. Mã lỗi mới mà người mua gặp được thì thêm câu tiếng Việt vào `api.js`.
- Trang soát vé (ADR-0034) phải mở được khi mất mạng: file mới mà nó dùng thì thêm vào `FILES` trong `gate-sw.js` (`GatePageTests` kiểm tra). Sửa trang xong thì phải mở hai lần mới thấy bản mới, vì service worker trả bản đã lưu trước.
  Máy quét hỏi phần mới theo `ticket.closed_in` (trigger ghi khi vé rời `ISSUED`). Không dùng giờ quét làm mốc: lượt offline gửi về muộn mang giờ cũ.
- Giá (ADR-0023): giá của đơn tính theo **lúc giữ vé** (`HeldTickets.heldAt`), hỏi qua `CatalogApi.prices(zones, heldAt)`. Đổi giá chỉ qua `CatalogApi.changePrice`; không sửa
  `price_zone.price` khi đã mở bán và không ghi `price_change` có giờ ở quá khứ. Giá không được nằm trong thứ gì cache lâu hơn 1 giây.
- Gửi thư (ADR-0019): gọi `Notifications` trong cùng transaction với việc chính, không gọi thẳng nhà cung cấp.
- Dashboard (ADR-0020): không đọc Postgres. Cần thêm cột thì thêm vào `column.include.list` trong `infra/debezium/connector.json`; không đưa QR, idempotency key
  hay tài khoản ra Kafka. Đơn thành `PAID` phải đặt `paid_at`.
- Kết nối tới thứ có thể biến mất (ADR-0021) phải có giới hạn chờ. Câu SQL dài hơn 30 giây sẽ bị cắt (`DB_SOCKET_TIMEOUT`);
  transaction ngừng gửi lệnh quá 3 giây sẽ bị Postgres huỷ (`DB_IDLE_TRANSACTION_TIMEOUT`).
- Nhiều instance (ADR-0016 mục 8–10): service gọi nhau bằng HTTP thì qua cổng nội bộ của gateway (8081 `inventory`, 8082 `core`, 8083 `queue`), không qua DNS. `core` thì giảm `CORE_DB_POOL` khi tăng `CORE_REPLICAS`, và chia `NOTIFICATION_RATE` cho số instance. `inventory` chỉ khi chạy v3 hoặc v2b mặc định (`V2B_COMMIT_TOGETHER`), và giữ tổng kết nối Postgres khoảng 20 (`INVENTORY_DB_POOL`). API mới của `inventory` phải thêm vào `infra/gateway/nginx.conf`; API mới của `core` mà người đã có vé hay đơn phải gọi thì thêm vào cửa `core`, không thì nó tranh chỗ với đám đông ở `core_crowd` (và vào `shared/InFlightLimit` cho monolith, `InFlightLimitTests` so hai nơi); chỉ cho gửi lại sang
  instance khác khi gửi hai lần cũng ra cùng kết quả (`POST` mới của `core` như vậy thì thêm vào regex ở cùng file). Job mới phải chịu được nhiều instance chạy cùng lúc.
- HTTPS (ADR-0035) nằm ở `compose.https.yaml` và `infra/gateway/https.sh`, không nằm trong stack thường: bài đo vẫn đi HTTP. Thêm một khoá bí mật có giá trị dev trong repo thì thêm vào `SECRETS_NEEDED`, `SECRETS_SET` ở `compose.https.yaml` và lệnh `secrets` của `scripts/https.sh`.
- Nhiều vùng (ADR-0024, module `region`): COMMIT mặc định không chờ vùng kia. Việc không rút lại được (nhận tiền, cho xem QR, chuyển tiền ra) phải gọi `Standby.awaitCopied()`
  ngoài transaction, hoặc `commitWhenCopied()` trong transaction **không giữ dòng nóng**. Job mới tự động chỉ chạy ở vùng chủ; job làm mới bộ nhớ cho người xem thì gắn `@RunsOnStandby`.
  ID mới lấy từ `Ids` hoặc sequence, đừng tự sinh: cửa vào đọc số cụm trong ID. API đọc công khai mới muốn đọc tại chỗ thì thêm vào `edge.conf.template` (`$anywhere`). Đám đông do cửa vào đếm (`$crowd`), không phải app: app trả 503 cho request đọc là cửa vào đẩy người xem sang vùng kia.
- Chạy thật phải đặt `JWT_SECRET`, `QUEUE_PASS_SECRET`, `TWO_FACTOR_KEY`, `REGION_TOKEN`, `TICKET_PRIVATE_KEY`, `TICKET_PUBLIC_KEY`: mặc định trong repo chỉ dùng cho dev.
- Redis đầy (ADR-0027) thì chỉ việc **mới** bị từ chối. Script Lua hay lệnh ghi nào đưa việc dở dang tới cùng, trả vé hay chuyển event đi thì phải có `RedisStock.EVEN_WHEN_FULL`
  (kể cả lấy khoá: `SET` cũng bị từ chối); script tạo thứ mới thì không, và lệnh ghi đầu tiên của nó phải là lệnh thêm dữ liệu.
  Hold đã xong và đã vào Postgres thì hash rời Redis sau 10 giây: code đọc hold ở v3 phải có nhánh hỏi Postgres, và "Redis không có" không có nghĩa là hold không tồn tại.
- v3 (`V3_REDIS_KAFKA`, ADR-0008): mọi thay đổi kho đi Redis trước rồi thành event; không sửa kho thẳng ở DB khi hold còn
  trong Redis. Ngoại lệ: bán vé ghi `CONVERTED` thẳng vào Postgres trong transaction của đơn, vì Redis failover làm mất event (ADR-0021). Bean chỉ của v3 gắn `@V3Only`; test v3 import `RedisKafkaContainers`.

## Bẫy đã gặp

- Container dừng thì target của nó **biến mất** khỏi Prometheus, không về `up=0`: luật "đã chết" phải so với quá khứ (xem `ServiceDown`). Trong test luật, mô phỏng bằng `stale`, không phải `_`.
- Sửa `infra/alertmanager/` thì `docker compose up -d --force-recreate alertmanager`. Sửa `infra/prometheus/*.yml` thì phải `docker compose restart prometheus`: file được mount riêng lẻ, và Prometheus chỉ đọc lúc khởi động.
- **Benchmark chỉ so trong cùng một batch, trên cùng một máy.** Số đo dao động ±20–30% giữa các phiên; mỗi batch có
  `machine.json`. Lần chạy < 15s thì số Prometheus (scrape 5s) không tin được.
- **SSD máy chính ghi vài GB là sụp** (fsync 0,7 → 5–40 ms, chập chờn vài phút, `docs/benchmarks/2026-12-30-slow-disk.md`). Đo ghi đĩa thì chạy nhiều lượt và xem `slowPct` của từng lượt; lượt chậm bất thường thì xem nó trước khi đi tìm lỗi trong code.
- **Trước khi đo, xem `docker stats` có container của dự án khác đang ăn CPU không**, nhất là loại khởi động lại vô tận (`docker inspect -f '{{.RestartCount}}'`). Ngày 29/12 hai container như vậy làm số lỗi tăng từ 48 lên 781. Hỏi user trước khi dừng chúng.
- **Idempotency-Key phải khác nhau giữa các lần chạy / lượt test**, nếu không server trả lại hold cũ (replay) và kết quả sai.
- Monolith tự giới hạn số request cùng lúc (`shared/InFlightLimit`, ADR-0016 mục 12): đám đông 200, người đã giữ được vé 300, quá thì 503 `too-busy`. Bài đo monolith với hơn 200 kết nối mà không gửi lại khi bị từ chối thì chạy với `CROWD_LIMIT=0`.
- Script dựng project riêng thì dùng cổng dưới 32768: từ đó trở lên hệ điều hành cấp cho kết nối tạm, lâu lâu container không mở được cổng.
- Heap của JVM trong container: chừa ~280 MB ngoài heap, thêm ~50 MB nếu nhận 10.000 kết nối (kernel tính RAM của socket vào container; monolith để heap 60%). Container bị giết vì hết RAM thì `docker inspect` có `OOMKilled=true`, log app không ghi gì.
- Mỗi Redpanda giành ~11.000 AIO của máy (trần 65.536): nhiều container test chạy cùng lúc thì chết với mã 139. `RedisKafkaContainers.newRedpanda()` đã hạ mức này.
- `docker compose stop` không kèm tên service là dừng cả hạ tầng lẫn Prometheus/Grafana: luôn ghi tên service cần dừng.
- Monolith và bản tách service dùng chung Redis/Kafka: phải khác `REDIS_DB` và `TOPIC_PREFIX`, nếu không hai bên ghi đè kho của nhau.
- Container Postgres mặc định giới hạn 2 CPU và đó là trần của benchmark GA; nới bằng `POSTGRES_CPUS=4` (ghi vào `machine.json`).
- `SELECT ... FOR UPDATE` bỏ qua một dòng sau khi chờ (WHERE không còn đúng) nhưng **vẫn giữ lock dòng đó** → dễ deadlock.
- **JVM chưa nóng thì chậm đi nhiều lần.** App 1 CPU mất khoảng 80 giây tải nặng mới biên dịch (JIT) xong: 135 → 893 hold/s trên cùng container.
  Đây cũng là lý do lần đo đầu của mỗi chiến lược thường chậm hơn hẳn. `bench-split.sh` warm-up với nhiều CPU và ghi `jitMs` ở mỗi lượt;
  các script cũ warm-up ngắn hơn, nên số tuyệt đối của chúng có thể thấp hơn khả năng thật (chưa đo lại).
- Counter Micrometer tên kết thúc bằng `.created` bị Prometheus bỏ hậu tố → dùng tag `outcome` thay vì đặt tên như vậy.
- Request lặp theo Idempotency-Key: đọc trạng thái tài nguyên **trước**, rồi mới tìm đơn theo key. Đảo lại thì bản gửi trùng nhận nhầm "người khác đã lấy".
- Test chọn sẵn id suất diễn dùng chung DB khi rơi vào cùng fork: kiểm tra dải id chưa ai dùng trước khi thêm test.
- Máy có thể khởi động lại giữa phiên: kiểm tra `docker compose ps` trước khi đo (`bench-ga.sh` tự `up -d`).
- Benchmark v3 để lại trong Redis ~0,5 KB mỗi hold đang giữ, ~150 byte mỗi hold đã xong, tới khi key hết hạn. Chạy nhiều batch liên tiếp thì xem `redis-cli info memory` trước: dữ liệu chỉ được
  nửa `REDIS_MEMORY` (~1,5 triệu hold ở mức mặc định), đầy thì giữ vé trả 503.
- Bash có `pipefail`: `lệnh_có_thể_lỗi | grep -q` luôn sai khi lệnh trước trả mã lỗi, vòng `until` thành vô tận. Lấy output vào biến rồi so.
- Hold quá hạn còn tồn thì sweeper và autovacuum tranh đĩa với phép đo: script đo phải chờ dọn xong (xem `bench-ga.sh`, `bench-waiting-room.sh`).
  Hold của lượt trước hết hạn **giữa** lượt sau (TTL 10 phút) cũng vậy; dùng DB riêng cho mỗi lượt thì tránh được (xem `bench-split.sh`).
- Tắt Debezium mà không xoá slot thì Postgres giữ WAL chờ nó: luôn dùng `scripts/dashboard.sh down`. Offset của connector vẫn còn sau khi xoá connector;
  không có slot mà còn offset thì Debezium bỏ qua bước chụp và dashboard trống trơn (`dashboard.sh` tự xoá).
- k6 `--console-output` ghi nối tiếp vào file cũ. toxiproxy: toxic `latency` vẫn giao nốt dữ liệu sau khi server chết; đổi upstream lúc đang tải thì trả 503.
- nginx trong container: `worker_processes auto` đếm CPU của máy, không đếm `cpus`; đặt bằng số CPU được cấp. `keepalive` của upstream tính theo từng worker: ít hơn số request cùng lúc thì hết cổng.
  Số file cũng theo từng worker, mặc định 1.024: đặt `worker_rlimit_nofile`. Chia đều theo lượt thì một instance JVM nguội kéo chậm tất cả: dùng `least_conn`.
  Lúc quá tải, `max_fails=1` gạch oan mọi instance, còn `max_fails=0` để request dồn tới quá giờ: phải giới hạn bằng `max_conns` (xem `queue`). k6 500 VU không đủ để thấy, cần hơn 1.000 kết nối mỗi instance.
  Một VU đóng vai nhiều người thì người này phải chờ lượt của người kia: xem số đo có phải do k6 tự xếp hàng không trước khi kết luận. `bench-queue-crowd.sh` với 0,25 CPU phải kèm `QUEUE_ASKS_PER_SECOND=750`.
- Virtual thread không tự giới hạn số request: vài nghìn kết nối là JVM 320 MB heap chết vì hết heap. Giới hạn nằm ở `max_conns` của gateway, tổng các cửa ≤ 500 mỗi instance; tăng heap thì mới tăng nó.
- Log của gateway: dòng `upstream_failure <tên upstream>` (từ chối vì hết chỗ) chỉ là 1/1000 số lượt thật, `error_log` của các đường có đám đông chỉ ghi từ mức `crit`. Dòng có IP instance là lỗi thật, ghi đủ.
- Đo sự cố thì phải làm nóng JVM trước và cho lịch sự cố chạy độc lập với hệ thống (đừng chờ instance sống lại rồi mới gây lỗi tiếp), nếu không hai bản không so được với nhau.
- Script đọc HTTP tới khi đứt (SSE) phải gửi `Connection: close`: không thì một câu trả lời lỗi làm nó ngồi chờ 75 giây (`keepalive_timeout` của nginx).
- `scripts/bench_fsync.py` chạy tới khi bị dừng: dùng `timeout 15 python3 scripts/bench_fsync.py`. `bench_fsync.py wait` đợi ổ khoẻ rồi tự thoát.
- Docker cấp lại IP vừa trả: container thay thế nhận đúng IP cũ thì kết nối cũ bị từ chối ngay, không mô phỏng được "máy biến mất".
- Đừng stub `@MockitoSpyBean` khi job nền có thể gọi cùng bean lúc đang stub: stub rơi nhầm vào lời gọi của job. Gây lỗi bằng trigger trong DB (xem `PostgresShowChangeTests.broken`).
- Cột mới gửi qua Debezium: message cũ trong Kafka không có nó, nên field ở `dashboard/internal/Rows` phải nhận null (kiểu `Long`, không phải `long`).
- Test Kafka Streams phải có `state-dir` riêng: mặc định là `/tmp/kafka-streams`, giữ bảng của lần chạy trước.
- Vòng lặp nền viết `while (thread != null)` với `thread = ...start()`: luồng có thể chạy trước phép gán và thoát ngay. Dùng cờ riêng, đặt trước khi chạy.
- Image nginx chỉ điền file template khi lệnh chạy là `nginx`; `localhost` trong container là IPv6 còn nginx chỉ nghe IPv4: healthcheck dùng `127.0.0.1`.
- `now()` trong Postgres đứng yên suốt transaction: đo thời gian một câu SQL thì dùng `pg_stat_statements`.
- Postgres cùng máy thì một lượt gửi-nhận gần như miễn phí, nên benchmark che mất chi phí mạng. Thay đổi số lượt gửi tới DB thì đo thêm với `DB_RTT_MS=1`.
- Trong một transaction, `pg_stat_activity` đứng yên từ lần đọc đầu: test chờ "ai đang bị khoá" thì hỏi `pg_locks`.
- `INSERT` trùng khoá chính cũng chờ khoá: dòng cũ đang bị transaction khác sửa thì nó đợi, nên vẫn tính vào thứ tự khoá.
- Kiểm tra invariant (`/api/admin/invariants/{perfId}`, `scripts/check-invariants.sql`) sau mọi load test; số hold
  không vượt số vé chưa chắc đã đúng (v0 làm kho "phình").
