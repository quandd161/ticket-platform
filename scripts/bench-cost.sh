#!/usr/bin/env bash
# P7: tiền máy đi đâu. Với mỗi cấu hình, đo CPU, RAM và số transaction lúc không có khách, rồi lúc bán đều RATE đơn/giây (giữ vé tới lúc có vé
# và email). Kết quả: docs/benchmarks/raw/<BATCH>/ (~2 phút mỗi cấu hình)
#   v2b            monolith, trừ kho ở Postgres (mặc định)
#   v3             monolith, trừ kho ở Redis
#   split          core + inventory + queue + gateway, v2b
#   v2b+dashboard  thêm Debezium và service dashboard
#   CONFIGS="v2b" TAG=before scripts/bench-cost.sh    TAG thêm vào tên file, để so trước/sau trong cùng một BATCH
#   APP_ENV='{"TÊN": "giá trị"}'   thêm biến môi trường cho các JVM, để thử một cấu hình
#   RATE=30 WARM_RATE=60           đo ở tốc độ khác với lúc warm-up
#   JFR=1          ghi thêm hồ sơ CPU của app (bản tách: core) vào <BATCH>/<tên>.jfr (không commit)
# DB riêng bench_*, Redis DB 14/15, xoá khi xong. Dừng app và các service đang chạy.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080} GATEWAY_PORT=${BENCH_GATEWAY_PORT:-18080}
CONFIGS=${CONFIGS:-"v2b v3 split v2b+dashboard"}
RATE=${RATE:-100} SECONDS_=${MEASURE_SECONDS:-20} IDLE=${IDLE_SECONDS:-20} WARMUP=${WARMUP:-40}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-cost}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-ticketing}" -v ON_ERROR_STOP=1 -Atq "$@"; }
k6run() { docker compose --profile loadtest run --rm -q -e BASE_URL="$url" "$@" k6 run -q /scripts/journey.js >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }; }
clean() {
  scripts/dashboard.sh down bench_app >/dev/null 2>&1 || true
  docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1
  local db t n
  for db in app core inventory queue; do sql -c "drop database if exists bench_$db with (force)" 2>/dev/null; done
  for n in 14 15; do docker compose exec -T redis redis-cli -n $n flushdb async >/dev/null; done
  for t in $(docker compose exec -T redpanda rpk topic list | awk '$1 ~ /^(__debezium-heartbeat[.])?bench-/ {print $1}'); do docker compose exec -T redpanda rpk topic delete "$t" >/dev/null; done
}
trap clean EXIT
# Một dòng JSON: CPU (ms) và RAM (MB) từng container; số commit và số byte WAL của Postgres
snapshot() {
  local s; echo -n '{"t": '"$(date +%s%3N)"', "cpu": {'
  for s in $services; do docker exec "ticketing-$s-1" cat /sys/fs/cgroup/cpu.stat | awk -v s="$s" '/^usage_usec/ {printf "\"%s\": %d,", s, $2 / 1000}'; done | sed 's/,$//'
  echo -n '}, "rss": {'
  for s in $services; do docker exec "ticketing-$s-1" cat /sys/fs/cgroup/memory.stat | awk -v s="$s" '/^anon / {printf "\"%s\": %d,", s, $2 / 1048576}'; done | sed 's/,$//'
  echo -n '}, "jitMs": {'
  for s in $jvms; do docker exec "ticketing-$s-1" bash -c 'for t in /proc/1/task/*; do s=$(<$t/stat) || continue; [[ $s == *"CompilerThre"* ]] && { r=(${s##*) }); echo $((r[11] + r[12])); }; done; true' 2>/dev/null \
    | awk -v s="$s" '{n += $1} END {printf "\"%s\": %d,", s, n * 10}'; done | sed 's/,$//'
  sql -c "select '}, \"commits\": ' || (select sum(xact_commit) from pg_stat_database where datname like 'bench_%') || ', \"wal\": ' || pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0') || '}'"
}

measure() {
  local config=$1 name="${1//+/-}${TAG:+-$TAG}" strategy=V2B_LOCK_LATE_PRECHECK jvms=app run c before after; run=$(date +%s)
  clean; sql -c "create database bench_app"
  [ "$config" = v3 ] && strategy=V3_REDIS_KAFKA
  local up=(app); url=http://app:8080 port=$APP_PORT core_db=bench_app
  if [ "$config" = split ]; then up=(db-init core inventory queue gateway); url=http://gateway:8080 port=$GATEWAY_PORT jvms="core inventory queue" core_db=bench_core; fi
  services="$jvms postgres redis redpanda"; [ "$config" = split ] && services="$services gateway"
  local override=(-f compose.yaml)
  local jfr=; [ -n "${JFR:-}" ] && jfr="-XX:StartFlightRecording=filename=/tmp/app.jfr,jdk.CPUTimeSample#enabled=true,jdk.CPUTimeSample#throttle=10ms,jdk.ExecutionSample#enabled=false"
  python3 -c 'import json, sys; env = json.loads(sys.argv[1]); env["JDK_JAVA_OPTIONS"] = env.get("JDK_JAVA_OPTIONS", "") + " " + sys.argv[2]
print(json.dumps({"services": {s: {"environment": env} for s in sys.argv[3:]}}))' "${APP_ENV:-{\}}" "$jfr" $jvms > "$OUT_DIR/.override.json"
  override+=(-f "$OUT_DIR/.override.json" --project-directory .)
  GA_STRATEGY=$strategy HOLD_TTL=1h APP_DB=bench_app DB_PREFIX=bench_ APP_REDIS_DB=14 SPLIT_REDIS_DB=15 APP_TOPIC_PREFIX="bench-app-$run." SPLIT_TOPIC_PREFIX="bench-split-$run." \
    CORE_CPUS=2 INVENTORY_CPUS=2 QUEUE_CPUS=1 docker compose "${override[@]}" --profile app --profile split up -d --force-recreate "${up[@]}" >"$OUT_DIR/.up.log" 2>&1 || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }
  for _ in $(seq 120); do curl -sf "localhost:$port/api/events?limit=1" >/dev/null && break; sleep 1; done
  if [ "$config" = v2b+dashboard ]; then
    DASHBOARD_TOPIC_PREFIX="bench-app-$run." scripts/dashboard.sh up bench_app >"$OUT_DIR/.up.log" 2>&1 || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }
    services="$services connect dashboard"
  fi
  # Mọi khách đều có email, để thư báo vé được gửi thật
  DB=$core_db sql -c "insert into user_account (id, email, password_hash) overriding system value select n, 'u' || n || '@bench.test', '-' from generate_series(1, 20000) n"
  [ "$config" = split ] || docker update --cpus 4 ticketing-app-1 >/dev/null   # biên dịch JIT nhanh hơn, xong trả lại
  k6run -e RATE="${WARM_RATE:-$RATE}" -e SECONDS="$WARMUP" -e OUT="$BATCH/.warm.json"
  if [ "$config" = split ]; then docker update --cpus 0.75 ticketing-core-1 >/dev/null; docker update --cpus 1 ticketing-inventory-1 >/dev/null; docker update --cpus 0.25 ticketing-queue-1 >/dev/null
  else docker update --cpus 2 ticketing-app-1 >/dev/null; fi
  sleep 8
  # Lúc yên trước, rồi mới bán: ngược lại thì autovacuum và việc dọn dẹp sau khi bán lẫn vào lúc yên
  sql -c "select pg_stat_statements_reset()" >/dev/null
  before=$(snapshot); sleep "$IDLE"; after=$(snapshot); echo "$before" > "$OUT_DIR/.idle0"; echo "$after" > "$OUT_DIR/.idle1"
  statements > "$OUT_DIR/$name-sql-idle.txt"; sql -c "select pg_stat_statements_reset()" >/dev/null
  snapshot > "$OUT_DIR/.load0"; k6run -e RATE="$RATE" -e SECONDS="$SECONDS_" -e OUT="$BATCH/$name.json"
  for _ in $(seq 60); do [ "$(DB=$core_db sql -c "select (select count(*) from orders where status <> 'TICKET_ISSUED') + (select count(*) from notification where status = 'PENDING')")" = 0 ] && break; sleep 0.2; done
  snapshot > "$OUT_DIR/.load1"; statements > "$OUT_DIR/$name-sql-load.txt"
  python3 - "$OUT_DIR" "$name" "$(DB=$core_db sql -c "select count(*) from ticket t join orders o on o.id = t.order_id where o.performance_id = (select max(id) from performance)")" "$(DB=$core_db sql -c "select count(*) from notification where status = 'SENT'")" <<'PY'
import json, sys
out, name, tickets, mails = sys.argv[1:]
load = lambda f: json.load(open(f"{out}/.{f}"))
r = json.load(open(f"{out}/{name}.json")); r["tickets"] = int(tickets); r["mailsSentIncludingWarmup"] = int(mails)
def diff(a, b):
    s = (b["t"] - a["t"]) / 1000
    return s, {k: b["cpu"][k] - a["cpu"][k] for k in b["cpu"]}, b["commits"] - a["commits"], b["wal"] - a["wal"]
s, cpu, commits, wal = diff(load("idle0"), load("idle1"))
r["idle"] = {"cpuPercentOfOneCore": {k: round(v / s / 10, 2) for k, v in cpu.items()}, "commitsPerS": round(commits / s, 1), "walBytesPerS": round(wal / s), "rssMb": load("idle1")["rss"]}
s, cpu, commits, wal = diff(load("load0"), load("load1")); n = r["paid"]
r["perOrder"] = {"cpuMs": {k: round(v / n, 2) for k, v in cpu.items()}, "commits": round(commits / n, 1), "walKb": round(wal / n / 1024, 1)}; r["loadRssMb"] = load("load1")["rss"]
r["jitMs"] = {k: v - load("load0")["jitMs"][k] for k, v in load("load1")["jitMs"].items()}   # còn cao là JVM chưa nóng
json.dump(r, open(f"{out}/{name}.json", "w"), indent=2)
i, o = r["idle"], r["perOrder"]
print(f"{name}: {n} đơn, {tickets} vé, lỗi {r['failed']}, bỏ {r['dropped']}, cả chuyến p50/p99 {r['journeyMs']['med']:.0f}/{r['journeyMs']['p(99)']:.0f} ms\n"
      f"   lúc yên: {sum(i['cpuPercentOfOneCore'].values()):.1f}% của một core {i['cpuPercentOfOneCore']}, {i['commitsPerS']} commit/s, WAL {i['walBytesPerS']} B/s, RAM {sum(i['rssMb'].values())} MB {i['rssMb']}\n"
      f"   mỗi đơn: {sum(o['cpuMs'].values()):.1f} ms CPU {o['cpuMs']}, {o['commits']} commit, WAL {o['walKb']} KB, JIT {r['jitMs']}", flush=True)
PY
  if [ -n "$jfr" ]; then local main=${jvms%% *}; docker compose stop "$main" >/dev/null 2>&1; docker cp "ticketing-$main-1:/tmp/app.jfr" "$OUT_DIR/$name.jfr" >/dev/null 2>&1; fi
}
statements() { sql -F ' | ' -c "select calls, round(total_exec_time::numeric) as ms, round((wal_bytes / 1024)::numeric) as wal_kb, regexp_replace(left(query, 180), '\s+', ' ', 'g') from pg_stat_statements
  where dbid in (select oid from pg_database where datname like 'bench_%') order by total_exec_time desc limit 40"; }

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app --profile split --profile dashboard build -q app core inventory queue dashboard >/dev/null 2>&1
for c in $CONFIGS; do measure "$c"; done
rm -f "$OUT_DIR"/.[a-z]*
