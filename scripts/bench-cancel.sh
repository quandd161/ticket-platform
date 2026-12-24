#!/usr/bin/env bash
# Huỷ, dời suất diễn và trả vé (ADR-0026). Các phần chạy lần lượt trên cùng một DB, cuối cùng mới kiểm tra tiền và vé của mọi suất diễn (~15 phút, PART để chọn phần):
#   sale    suất diễn B bán đều RATE đơn/s; so lúc yên với lúc suất diễn A (ORDERS đơn, 2 vé mỗi đơn) bị huỷ. ROUNDS lượt, đổi thứ tự
#   crash   giết app hai lần giữa lúc hoàn tiền
#   rush    dời suất diễn, rồi RUSH người trả vé cùng lúc
# Cổng giả lập nằm chung app và chung database, nên chi phí đo được gồm cả phần của cổng. Có thêm HISTORY đơn cũ, vì job quét cả bảng orders.
# Kết quả: docs/benchmarks/raw/<BATCH>/. Dùng DB riêng bench_app và Redis DB 14, xoá khi xong. Dừng app và các service tách nếu đang chạy.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080}
PART=${PART:-"sale rush crash"}
ORDERS=${ORDERS:-50000}
HISTORY=${HISTORY:-500000}
RATE=${RATE:-60}
RUSH=${RUSH:-10000}
ROUNDS=${ROUNDS:-3}
SECS=${SECS:-30}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-cancel}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
# Những thứ ngoài phép đo mà làm số xấu đi: độ trễ fsync của ổ, và việc của người khác trên cùng máy, tức CPU của cả máy và số byte ghi đĩa, trừ phần của app và postgres (k6 nằm trong phần "khác")
written() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/io.stat | grep -o 'wbytes=[0-9]*' | cut -d= -f2 | awk '{n += $1} END {print n + 0}'; }
noise_mark() { python3 scripts/bench_fsync.py >"$OUT_DIR/.fsync" & echo $! >"$OUT_DIR/.fsync.pid"; marks; }
healthy() { # SSD phổ thông có lúc tự chậm hàng chục lần kể cả khi không tải: đợi fsync về dưới 2 ms, tối đa ~5 phút rồi đo luôn (fsyncMs trong kết quả vẫn cho thấy)
  local p; for _ in $(seq 75); do
    python3 scripts/bench_fsync.py >"$OUT_DIR/.disk" & p=$!; sleep 4; kill $p; wait $p 2>/dev/null || true
    python3 -c "import json,sys; sys.exit(json.load(open('$OUT_DIR/.disk'))['p50'] >= 2)" && return
  done; echo "ổ đĩa vẫn chậm, đo luôn: $(cat "$OUT_DIR/.disk")" >&2
}
marks() { echo "$(awk '/^cpu /{print ($2 + $3 + $4 + $7 + $8) * 10}' /proc/stat) $(cat /sys/block/{nvme*n*,sd*}/stat 2>/dev/null | awk '{n += $7} END {print n * 512}') $(cpu_ms app) $(cpu_ms postgres) $(written app) $(written postgres)"; }
noise() { kill "$(cat "$OUT_DIR/.fsync.pid")"; sleep 0.2; echo "$1 $(marks)" | awk -v fsync="$(cat "$OUT_DIR/.fsync")" '{printf "{\"fsyncMs\": %s, \"otherCpuMs\": %d, \"otherDiskMB\": %d, \"ourDiskMB\": %d}", fsync, ($7 - $1) - ($9 - $3) - ($10 - $4), (($8 - $2) - ($11 - $5) - ($12 - $6)) / 1e6, ($11 - $5 + $12 - $6) / 1e6}'; }
post() { curl -sf -H 'Content-Type: application/json' -H 'X-User-Id: 1' -d "$2" "localhost:$APP_PORT$1"; }
id() { grep -o '"id":[0-9]*' | head -1 | cut -d: -f2; }
k6run() { local script=$1; shift; docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 "$@" k6 run -q "/scripts/$script" >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }; }
clean() {
  docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1
  DB=ticketing sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb async >/dev/null
}
wait_app() { for _ in $(seq 240); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && return; sleep 0.5; done; echo "app không khởi động" >&2; exit 1; }
PERFS=()
seeded() { # $1 đơn đã phát vé; đặt PERF
  local v e; v=$(post /api/admin/venues "{\"name\":\"Cancel\",\"city\":\"HCM\",\"sections\":[{\"code\":\"GA\",\"name\":\"GA\",\"kind\":\"GA\",\"capacity\":$(($1 * 2 + 100))}]}" | id)
  e=$(post /api/admin/events '{"name":"Cancel","organizer":"bench"}' | id)
  PERF=$(post /api/admin/performances "{\"eventId\":$e,\"venueId\":$v,\"startsAt\":\"$(date -u -d '+7 day' +%FT%TZ)\",\"priceZones\":[{\"code\":\"GA\",\"name\":\"GA\",\"price\":1500000,\"sectionCodes\":[\"GA\"]}]}" | id)
  post "/api/admin/performances/$PERF/sale-phases" "{\"startsAt\":\"$(date -u -d '-1 min' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"perUserLimit\":4}" >/dev/null
  sql -v perf="$PERF" -v orders="$1" -f - < scripts/seed-issued-orders.sql
  PERFS+=("$PERF")
}
cancel() { curl -s -o /dev/null -w '%{time_total}' -H 'Content-Type: application/json' -H 'X-User-Id: 1' -d '{"reason":"Bão"}' "localhost:$APP_PORT/api/admin/performances/$PERF/cancel"; }
until_true() { local n=0; while [ "$(sql -c "$1")" != t ]; do n=$((n + 1)); [ $n -lt 900 ] || { echo "chờ quá lâu: $1" >&2; exit 1; }; sleep 0.25; done; }
timeline() { # mốc thời gian của lần huỷ suất diễn PERF, tính từ lúc bấm, đọc từ chính các dòng DB
  sql -c "with c as (select created_at as t from performance_change where performance_id = $PERF),
               o as (select id, updated_at from orders where performance_id = $PERF),
               r as (select r.* from refund r join payment p on p.id = r.payment_id join o on o.id = p.order_id)
          select json_build_object('orders', (select count(*) from o), 'refunds', (select count(*) from r),
            'ticketsDeadSeconds', round(extract(epoch from (select max(updated_at) from o) - (select t from c))::numeric, 2),
            'firstMoneySeconds', round(extract(epoch from (select min(done_at) from r) - (select t from c))::numeric, 2),
            'halfMoneySeconds', round(extract(epoch from (select percentile_disc(0.5) within group (order by done_at) from r) - (select t from c))::numeric, 2),
            'allMoneySeconds', round(extract(epoch from (select max(done_at) from r) - (select t from c))::numeric, 2))"
}
ALL_SENT="select not exists (select 1 from orders where performance_id = :P and status = 'TICKET_ISSUED') and not exists (select 1 from refund where status = 'PENDING') and exists (select 1 from refund)"

sale() { # $1 = quiet|cancel, $2 = tên file
  local app0 pg0 pressed=null waiting=""
  if [ "$1" = cancel ]; then seeded "$ORDERS"; fi
  sql -c checkpoint; healthy
  if [ "$1" = cancel ]; then (sleep 6; cancel >"$OUT_DIR/.pressed") & waiting=$!; fi
  app0=$(cpu_ms app); pg0=$(cpu_ms postgres); local mark; mark=$(noise_mark)
  k6run journey.js -e RATE="$RATE" -e SECONDS="$SECS" -e OUT="$BATCH/$2.json"
  local cpu="{\"app\": $(($(cpu_ms app) - app0)), \"postgres\": $(($(cpu_ms postgres) - pg0))}" time='null' other; other=$(noise "$mark")
  if [ -n "$waiting" ]; then wait "$waiting"; pressed=$(cat "$OUT_DIR/.pressed"); until_true "${ALL_SENT//:P/$PERF}"; time=$(timeline); fi
  python3 - "$OUT_DIR/$2.json" "$1" "$cpu" "${pressed:-null}" "$time" "$other" <<'PY'
import json, sys
f, mode, cpu, pressed, time, other = sys.argv[1:]
r = json.load(open(f)); r.update(others=json.loads(other), mode=mode, cpuMs=json.loads(cpu), cancelRequestSeconds=json.loads(pressed), timeline=json.loads(time)); json.dump(r, open(f, "w"), indent=2)
j = r["journeyMs"]
print(f"{mode:6} | bán {r['paid']} đơn, lỗi {r['failed']}, bỏ {r['dropped']} | trọn một lần mua p50/p99/max {j['med']:.0f}/{j['p(99)']:.0f}/{j['max']:.0f} ms | CPU {r['cpuMs']} | khác {r['others']} | bấm huỷ {pressed}s, {r['timeline']}", flush=True)
PY
}

crash() {
  seeded $((ORDERS / 2)); sql -c checkpoint; healthy; cancel >/dev/null
  local kills=0 at=""
  for target in orders money; do # lần đầu giữa lúc đổi trạng thái đơn, lần sau khi cổng đã nhận quá nửa số lệnh hoàn
    if [ $target = orders ]; then until_true "select count(*) > $ORDERS / 10 from orders where performance_id = $PERF and status = 'REFUNDED'"
    else until_true "select count(*) filter (where r.status = 'DONE') > count(*) / 2 and count(*) >= $ORDERS / 2 from refund r join payment p on p.id = r.payment_id join orders o on o.id = p.order_id where o.performance_id = $PERF"; fi
    docker kill ticketing-app-1 >/dev/null; kills=$((kills + 1))
    at="$at$(sql -c "select json_build_object('issued', count(*) filter (where o.status = 'TICKET_ISSUED'), 'refunded', count(*) filter (where o.status = 'REFUNDED'), 'sent', count(*) filter (where r.status = 'DONE'),
      'sentButNotRecorded', count(*) filter (where r.status = 'PENDING' and g.refund_ref is not null)) from orders o join payment p on p.order_id = o.id left join refund r on r.payment_id = p.id left join mock_gateway_refund g on g.refund_ref = r.id where o.performance_id = $PERF"),"
    docker compose --profile app start app >/dev/null 2>&1; wait_app
  done
  until_true "${ALL_SENT//:P/$PERF}"
  echo "{\"kills\": $kills, \"atEachKill\": [${at%,}], \"timeline\": $(timeline)}" | tee "$OUT_DIR/crash.json"
}

rush() {
  seeded "$RUSH"
  post "/api/admin/performances/$PERF/reschedule" "{\"reason\":\"Đổi sân\",\"startsAt\":\"$(date -u -d '+30 day' +%FT%TZ)\"}" >/dev/null
  sql -c "select id || ',' || user_id from ticket where performance_id = $PERF and serial = 1 order by random()" >"$OUT_DIR/.tickets.txt"
  sql -c checkpoint; healthy
  local app0 pg0 mark; app0=$(cpu_ms app); pg0=$(cpu_ms postgres); mark=$(noise_mark)
  k6run refund-rush.js -e TICKETS="$BATCH/.tickets.txt" -e OUT="$BATCH/rush.json"
  local other; other=$(noise "$mark")
  python3 - "$OUT_DIR/rush.json" $(($(cpu_ms app) - app0)) $(($(cpu_ms postgres) - pg0)) "$(sql -c "select json_build_object('returned', count(*), 'restocked', count(restocked_at), 'available', (select available from ga_inventory where performance_id = $PERF)) from ticket_return where performance_id = $PERF")" "$other" <<'PY'
import json, sys
f, app, pg, stock, other = sys.argv[1:]
r = json.load(open(f)); r.update(others=json.loads(other), cpuMs=dict(app=int(app), postgres=int(pg)), stock=json.loads(stock)); json.dump(r, open(f, "w"), indent=2); m = r["returnMs"]
print(f"trả {r['tickets']} vé trong {r['seconds']:.1f}s = {r['perSecond']}/s, p50/p99/max {m['med']:.0f}/{m['p(99)']:.0f}/{m['max']:.0f} ms, lỗi {r['failed']} | CPU {r['cpuMs']} | kho {stock} | khác {other}", flush=True)
PY
}

verify() { # chờ mọi thay đổi xong hẳn (settle-after 2 phút), rồi soi từng suất diễn và đối chiếu sao kê
  until_true "select not exists (select 1 from performance_change where done_at is null) and not exists (select 1 from refund where status = 'PENDING')"
  local p ok="" n
  for p in "${PERFS[@]}"; do
    n=$(sql -v perf="$p" -f - < scripts/check-invariants-payment.sql | grep -vc '^---' || true)
    ok="$ok{\"performance\": $p, \"invariants\": $(curl -s "localhost:$APP_PORT/api/admin/invariants/$p" | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin)["ok"]))'), \"paymentSqlViolations\": $n},"
  done
  local check; check=$(post /api/admin/statement-checks "{\"from\":\"$(date -u -d '-3 hour' +%FT%TZ)\",\"to\":\"$(date -u -d '+1 min' +%FT%TZ)\"}")
  echo "{\"performances\": [${ok%,}], \"statementCheck\": $check, \"refundsTwice\": $(sql -c "select count(*) from (select merchant_ref from mock_gateway_refund g join refund r on r.id = g.refund_ref where r.reason = 'performance-cancelled' group by 1 having count(*) > 1) x"),
    \"refundsMissing\": $(sql -c "select count(*) from refund r left join mock_gateway_refund g on g.refund_ref = r.id and g.amount = r.amount where g.refund_ref is null"),
    \"mailsStillQueued\": $(sql -c "select count(*) from notification where status = 'PENDING'"),
    \"scanMs\": $(sql -c "explain (analyze, format json) select id, user_id, total_amount - refunded_amount, currency from orders where performance_id = ${PERFS[0]} and status in ('PAID', 'TICKET_ISSUED') order by id limit 20000" | python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["Execution Time"])')}" | tee "$OUT_DIR/verify.json"
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app >/dev/null 2>&1
clean; DB=ticketing sql -c "create database bench_app"
HOLD_TTL=1h APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX="bench-app-$(date +%s)." docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
wait_app
sql -c "insert into orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at, paid_at)
        select id, 1, -(n % 50) - 1, gen_random_uuid(), 'TICKET_ISSUED', 3000000, id, now(), now() from (select n, uuidv7() as id from generate_series(1, $HISTORY) n) x" -c "vacuum analyze orders"
docker update --cpus 4 ticketing-app-1 >/dev/null # JVM chưa nóng: cho mượn CPU lúc warm-up
FULL=$ORDERS; ORDERS=3000; FULL_SECS=$SECS; SECS=20; for _ in 1 2; do sale cancel .warm; done >/dev/null; ORDERS=$FULL; SECS=$FULL_SECS
docker update --cpus 2 ticketing-app-1 >/dev/null
for part in $PART; do
  if [ $part != sale ]; then $part; continue; fi
  for r in $(seq "$ROUNDS"); do
    for m in $([ $((r % 2)) = 1 ] && echo "quiet cancel" || echo "cancel quiet"); do sale "$m" "sale-$m-$r"; done
  done
done
verify
clean
rm -f "$OUT_DIR"/.[a-z]*
