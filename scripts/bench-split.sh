#!/usr/bin/env bash
# Monolith so với tách service (ADR-0016). Kết quả: docs/benchmarks/raw/<BATCH>/
#   PART=load   bão giữ vé + người xem catalog cùng lúc, ba cấu hình (~9 phút mỗi chiến lược):
#                 monolith  app 2 CPU
#                 split     core 0,75 + inventory 1 + queue 0,25 = 2 CPU
#                 split2    như split nhưng inventory 2 CPU: chỉ thêm máy cho phần nóng
#   PART=chaos  giết inventory rồi core đúng lúc tiền đang về, giết inventory giữa bão giữ vé (~5 phút mỗi chiến lược)
#
# Mỗi chiến lược bắt đầu với DB trống (bench_*), Redis DB và topic riêng: hai bên có lượng dữ liệu như nhau, không có hold cũ cho sweeper dọn
# giữa lúc đo, và dữ liệu dev không bị đụng tới. Bị lỗi giữa chừng thì script dừng và giữ nguyên hiện trường; lần chạy sau tự dọn.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080} GATEWAY_PORT=${BENCH_GATEWAY_PORT:-18080}
PART=${PART:-"load chaos"}
ROUNDS=${ROUNDS:-3}
STRATEGIES=${STRATEGIES:-"V2B_LOCK_LATE_PRECHECK V3_REDIS_KAFKA"}
WARMUP=${WARMUP:-40}
SECONDS_=${MEASURE_SECONDS:-20}
ORDERS=${ORDERS:-1500}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-split}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

# ---------- hạ tầng ----------

psql_in() { local db=$1; shift; docker compose exec -T postgres psql -U ticketing -d "$db" -Atq "$@"; }
redis_n() { local n=$1; shift; docker compose exec -T redis redis-cli -n "$n" "$@"; }
cpus() { docker update --cpus "$2" "ticketing-$1-1" >/dev/null; }
stop_all() { docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1; }
wait_up() { for _ in $(seq 180); do curl -sf "localhost:$1/api/events?limit=1" >/dev/null && return; sleep 1; done; echo "cổng $1 không trả lời" >&2; exit 1; }

clean() {
  stop_all
  local db t
  for db in app core inventory queue; do psql_in ticketing -c "drop database if exists bench_$db with (force)" 2>/dev/null; done
  redis_n 14 flushdb async >/dev/null; redis_n 15 flushdb async >/dev/null
  for t in $(docker compose exec -T redpanda rpk topic list | awk '$1 ~ /^bench-/ {print $1}'); do docker compose exec -T redpanda rpk topic delete "$t" >/dev/null; done
}
fresh() { # $1 = chiến lược; $2... = service cần chạy
  local run; run=$(date +%s); strategy=$1; shift
  clean
  psql_in ticketing -c "create database bench_app"
  export GA_STRATEGY=$strategy HOLD_TTL=1h APP_DB=bench_app DB_PREFIX=bench_ APP_REDIS_DB=14 SPLIT_REDIS_DB=15
  export APP_TOPIC_PREFIX="bench-app-$run." SPLIT_TOPIC_PREFIX="bench-split-$run."
  # Khởi động với nhiều CPU cho nhanh. Số luồng của JVM đã ghi cứng trong compose.yaml nên không đổi theo.
  CORE_CPUS=2 INVENTORY_CPUS=2 QUEUE_CPUS=1 docker compose --profile app --profile split up -d --force-recreate "$@" >"$OUT_DIR/.up.log" 2>&1 \
    || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }
}

# ---------- đo ----------

k6run() { # script, rồi các -e; đặt k6_cpu_ms và perf (suất diễn mà k6 vừa tạo)
  local script=$1 log; shift; log=$(mktemp)
  docker compose --profile loadtest run --rm -q "$@" --entrypoint sh k6 \
    -c "k6 run -q /scripts/$script; rc=\$?; echo K6CPU \$(grep ^usage_usec /sys/fs/cgroup/cpu.stat); exit \$rc" >"$log" 2>&1 || { tail -20 "$log" >&2; exit 1; }
  k6_cpu_ms=$(awk '/^K6CPU/ {print int($3 / 1000)}' "$log")
  perf=$(grep -o '"performanceId":[0-9]*' "$log" | tail -1 | cut -d: -f2 || true); rm -f "$log"   # payment-storm.js chỉ ghi id vào file
}
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
rss_mb() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/memory.stat | awk '/^anon / {print int($2 / 1048576)}'; }
jit_ms() { # CPU của các luồng biên dịch: lượt đo nào còn cao là JVM chưa nóng
  local c; for c in "$@"; do
    docker exec "ticketing-$c-1" bash -c 'for t in /proc/1/task/*; do s=$(<$t/stat) || continue; [[ $s == *"CompilerThre"* ]] && { r=(${s##*) }); echo $((r[11] + r[12])); }; done; true' 2>/dev/null
  done | awk '{n += $1} END {print n * 10}'
}
target() { # đặt url, port, jvms, redis_db theo cấu hình $1
  if [ "$1" = monolith ]; then url=http://app:8080 port=$APP_PORT jvms=app redis_db=14; else url=http://gateway:8080 port=$GATEWAY_PORT jvms="core inventory" redis_db=15; fi
}
real_cpus() { case $1 in monolith) cpus app 2 ;; split) cpus core 0.75; cpus inventory 1; cpus queue 0.25 ;; split2) cpus core 0.75; cpus inventory 2; cpus queue 0.25 ;; esac; }

warm() { # JVM ít CPU biên dịch hàng phút và chậm đi nhiều lần trong lúc đó: cho mượn CPU lúc warm-up, đo thì trả lại đúng mức
  target "$1"; wait_up "$port"
  local c; for c in $jvms; do cpus "$c" 3; done
  k6run isolation.js -e BASE_URL=$url -e QUIET=2 -e SECONDS="$WARMUP"
  real_cpus "$1"
  k6run isolation.js -e BASE_URL=$url -e QUIET=2 -e SECONDS=8
  settle >/dev/null
}
settle() { # chờ sổ cái DB khớp với Redis (v3), in số giây phải chờ; rồi xoá khoá Redis của lượt vừa xong để khỏi đầy RAM
  local t0; t0=$(date +%s)
  for _ in $(seq 60); do
    curl -s "localhost:$port/api/admin/invariants/$perf" > "$OUT_DIR/.inv.json"
    grep -q '^{"performanceId":[0-9]*,"ok":true' "$OUT_DIR/.inv.json" && break; sleep 1
  done
  [ "$(redis_n $redis_db xlen ga:events | tr -d '\r')" = 0 ] && redis_n $redis_db flushdb async >/dev/null
  echo $(($(date +%s) - t0))
}

measure() { # $1 = cấu hình, $2 = vòng
  local name="$1-$strategy-$2" c cpu mem jit0 jit wait_s; target "$1"
  local services="$jvms postgres redis redpanda"; [ "$1" = monolith ] || services="$services queue gateway"
  declare -A before; for c in $services; do before[$c]=$(cpu_ms "$c"); done; jit0=$(jit_ms $jvms)
  k6run isolation.js -e BASE_URL=$url -e QUIET=4 -e SECONDS="$SECONDS_" -e OUT="$BATCH/$name.json"
  cpu=$(for c in $services; do echo "\"$c\": $(($(cpu_ms "$c") - before[$c])),"; done); jit=$(($(jit_ms $jvms) - jit0))
  mem=$(for c in $jvms $([ "$1" = monolith ] || echo queue); do echo "\"$c\": $(rss_mb "$c"),"; done)
  wait_s=$(settle)
  python3 - "$OUT_DIR/$name.json" "$1" "$strategy" "{\"cpuMs\": {${cpu%,}}, \"rssMb\": {${mem%,}}, \"jitMs\": $jit, \"k6CpuMs\": $k6_cpu_ms, \"ledgerWaitS\": $wait_s}" "$OUT_DIR/.inv.json" <<'PY'
import json, sys
f, config, strategy, extra, inv = sys.argv[1:]
r = {"config": config, "strategy": strategy, **json.load(open(f)), **json.loads(extra)}
r["invariantsOk"] = json.load(open(inv)).get("ok")
json.dump(r, open(f, "w"), indent=2)
q, s, h = r["browseQuietMs"], r["browseStormMs"], r["holdMs"]
print(f"{config:9}{strategy[:3]} {r['holdsPerSecond']:6} hold/s p50/p99 {h['med']:4.0f}/{h['p(99)']:5.0f} ms lỗi {r['holdFailed']} | xem: yên {q['med']:.1f}/{q['p(99)']:.1f} bão {s['med']:.1f}/{s['p(99)']:.1f} ms "
      f"lỗi {r['browseFailed']} bỏ {r['browseDropped']} | CPU {r['cpuMs']} JIT {r['jitMs']} k6 {r['k6CpuMs']} | RAM {r['rssMb']} | sổ cái {r['ledgerWaitS']}s ok={r['invariantsOk']}", flush=True)
PY
}

load() {
  local s r d
  for s in $STRATEGIES; do
    fresh "$s" app db-init core inventory queue gateway
    warm monolith; warm split
    for r in $(seq "$ROUNDS"); do
      for d in $([ $((r % 2)) = 1 ] && echo "monolith split" || echo "split monolith"); do measure "$d" "$r"; done
    done
    docker compose --profile app stop app >/dev/null 2>&1
    INVENTORY_CPUS=2 INVENTORY_JVM_CPUS=2 docker compose --profile split up -d --no-deps --force-recreate inventory >/dev/null 2>&1
    for _ in $(seq 90); do [ "$(docker inspect -f '{{.State.Health.Status}}' ticketing-inventory-1)" = healthy ] && break; sleep 1; done
    sleep 6   # gateway tra lại địa chỉ của container mới
    warm split2
    for r in $(seq "$ROUNDS"); do measure split2 "$r"; done
  done
}

# ---------- giết service ----------

db_count() { psql_in "$1" -c "select count(*) from $2"; }
probe() { # thử một lượt giữ vé và một lượt xem trong lúc có service chết; in "<mã giữ vé> <mã xem>"
  local hold browse
  hold=$(curl -s -m 9 -o "$OUT_DIR/.probe" -w '%{http_code}' -XPOST -H 'Content-Type: application/json' -H 'X-User-Id: 990001' -H "Idempotency-Key: probe-$perf" \
    -d "{\"gaInventoryId\":$ga,\"quantity\":1}" "localhost:$GATEWAY_PORT/api/performances/$perf/holds")
  browse=$(curl -s -m 9 -o /dev/null -w '%{http_code}' "localhost:$GATEWAY_PORT/api/events?limit=1")
  echo "$hold $browse"
}
revive() { cpus "$1" 2; docker start "ticketing-$1-1" >/dev/null; }
save() { # $1 = tên, $2 = JSON thêm vào
  curl -s "localhost:$GATEWAY_PORT/api/admin/invariants/$perf" > "$OUT_DIR/.inv.json"
  python3 - "$OUT_DIR/$1.json" "$1" "$2" "$OUT_DIR/.inv.json" <<'PY'
import json, sys
f, name, extra, inv = sys.argv[1:]
r = {**json.load(open(f)), **json.loads(extra), "invariants": json.load(open(inv))}
json.dump(r, open(f, "w"), indent=2, ensure_ascii=False)
print(name, json.dumps(json.loads(extra), ensure_ascii=False), "invariant", r["invariants"].get("ok"), flush=True)
PY
}

kill_during_payments() { # $1 = service
  # Mọi webhook trễ ngẫu nhiên tới 20 giây, một nửa gửi hai lần, 5% mất. Cổng giả lập nằm trong core: core chết thì webhook chưa gửi cũng mất.
  local name="chaos-$strategy-kill-$1" state codes left confirming saga=0 settled="" t0 violations payments orders sold
  k6run payment-storm.js -e BASE_URL=http://gateway:8080 -e OUT="$BATCH/$name.json" -e ORDERS="$ORDERS" -e SPARE=10 -e WEBHOOK_DELAY_MS=20000 -e DROP_RATE=0.05 -e FAILURE_RATE=0 -e LATENCY_MS=5
  perf=$(python3 -c "import json; print(json.load(open('$OUT_DIR/$name.json'))['performanceId'])")
  ga=$(psql_in bench_inventory -c "select id from ga_inventory where performance_id = $perf")
  docker kill -s KILL "ticketing-$1-1" >/dev/null; sleep 4; codes=$(probe); sleep 6
  state=$(psql_in bench_core -c "select json_object_agg(status, n) from (select status, count(*) n from orders where performance_id = $perf group by 1) a")
  t0=$(date +%s); revive "$1"
  for _ in $(seq 240); do
    read -r confirming left <<<"$(psql_in bench_core -F ' ' -c "select count(*) filter (where o.status = 'CONFIRMING' or p.status = 'RECEIVED'), count(*) filter (where p.status in ('INITIATED', 'RECEIVED', 'REFUND_PENDING'))
      from payment p join orders o on o.id = p.order_id where o.performance_id = $perf")"
    [ "$confirming" = 0 ] || saga=$(($(date +%s) - t0))
    [ "$left" = 0 ] && { settled=$(($(date +%s) - t0)); break; }; sleep 1
  done
  wait_up "$GATEWAY_PORT"; sleep 3
  violations=$(psql_in bench_core -v perf="$perf" -f - < scripts/check-invariants-payment.sql | grep -vc '^---' || true)
  orders=$(psql_in bench_core -c "select json_object_agg(status, n) from (select status, count(*) n from orders where performance_id = $perf group by 1) a")
  payments=$(psql_in bench_core -c "select json_object_agg(status, n) from (select p.status, count(*) n from payment p join orders o on o.id = p.order_id where o.performance_id = $perf group by 1) a")
  sold=$(db_count bench_inventory "hold where performance_id = $perf and status = 'CONVERTED'")
  save "$name" "{\"killed\": \"$1\", \"holdWhileDown\": ${codes% *}, \"browseWhileDown\": ${codes#* }, \"ordersWhileDown\": $state, \"lastConfirmingS\": $saga, \"allSettledS\": ${settled:-null}, \"unfinished\": $left,
    \"sqlViolations\": $violations, \"ordersAfter\": $orders, \"paymentsAfter\": $payments, \"ticketsSold\": $sold}"
}
kill_during_holds() { # client đã nhận 201 thì vé phải còn trong DB
  local name="chaos-$strategy-kill-inventory-during-holds" kept t0 recovered=""
  k6run isolation.js -e BASE_URL=http://gateway:8080 -e QUIET=2 -e SECONDS=20 -e OUT="$BATCH/$name.json" & local k6=$!
  sleep 14; docker kill -s KILL ticketing-inventory-1 >/dev/null; sleep 2; t0=$(date +%s); revive inventory
  for _ in $(seq 90); do [ "$(docker inspect -f '{{.State.Health.Status}}' ticketing-inventory-1)" = healthy ] && { recovered=$(($(date +%s) - t0)); break; }; sleep 1; done
  wait $k6; perf=$(python3 -c "import json; print(json.load(open('$OUT_DIR/$name.json'))['performanceId'])"); port=$GATEWAY_PORT redis_db=15
  settle >/dev/null; local caught_up=$(($(date +%s) - t0))
  kept=$(db_count bench_inventory "hold where performance_id = $perf")
  save "$name" "{\"killed\": \"inventory\", \"holdsAcknowledged\": $(python3 -c "import json; print(json.load(open('$OUT_DIR/$name.json'))['holds'])"), \"holdsInDb\": $kept, \"healthyAgainS\": ${recovered:-null}, \"ledgerCaughtUpS\": $caught_up}"
}

chaos() {
  local s
  for s in $STRATEGIES; do
    fresh "$s" db-init core inventory queue gateway; wait_up "$GATEWAY_PORT"
    kill_during_payments inventory
    kill_during_payments core
    kill_during_holds
  done
}

# ---------- chạy ----------

docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q && docker compose --profile app --profile split build -q >/dev/null 2>&1
for part in $PART; do echo "== $part"; "$part"; done
clean
rm -f "$OUT_DIR"/.[a-z]*
