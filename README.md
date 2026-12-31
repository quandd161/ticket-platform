# Ticketing Platform

Dự án học system design / performance: nền tảng bán vé sự kiện có flash sale.
**Mới biết dự án? Đọc [docs/huong-dan.md](docs/huong-dan.md)**: giải thích toàn bộ hệ thống và hướng dẫn mua thử một tấm vé.
Bối cảnh, lộ trình, quyết định: [HANDOFF.md](HANDOFF.md). Thiết kế: [docs/design](docs/design). ADR: [docs/adr](docs/adr).
Kết quả đo: [docs/benchmarks](docs/benchmarks).

## Chạy nhanh

Yêu cầu: Docker (Compose v2+) và một JDK bất kỳ để chạy Gradle (Gradle tự tải JDK 25 nếu máy chưa có).

```bash
cp .env.example .env                       # lần đầu trên mỗi máy: chỉnh cổng nếu bị chiếm, đặt MACHINE_LABEL
docker compose up -d                       # Postgres, Redis, Redpanda, Prometheus, Grafana
./gradlew bootRun                          # app trên host, cổng 8080 (Postgres ở localhost:55432)
# hoặc chạy app trong container có giới hạn CPU/RAM (dùng khi benchmark):
./gradlew bootJar && docker compose --profile app up -d --build app

# hoặc chạy tách thành core + inventory + queue sau gateway (dừng app ở trên trước, vì dùng chung cổng 8080):
./gradlew bootJar && docker compose --profile split up -d --build

# dashboard cho ban tổ chức (ADR-0020), chạy cạnh app: http://localhost:58081/dashboard
./gradlew bootJar && scripts/dashboard.sh up         # tắt bằng `scripts/dashboard.sh down`, đừng chỉ stop container

# hai vùng trên một máy (ADR-0024), stack riêng, cửa vào ở cổng 58101 (vn) và 58102 (eu):
./gradlew bootJar && scripts/region.sh up            # xem các lệnh khác (cắt mạng, chuyển vùng) bằng cách gọi không tham số; tắt bằng `down`

./gradlew test                             # unit + integration (Testcontainers) + kiểm tra ranh giới module
```

Cổng mặc định dưới đây; đổi trong `.env` (`APP_PORT`, `POSTGRES_PORT`, ...).

| Dịch vụ | Địa chỉ |
|---|---|
| App | http://localhost:8080: trang mua vé (dữ liệu mẫu: `scripts/demo-data.py`; thử API bằng [http/holds.http](http/holds.http)) |
| Grafana | http://localhost:53000 → dashboard "Ticketing — Overview" |
| Prometheus | http://localhost:59090 |
| Postgres | `localhost:55432`, db/user/pass `ticketing` |
| Redis | `localhost:56379` |
| Redpanda (Kafka API) | `localhost:59092` |
| Dashboard ban tổ chức | http://localhost:58081/dashboard (sau `scripts/dashboard.sh up`) |
| Kafka Connect (Debezium) | http://localhost:58083 |
| Jaeger | http://localhost:56686 (sau `docker compose --profile tracing up -d jaeger`, app chạy với `TRACING_ENABLED=true`) |

## Load test

```bash
docker compose --profile loadtest run --rm -e BASE_URL=http://app:8080 \
  -e TICKETS=1000 -e REQUESTS=5000 -e VUS=200 k6 run -o experimental-prometheus-rw /scripts/oversell-ga.js
```

Kết quả JSON ghi vào `docs/benchmarks/raw/`. So sánh các chiến lược trừ kho (khởi động lại app, warm-up, 3 lần đo,
thu thêm invariant / pg_stat_statements / Prometheus):

```bash
TICKETS=60000 REQUESTS=50000 scripts/bench-ga.sh     # STRATEGIES="V1_SELECT_FOR_UPDATE V2_CONDITIONAL_UPDATE" để chọn
```

Vé có ghế, kịch bản "10.000 người tranh 200 ghế" (~10 phút):

```bash
scripts/bench-seats.sh     # CONFIGS="CONDITIONAL_UPDATE:true:best" để chọn <chiến lược>:<precheck>:<pick|best>
```

Phòng chờ và bốc thăm với 500.000 người (~4 phút): `scripts/bench-waiting-room.sh`.

Sau khi bán: phát vé, giờ mở cổng, gửi thư, voucher nóng (~6 phút): `scripts/bench-after-sale.sh` (`PART=gate` để chạy một phần).

Chợ bán lại vé (ADR-0022): nhiều người tranh vé rẻ nhất, tranh một vé, mua trọn vẹn (~4 phút): `scripts/bench-resale.sh`.

Đối chiếu với sao kê của cổng thanh toán (ADR-0025): `scripts/bench-statement.sh` (`PART=scale` ~2 phút; `PART=sale` ~3 phút).

Huỷ, dời suất diễn và trả vé (ADR-0026): 50.000 đơn trong lúc suất khác đang bán, giết app giữa lúc hoàn tiền, 10.000 người trả vé cùng lúc: `scripts/bench-cancel.sh`.

Giá động (ADR-0023): `scripts/bench-pricing.sh` (`PART=cost` ~5 phút; `PART=market` ~33 phút, bán đúng nhịp thật với người mua giả định).

HTTPS để điện thoại vào được (ADR-0035): `scripts/https.sh up`, các bước ở [hướng dẫn](docs/huong-dan.md#https).

Tách service (ADR-0016): so với monolith và thử giết service, `scripts/bench-split.sh` (~30 phút; `PART=load` hoặc `PART=chaos` để chạy một phần).

Dashboard qua CDC so với hỏi thẳng DB (~8 phút): `scripts/bench-dashboard.sh`. Chi phí CPU, RAM mỗi đơn và lúc không có khách (~9 phút): `scripts/bench-cost.sh`.

Nhiều vùng (ADR-0024): khách ở xa chờ bao lâu, cái giá của việc chờ vùng kia, mất cả một vùng giữa lúc bán: `scripts/bench-regions.sh`
(`PART=latency`, `hot` hoặc `outage`; ~2 phút mỗi kịch bản mất vùng).

Chaos test (ADR-0021): giết từng thứ giữa lúc đang bán rồi đối chiếu vé, đơn, tiền. Stack riêng, không đụng dữ liệu đang có (~80 giây mỗi kịch bản):

```bash
scripts/chaos.sh                                  # tất cả
SCENARIOS="v3:redis-failover" scripts/chaos.sh    # một kịch bản; danh sách ở đầu file
```

Redis chỉ dùng nửa RAM của container, đầy thì từ chối hold mới (ADR-0027). Đổi mức RAM bằng `REDIS_MEMORY`; đo lại mức một nửa: `scripts/bench-redis-headroom.sh`.
Sắp đầy thì có thư báo (Mailpit, http://localhost:58025) và cảnh báo ở dashboard Grafana, kèm lệnh nới RAM ngay lúc đang bán (`scripts/bench-redis-alert.sh` đo nó đến sớm bao nhiêu).

Service, Postgres, Redpanda, Prometheus hay Alertmanager chết cũng có thư (ADR-0030). Thử giết từng thứ ở stack riêng: `scripts/check-alerts.sh` (~11 phút).

Chiến lược app dùng: `ticketing.inventory.ga-strategy` (`GA_STRATEGY=... docker compose --profile app up -d app`). Kiểm tra invariant bằng SQL:

```bash
cat scripts/check-invariants.sql scripts/check-invariants-payment.sql \
  | docker compose exec -T postgres psql -U ticketing -d ticketing -v perf=<performanceId> -f -
```

## Cấu trúc

```
src/main/java/com/ticketing/
  shared/      ID (UUIDv7), lỗi nghiệp vụ → problem+json, Clock
  catalog/     venue, section, seat, event, performance, khu giá và lịch sử giá
  identity/    tài khoản, JWT, quyền của từng ban tổ chức, rate limit
  campaign/    đợt bán, giới hạn vé, presale, bốc thăm Verified Fan
  waitingroom/ phòng chờ trước khi mua
  inventory/   kho ghế / vé đứng, hold, sweeper, giới hạn vé mỗi user, chiến lược trừ kho (v0 → v3)
  order/       đơn hàng
  payment/     thanh toán, webhook, hoàn tiền, cổng giả lập
  pricing/     giá động: đổi giá theo tốc độ bán, trong khoảng ban tổ chức đặt
  promotion/   voucher số lượng có hạn
  ticketing/   vé QR có chữ ký, soát vé (kể cả máy quét mất mạng)
  resale/      chợ bán lại vé có trần giá: tin đăng, đổi chủ vé, trả tiền người bán
  transfer/    tặng vé cho người khác
  changes/     huỷ và dời suất diễn, trả vé, hoàn tiền
  notification/ hàng đợi email, nhắc giờ mở bán, báo có vé trả lại, hộp thư giả lập
  audit/       kiểm tra invariant
  dashboard/   số liệu bán vé cho ban tổ chức: đọc thay đổi từ Kafka, cộng dồn bằng Kafka Streams
  region/      nhiều vùng: app là chủ hay bản sao, chờ vùng kia có dữ liệu, gọi sang cụm khác
  remote/      nối các service khi chạy tách: HTTP nội bộ, outbox, saga qua Kafka
src/main/resources/static/   trang mua vé (/), trang ban tổ chức (/admin.html) và trang soát vé (/gate.html, chạy được khi mất mạng): HTML, CSS, JS thuần, không có bước build
src/main/resources/db/   Flyway: migration, core, inventory; baseline = schema ban đầu của từng service
k6/            kịch bản load test
infra/         cấu hình Postgres, Prometheus, Alertmanager, watchdog, Grafana, gateway nginx, Debezium, chaos test, nhiều vùng
scripts/       SQL kiểm tra invariant
```

## Làm việc trên nhiều máy / nhiều session

- Repo là nguồn ngữ cảnh duy nhất: [CLAUDE.md](CLAUDE.md) (Claude Code tự nạp) + [HANDOFF.md](HANDOFF.md) §10 (tiến độ).
- Đầu phiên `git pull`; cuối phiên cập nhật HANDOFF §10, commit, push. Hai máy làm song song → mỗi máy một nhánh.
- `.env` là cấu hình riêng từng máy, không commit. Dữ liệu Postgres là dữ liệu dùng một lần: Flyway dựng lại schema,
  load test tự tạo dữ liệu.
- Kết quả benchmark ghi kèm `machine.json`; không so số giữa các máy khác nhau.
