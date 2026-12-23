#!/usr/bin/env bash
# Chợ bán lại (ADR-0022): 4.000 vé được đăng bán, 4.000 người mua, ba cách chọn vé; 4.000 người tranh một vé; và mua trọn vẹn tới lúc có vé mới.
# ~4 phút. Kết quả: docs/benchmarks/raw/<BATCH>/. Dùng DB riêng bench_app và Redis DB 14, xoá khi xong. Dừng app và các service tách nếu đang chạy.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080}
LISTINGS=${LISTINGS:-4000}
ROUNDS=${ROUNDS:-3}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-resale}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
post() { curl -sf -H 'Content-Type: application/json' -d "$2" "localhost:$APP_PORT$1"; }
id() { grep -o '"id":[0-9]*' | head -1 | cut -d: -f2; }
clean() {
  docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1
  DB=ticketing sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb async >/dev/null
}
relist() { # mọi vé về lại người bán đầu tiên, mọi tin đang mở, chưa ai mua gì
  sql -c "truncate resale_payout, resale_order, resale_quota, resale_listing;
          delete from payment where kind = 'RESALE'; delete from ticket where replaces is not null;
          update ticket set status = 'ISSUED' where status = 'REISSUED';
          insert into resale_listing (id, ticket_id, seller_id, performance_id, price_zone_id, price, currency, closes_at)
          select gen_random_uuid(), id, user_id, performance_id, price_zone_id, 1000000 + 10 * (row_number() over (order by random())), 'VND', now() + interval '1 day' from ticket;"
  # Không analyze các bảng vừa làm trống: Postgres sẽ tin là chúng rỗng và app giữ kế hoạch quét cả bảng suốt lượt đo
  sql -c "vacuum analyze resale_listing" -c "vacuum analyze ticket" -c checkpoint
}
run() { # $1 = chế độ, $2 = tên file
  relist
  local app0 pg0 listing; listing=$(sql -c "select id from resale_listing limit 1")
  sql -c "select pg_stat_statements_reset()" >/dev/null; app0=$(cpu_ms app); pg0=$(cpu_ms postgres)
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e MODE="$1" -e PERF="$PERF" -e ZONE="$ZONE" -e LISTING="$listing" \
    -e RUN="$2" -e BUYERS="${3:-$LISTINGS}" -e OUT="$BATCH/$2.json" k6 run -q /scripts/resale.js >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
  local cpu="{\"app\": $(($(cpu_ms app) - app0)), \"postgres\": $(($(cpu_ms postgres) - pg0))}"
  local top; top=$(sql -c "select coalesce(json_agg(x), '[]') from (select left(regexp_replace(query, '\s+', ' ', 'g'), 110) as query, calls, round(total_exec_time)::int as ms,
      round((shared_blks_hit + shared_blks_read)::numeric / calls, 1) as blocks_per_call, round(rows::numeric / calls, 2) as rows_per_call
      from pg_stat_statements where dbid = (select oid from pg_database where datname = 'bench_app') order by total_exec_time desc limit 12) x")
  for _ in $(seq 20); do curl -s "localhost:$APP_PORT/api/admin/invariants/$PERF" > "$OUT_DIR/.inv.json"; grep -q '"ok":true' "$OUT_DIR/.inv.json" && break; sleep 0.5; done
  python3 - "$OUT_DIR/$2.json" "$cpu" "$OUT_DIR/.inv.json" "$(sql -c "select count(*) from resale_order where status <> 'CANCELLED'")" "$top" <<'PY'
import json, sys
f, cpu, inv, orders, top = sys.argv[1:]
r = json.load(open(f)); r["cpuMs"] = json.loads(cpu); inv = json.load(open(inv))
r["invariantsOk"], r["resaleMismatches"], r["ordersInDb"] = inv["ok"], inv["resaleMismatches"], int(orders)
r["topStatements"] = json.loads(top)
json.dump(r, open(f, "w"), indent=2, ensure_ascii=False)
d = r["doneMs"]; a = r["attempts"] or {"avg": 0, "max": 0}
print(f"{r['mode']:9} {r['got']:6} vé {r['seconds']:6.1f}s {r['perSecond']:5}/s | xong p50/p99 {d['med']:.0f}/{d['p(99)']:.0f} ms | số lần thử tb/max {a['avg']:.1f}/{a['max']:.0f}"
      f" | hụt {r['lost']} bỏ cuộc {r['gaveUp']} lỗi {r['failed']} | CPU ms {r['cpuMs']} | đơn trong DB {r['ordersInDb']} invariant {r['invariantsOk']}", flush=True)
PY
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app >/dev/null 2>&1
clean; DB=ticketing sql -c "create database bench_app"; sql -c "create extension if not exists pg_stat_statements"
HOLD_TTL=1h APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX="bench-app-$(date +%s)." NOTIFICATION_RATE=2000 \
  docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
for _ in $(seq 60); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && break; sleep 1; done

venue=$(post /api/admin/venues "{\"name\":\"Resale\",\"city\":\"HCM\",\"sections\":[{\"code\":\"GA\",\"name\":\"GA\",\"kind\":\"GA\",\"capacity\":$LISTINGS}]}" | id)
event=$(post /api/admin/events '{"name":"Resale","organizer":"bench"}' | id)
PERF=$(post /api/admin/performances "{\"eventId\":$event,\"venueId\":$venue,\"startsAt\":\"$(date -u -d '+7 day' +%FT%TZ)\",\"priceZones\":[{\"code\":\"GA\",\"name\":\"GA\",\"price\":1500000,\"sectionCodes\":[\"GA\"]}]}" | id)
post "/api/admin/performances/$PERF/sale-phases" "{\"startsAt\":\"$(date -u -d '-1 min' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"perUserLimit\":4}" >/dev/null
sql -v perf="$PERF" -v orders=$((LISTINGS / 4)) -f - < scripts/seed-paid-orders.sql
while [ "$(sql -c "select exists (select 1 from orders where status = 'PAID') or exists (select 1 from notification where status = 'PENDING')")" = t ]; do sleep 0.5; done
ZONE=$(sql -c "select id from price_zone where performance_id = $PERF")

# JVM chưa nóng thì chậm nhiều lần: cho mượn CPU lúc warm-up
docker update --cpus 4 ticketing-app-1 >/dev/null
for mode in cheapest first random buy cheapest first; do run $mode .warm; done >/dev/null
docker update --cpus 2 ticketing-app-1 >/dev/null
for r in $(seq "$ROUNDS"); do
  for mode in $([ $((r % 2)) = 1 ] && echo "first random cheapest" || echo "cheapest random first"); do run $mode "$mode-$r"; done
done
run one one
run buy buy
clean
rm -f "$OUT_DIR"/.k6.log "$OUT_DIR"/.inv.json "$OUT_DIR"/.warm.json
