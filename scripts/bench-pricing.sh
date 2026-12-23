#!/usr/bin/env bash
# Giá động (ADR-0023). PART=cost (~5 phút): checkout và xem giá, giá đứng yên so với đổi mỗi giây; tìm nhu cầu trong bảng đơn lớn.
# PART=market (~33 phút, chạy đúng nhịp thật): ba mức cầu giả định × giá cố định / giá động. Mặc định chạy cả hai.
# Kết quả: docs/benchmarks/raw/<BATCH>/. Dùng DB riêng bench_app và Redis DB 14, xoá khi xong. Dừng app và các service tách nếu đang chạy.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080}
PART=${PART:-all}
ROUNDS=${ROUNDS:-3}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-pricing}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
post() { curl -sf -H 'Content-Type: application/json' -d "$2" "localhost:$APP_PORT$1"; }
id() { grep -o '"id":[0-9]*' | head -1 | cut -d: -f2; }
k6() { docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 "$@" >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }; }
clean() {
  docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1
  DB=ticketing sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb async >/dev/null
}
performance() { # suất diễn mới 60.000 vé; $1=1: đã có 10.000 lần đổi giá trong quá khứ
  local v e; v=$(post /api/admin/venues '{"name":"Pricing","city":"HCM","sections":[{"code":"GA","name":"GA","kind":"GA","capacity":60000}]}' | id)
  e=$(post /api/admin/events '{"name":"Pricing","organizer":"bench"}' | id)
  PERF=$(post /api/admin/performances "{\"eventId\":$e,\"venueId\":$v,\"startsAt\":\"$(date -u -d '+7 day' +%FT%TZ)\",\"priceZones\":[{\"code\":\"GA\",\"name\":\"GA\",\"price\":1500000,\"sectionCodes\":[\"GA\"]}]}" | id)
  post "/api/admin/performances/$PERF/sale-phases" "{\"startsAt\":\"$(date -u -d '-1 min' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"perUserLimit\":4}" >/dev/null
  GA=$(sql -c "select id from ga_inventory where performance_id = $PERF"); ZONE=$(sql -c "select id from price_zone where performance_id = $PERF")
  [ "$1" = 0 ] || sql -c "insert into price_change (price_zone_id, effective_at, price, reason)
      select $ZONE, now() - n * interval '1 minute', 1000000 + (n % 100) * 10000, 'seed' from generate_series(1, 10000) n"
}
run() { # $1 = buy|prices, $2 = 0|1 có đổi giá, $3 = tên file
  performance "$2"
  local app0 pg0; sql -c "select pg_stat_statements_reset()" >/dev/null; app0=$(cpu_ms app); pg0=$(cpu_ms postgres)
  k6 -e MODE="$1" -e CHANGES="$2" -e PERF="$PERF" -e GA="$GA" -e ZONE="$ZONE" -e RUN="$PERF" -e SECONDS="${SECS:-20}" -e OUT="$BATCH/$3.json" k6 run -q /scripts/pricing.js
  local cpu="{\"app\": $(($(cpu_ms app) - app0)), \"postgres\": $(($(cpu_ms postgres) - pg0))}"
  local top; top=$(sql -c "select coalesce(json_agg(x), '[]') from (select left(regexp_replace(query, '\s+', ' ', 'g'), 110) as query, calls, round(total_exec_time)::int as ms,
      round(mean_exec_time::numeric, 3) as mean_ms, round((shared_blks_hit + shared_blks_read)::numeric / calls, 1) as blocks_per_call
      from pg_stat_statements where dbid = (select oid from pg_database where datname = 'bench_app') and query ~ 'price|order_item|orders' order by total_exec_time desc limit 12) x")
  python3 - "$OUT_DIR/$3.json" "$cpu" "$top" "$(curl -s "localhost:$APP_PORT/api/admin/invariants/$PERF")" "${SECS:-20}" <<'PY'
import json, sys
f, cpu, top, inv, secs = sys.argv[1:]
r = json.load(open(f)); inv = json.loads(inv)
r.update(cpuMs=json.loads(cpu), seconds=int(secs), perSecond=round(r["done"] / int(secs)), invariantsOk=inv["ok"], priceMismatches=inv["priceMismatches"], topStatements=json.loads(top))
json.dump(r, open(f, "w"), indent=2, ensure_ascii=False)
t = r.get("checkoutMs") or r["pricesMs"]
print(f"{r['mode']:6} đổi giá {r['priceChanges']:3} | {r['perSecond']:6}/s | p50/p99 {t['med']:.1f}/{t['p(99)']:.1f} ms | lỗi {r['failed']} | CPU ms/1.000 lượt: app {cpu and r['cpuMs']['app']/r['done']*1000:.0f}, "
      f"postgres {r['cpuMs']['postgres']/r['done']*1000:.0f} | invariant {r['invariantsOk']}", flush=True)
PY
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app >/dev/null 2>&1
clean; DB=ticketing sql -c "create database bench_app"; sql -c "create extension if not exists pg_stat_statements"
HOLD_TTL=1h APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX="bench-app-$(date +%s)." docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
for _ in $(seq 60); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && break; sleep 1; done

if [ "$PART" != market ]; then
  # JVM chưa nóng thì chậm nhiều lần: cho mượn CPU lúc warm-up
  docker update --cpus 4 ticketing-app-1 >/dev/null
  for m in buy prices buy; do run $m 1 .warm; done >/dev/null
  docker update --cpus 2 ticketing-app-1 >/dev/null
  for m in buy prices; do
    for r in $(seq "$ROUNDS"); do
      for c in $([ $((r % 2)) = 1 ] && echo "0 1" || echo "1 0"); do run $m $c "$m-$([ "$c" = 1 ] && echo changing || echo fixed)-$r"; done
    done
  done
  # Đếm nhu cầu của một suất diễn 20.000 đơn, trong bảng 1 triệu đơn của 50 suất diễn khác nhau
  sql -c "create table lab_orders (like orders including all)" -c "create table lab_item (like order_item including all)" \
      -c "insert into lab_orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at)
          select gen_random_uuid(), n, n % 50, gen_random_uuid(), 'TICKET_ISSUED', 1500000, n::text, now() from generate_series(1, 1000000) n" \
      -c "insert into lab_item (order_id, ga_inventory_id, price_zone_id, unit_price, quantity) select id, 1, performance_id, 1500000, 1 from lab_orders" \
      -c "vacuum analyze lab_orders" -c "vacuum analyze lab_item"
  demand="explain (analyze, buffers) select i.price_zone_id, sum(i.quantity) from lab_orders o join lab_item i on i.order_id = o.id
          where o.performance_id = 7 and o.status not in ('EXPIRED', 'CANCELLED', 'REFUNDED') group by 1"
  { for _ in 1 2 3; do sql -c "$demand"; done; echo "=== có index (performance_id)"; sql -c "create index on lab_orders (performance_id)" -c "analyze lab_orders"
    for _ in 1 2 3; do sql -c "$demand"; done; } > "$OUT_DIR/demand-plan.txt"
  grep -E "Execution Time|===" "$OUT_DIR/demand-plan.txt"
  sql -c "drop table lab_orders, lab_item"
fi

if [ "$PART" != cost ]; then
  k6 -e MODE=market -e RUN=market -e DURATION="${DURATION:-1800}" -e INTERVAL="${INTERVAL:-60}" -e OUT="$BATCH/market.json" k6 run -q /scripts/pricing.js
  for perf in $(python3 -c "import json; print(*[m['performanceId'] for m in json.load(open('$OUT_DIR/market.json'))['markets'].values()])"); do
    curl -s "localhost:$APP_PORT/api/admin/invariants/$perf"; echo
  done > "$OUT_DIR/market-invariants.jsonl"
  # k6 đặt giờ mở bán lùi 60 giây so với lúc bắt đầu
  sql -c "create view opened as select performance_id, starts_at + interval '60 seconds' as opened from sale_phase"
  sql -c "copy (select o.performance_id, price_zone_id, round(extract(epoch from o.held_at - s.opened))::int as second, i.unit_price
                from orders o join order_item i on i.order_id = o.id join opened s on s.performance_id = o.performance_id order by o.held_at) to stdout csv header" > "$OUT_DIR/market-orders.csv"
  sql -c "copy (select z.performance_id, round(extract(epoch from c.effective_at - s.opened))::int as second, c.price, c.reason
                from price_change c join price_zone z on z.id = c.price_zone_id join opened s on s.performance_id = z.performance_id where c.reason <> 'seed' and c.reason <> 'manual'
                order by c.effective_at) to stdout csv header" > "$OUT_DIR/market-prices.csv"
  python3 - "$OUT_DIR" <<'PY'
import csv, json, sys
d = sys.argv[1]; r = json.load(open(d + "/market.json")); orders = list(csv.DictReader(open(d + "/market-orders.csv"))); prices = list(csv.DictReader(open(d + "/market-prices.csv")))
invs = {str(i["performanceId"]): i for i in map(json.loads, open(d + "/market-invariants.jsonl"))}
rows = []
for name, m in r["markets"].items():
    p = str(m["performanceId"]); o = [x for x in orders if x["performance_id"] == p]; c = [int(x["price"]) for x in prices if x["performance_id"] == p]
    rows.append(dict(market=name, sold=len(o), revenue=sum(int(x["unit_price"]) for x in o), last_sale_second=int(o[-1]["second"]), changes=len(c),
                     min_price=min(c + [1500000]), max_price=max(c + [1500000]), invariantsOk=invs[p]["ok"], priceMismatches=invs[p]["priceMismatches"]))
    print(rows[-1])
r["results"] = rows; json.dump(r, open(d + "/market.json", "w"), indent=2, ensure_ascii=False)
print({k: r[k] for k in ("done", "failed", "dropped", "paidMore", "paidLess", "moreAtHold", "moreAtCheckout")})
PY
fi
clean
rm -f "$OUT_DIR"/.k6.log "$OUT_DIR"/.warm.json
