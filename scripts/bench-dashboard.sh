#!/usr/bin/env bash
# P7: dashboard qua CDC (ADR-0020) so với hỏi thẳng DB bán hàng. Kết quả: docs/benchmarks/raw/<BATCH>/ (~9 phút)
#   alone  chỉ bán vé (giữ vé + checkout, v2b)
#   sql    thêm VIEWERS người xem, mỗi giây một câu SQL cộng lại từ đầu
#   cdc    thêm Debezium + Kafka Streams, và VIEWERS người xem hỏi service dashboard
# Rồi đo độ trễ từ lúc commit tới lúc dashboard thấy, tốc độ chạy bù, và giết Debezium + dashboard giữa lúc đơn đổi trạng thái. Dùng DB riêng bench_app, xoá khi xong.
# ROUNDS=0: chỉ chạy phần sau (độ trễ, chạy bù, giết tiến trình)
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080}
SOLD=${SOLD:-200000} VIEWERS=${VIEWERS:-10} ROUNDS=${ROUNDS:-3} SECONDS_=${MEASURE_SECONDS:-15}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-dashboard}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
DASH="localhost:${DASHBOARD_PORT:-58081}/api/admin/dashboard/performances"
CONNECTOR="localhost:${CONNECT_PORT:-58083}/connectors/dashboard_bench_app"
export DASHBOARD_TOPIC_PREFIX=bench-app.

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
k6run() { local script=$1; shift; docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 "$@" k6 run -q "/scripts/$script" >"$OUT_DIR/.k6-$script.log" 2>&1 || { tail -20 "$OUT_DIR/.k6-$script.log" >&2; exit 1; }; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
rss_mb() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/memory.stat | awk '/^anon / {print int($2 / 1048576)}'; }
clean() {
  scripts/dashboard.sh down bench_app >/dev/null 2>&1 || true
  docker compose --profile app stop app >/dev/null 2>&1
  DB=ticketing sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb async >/dev/null
}
seen() { curl -s "$DASH/$1" | python3 -c "import json,sys; print(json.load(sys.stdin).get('summary', {}).get('$2', 0))"; }
wal_fsync() { sql -F " " -c "select coalesce(sum(fsyncs), 0), coalesce(round(sum(fsync_time)::numeric), 0) from pg_stat_io where object = 'wal'"; }   # số lần, tổng ms
caught_up() { # slot đã đọc hết WAL hiện có và dashboard thấy đủ vé
  local lsn; lsn=$(sql -c "select pg_current_wal_lsn()")
  for _ in $(seq 600); do [ "$(sql -c "select confirmed_flush_lsn >= '$lsn' from pg_replication_slots where slot_name = 'dashboard_bench_app'")" = t ] && return; sleep 0.2; done; echo "CDC không đuổi kịp" >&2; exit 1
}
trap clean EXIT

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
clean; DB=ticketing sql -c "create database bench_app" -c "alter database bench_app set track_wal_io_timing = on"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app --profile dashboard build -q app dashboard >/dev/null 2>&1
HOLD_TTL=1h APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX=bench-app. docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
for _ in $(seq 60); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && break; sleep 1; done

# Một tour đã bán SOLD vé, mỗi đơn một vé, rải trong 5 giờ. QR giả: chỉ để có đúng số dòng và kích thước.
sql -v n="$SOLD" <<'Q'
insert into venue (name, city) values ('Bench', 'HCM');
insert into event (name, organizer) values ('Bench', 'bench');
insert into performance (event_id, venue_id, starts_at) values (1, 1, now() + interval '1 day');
insert into price_zone (performance_id, code, name, price) select 1, 'Z' || z, 'Zone ' || z, 1000000 * z from generate_series(1, 5) z;
insert into orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at, paid_at)
  select gen_random_uuid(), 700000000 + n, 1, gen_random_uuid(), 'TICKET_ISSUED', 1000000, n, now(), now() - random() * interval '5 hours' from generate_series(1, :n) n;
insert into ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, qr)
  select gen_random_uuid(), id, row_number() over (), 1, user_id, 1, 1 + user_id % 5, repeat('x', 146) from orders;
vacuum analyze;
Q
t0=$(date +%s%3N); scripts/dashboard.sh up bench_app >"$OUT_DIR/.up.log" 2>&1 || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }; up_ms=$(($(date +%s%3N) - t0))
for i in $(seq 400); do
  [ "$(seen 1 ticketsIssued)" = "$SOLD" ] && [ "$(seen 1 orders)" = "$SOLD" ] && break
  [ "$i" -lt 400 ] || { echo "dashboard không nạp đủ: $(seen 1 orders) đơn, $(seen 1 ticketsIssued) vé" >&2; exit 1; }; sleep 0.3
done
echo "chụp $((SOLD * 2)) dòng lần đầu: $(($(date +%s%3N) - t0)) ms, gồm $up_ms ms khởi động"
echo "{\"rows\": $((SOLD * 2)), \"startMs\": $up_ms, \"totalMs\": $(($(date +%s%3N) - t0)), \"dashboardRssMb\": $(rss_mb dashboard), \"connectRssMb\": $(rss_mb connect)}" | tee "$OUT_DIR/snapshot.json"

docker update --cpus 4 ticketing-app-1 >/dev/null   # JVM ít CPU biên dịch hàng phút: cho mượn lúc warm-up
for _ in 1 2; do k6run voucher.js -e MODE=none -e SECONDS=20 -e OUT="$BATCH/.warm.json"; done
docker update --cpus 2 ticketing-app-1 >/dev/null
docker compose cp scripts/sql/dashboard.sql postgres:/tmp/dashboard.sql >/dev/null 2>&1

measure() { # $1 = kiểu, $2 = vòng
  local name="$1-$2" s fsync0 fsync1; declare -A before
  if [ "$1" = cdc ]; then curl -s -X PUT "$CONNECTOR/resume"; caught_up; else curl -s -X PUT "$CONNECTOR/pause"; sleep 2; fi
  for s in app postgres redpanda connect dashboard; do before[$s]=$(cpu_ms $s); done
  fsync0=$(wal_fsync)
  case $1 in
    sql) docker compose exec -T postgres sh -c "rm -f /tmp/pgb.*; cd /tmp; pgbench -U ticketing -d bench_app -n -f dashboard.sql -D perf=1 -c $VIEWERS -j 2 -R $VIEWERS -T $SECONDS_ -l --log-prefix=pgb >/dev/null 2>&1; cat pgb.*" > "$OUT_DIR/.pgb" & ;;
    cdc) k6run dashboard-viewers.js -e PERF=1 -e VIEWERS="$VIEWERS" -e SECONDS="$SECONDS_" -e OUT="$BATCH/.viewers.json" & ;;
  esac
  k6run voucher.js -e MODE=none -e SECONDS="$SECONDS_" -e OUT="$BATCH/$name.json"; wait
  fsync1=$(wal_fsync)
  local cpu; cpu=$(for s in app postgres redpanda connect dashboard; do echo "\"$s\": $(($(cpu_ms $s) - before[$s])),"; done)
  python3 - "$OUT_DIR" "$name" "$1" "{${cpu%,}}" $fsync0 $fsync1 <<'PY'
import json, sys
out, name, mode, cpu, *io = sys.argv[1:]
r = json.load(open(f"{out}/{name}.json")); r["dashboard"] = mode; r["cpuMs"] = json.loads(cpu)
n0, t0, n1, t1 = map(int, io); r["walFsync"] = {"count": n1 - n0, "avgMs": round((t1 - t0) / max(1, n1 - n0), 2)}
if mode == "sql":
    ms = sorted(int(l.split()[2]) / 1000 for l in open(f"{out}/.pgb") if l.strip()); n = len(ms)
    r["viewerMs"] = {"med": ms[n // 2], "p(99)": ms[min(n - 1, int(n * .99))], "max": ms[-1], "requests": n}
elif mode == "cdc":
    r["viewerMs"] = json.load(open(f"{out}/.viewers.json"))
json.dump(r, open(f"{out}/{name}.json", "w"), indent=2, ensure_ascii=False)
v = r.get("viewerMs"); c = r["checkoutMs"]
print(f"{mode:6} {r['ordersPerSecond']:5} đơn/s checkout p50/p99 {c['med']:.0f}/{c['p(99)']:.0f} ms lỗi {r['failed']} | người xem "
      + (f"p50/p99 {v['med']:.1f}/{v['p(99)']:.1f} ms ({v['requests']} lượt)" if v else "-") + f" | fsync WAL {r['walFsync']['avgMs']} ms | CPU {r['cpuMs']}", flush=True)
PY
}
for r in $(seq "$ROUNDS"); do
  for mode in $([ $((r % 2)) = 1 ] && echo "alone sql cdc" || echo "cdc sql alone"); do measure "$mode" "$r"; done
done

# Độ trễ: trả tiền một đơn, rồi hỏi liên tục tới khi thấy. Lúc rảnh, rồi lúc đang bán.
curl -s -X PUT "$CONNECTOR/resume"; caught_up
lag() { python3 - "http://$DASH/1" "$1" <<'PY'
import json, subprocess, sys, time, urllib.request
url, n = sys.argv[1], int(sys.argv[2])
p = subprocess.Popen(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "ticketing", "-d", "bench_app", "-Atq"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
orders = lambda: json.load(urllib.request.urlopen(url))["summary"]["orders"]
ms = []
for i in range(n):
    want = orders() + 1
    p.stdin.write(f"insert into orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at, paid_at) values (gen_random_uuid(), 1, 1, gen_random_uuid(), 'TICKET_ISSUED', 1, gen_random_uuid(), now(), now()); select 1;\n")
    p.stdout.readline(); t = time.monotonic()
    while orders() < want: time.sleep(0.005)
    ms.append((time.monotonic() - t) * 1000); time.sleep(0.13)
p.stdin.close(); ms.sort()
print(json.dumps({"samples": n, "p50Ms": round(ms[n // 2]), "maxMs": round(ms[-1])}))
PY
}
idle=$(lag 30); k6run voucher.js -e MODE=none -e SECONDS=25 -e OUT="$BATCH/.warm.json" & sleep 5; busy=$(lag 20); wait
# Chạy bù: tắt Debezium lúc đang bán, bật lại rồi xem bao lâu thì đuổi kịp
curl -s -X PUT "$CONNECTOR/pause"; sleep 2; lsn0=$(sql -c "select confirmed_flush_lsn from pg_replication_slots where slot_name = 'dashboard_bench_app'")
k6run voucher.js -e MODE=none -e SECONDS="$SECONDS_" -e OUT="$BATCH/.warm.json"
behind=$(sql -c "select pg_wal_lsn_diff(pg_current_wal_lsn(), '$lsn0')"); t0=$(date +%s%3N); curl -s -X PUT "$CONNECTOR/resume"; caught_up; catch=$(($(date +%s%3N) - t0))
echo "{\"visibleAfter\": {\"idle\": $idle, \"selling\": $busy}, \"catchUp\": {\"pausedS\": $SECONDS_, \"walBytes\": $behind, \"ms\": $catch}, \"rssMb\": {\"connect\": $(rss_mb connect), \"dashboard\": $(rss_mb dashboard), \"app\": $(rss_mb app)}}" | tee "$OUT_DIR/pipeline.json"

# Giết cả hai giữa lúc đơn được trả tiền, hoàn tiền, và khách vào cổng: khi mọi thứ yên thì tổng phải bằng SQL
docker compose exec -T postgres sh -c "cat > /tmp/churn.sql" <<'Q'
\set r random(1, 1000000000000)
\set zone random(1, 5)
with o as (insert into orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at, paid_at)
  values (gen_random_uuid(), :r, 1, gen_random_uuid(), 'TICKET_ISSUED', 1000 + :r % 1000, gen_random_uuid(), now(), now()) returning id)
insert into ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, qr) select gen_random_uuid(), id, 1000000000::bigint + :r, 1, :r, 1, :zone, 'x' from o;
update orders set status = 'REFUNDED' where id = (select id from orders where user_id = 700000000 + :r % 100000);
update ticket set status = 'CHECKED_IN', scan_id = gen_random_uuid() where order_id = (select id from orders where user_id = 700000000 + (:r / 7) % 100000);
Q
docker compose exec -T postgres pgbench -U ticketing -d bench_app -n -f /tmp/churn.sql -c 4 -R 200 -T 40 >"$OUT_DIR/.churn.log" 2>&1 & churn=$!
sleep 8; docker compose --profile dashboard kill -s KILL connect >/dev/null 2>&1; sleep 4; docker compose --profile dashboard kill -s KILL dashboard >/dev/null 2>&1
sleep 4; docker compose --profile dashboard start connect dashboard >/dev/null 2>&1; wait $churn || { cat "$OUT_DIR/.churn.log" >&2; exit 1; }
t0=$(date +%s%3N); wrong="chưa hỏi được"
for _ in $(seq 240); do
  expected=$(sql -c "select json_build_object('orders', (select count(*) from orders where status in ('PAID', 'TICKET_ISSUED')), 'revenue', (select sum(total_amount) from orders where status in ('PAID', 'TICKET_ISSUED')),
    'ticketsIssued', (select count(*) from ticket), 'checkedIn', (select count(*) from ticket where status = 'CHECKED_IN'), 'refundedByChurn', (select count(*) from orders where status = 'REFUNDED'))")
  wrong=$(curl -s -m 3 "$DASH/1" | python3 -c "
import json, sys
want = json.loads(sys.argv[1]); s = json.load(sys.stdin)['summary']
print({k: (s.get(k), v) for k, v in want.items() if k != 'refundedByChurn' and s.get(k) != v} or '')" "$expected" 2>/dev/null) || wrong="chưa hỏi được"
  [ -n "$wrong" ] || break; sleep 0.5
done
echo "{\"expected\": $expected, \"wrong\": \"$wrong\", \"settledMs\": $(($(date +%s%3N) - t0))}" | tee "$OUT_DIR/chaos.json"
rm -f "$OUT_DIR"/.[a-z]*
