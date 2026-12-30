#!/usr/bin/env bash
# Benchmark các chiến lược trừ kho vé đứng trên cùng kịch bản k6/oversell-ga.js.
#   scripts/bench-ga.sh                                   # cả 3 chiến lược, 3 lần mỗi chiến lược
#   STRATEGIES="V2_CONDITIONAL_UPDATE" RUNS=5 scripts/bench-ga.sh
#   TICKETS=60000 REQUESTS=50000 scripts/bench-ga.sh      # kịch bản A: tranh ghi thuần (luôn còn vé)
#   TICKETS=1000 REQUESTS=5000 scripts/bench-ga.sh        # kịch bản B: bán vượt cung (80% bị từ chối)
#   STRATEGIES="V2B_LOCK_LATE_PRECHECK V2C_BUCKETED:4 V2C_BUCKETED:16" scripts/bench-ga.sh   # v2c: <chiến lược>:<số bucket>
#   STRATEGIES="V2B_LOCK_LATE_PRECHECK V3_REDIS_KAFKA" scripts/bench-ga.sh   # v3: tự chờ DB bắt kịp rồi kiểm tra invariant
#   DB_RTT_MS=1 scripts/bench-ga.sh                       # mỗi lượt gửi-nhận tới Postgres chậm thêm 1 ms (toxiproxy)
#   POSTGRES_CPUS=4 scripts/bench-ga.sh                   # nới CPU của Postgres (mặc định 2; ghi vào machine.json)
# Lần chạy nên dài >= 30s để số Prometheus (scrape 5s) có nghĩa.
# Mỗi chiến lược: khởi động lại app (JVM sạch) → warm-up (không lưu) → RUNS lần đo.
# Kết quả: docs/benchmarks/raw/<BATCH>/<strategy>-<run>.json, rồi in bảng tổng hợp.
set -euo pipefail
cd "$(dirname "$0")/.."
# cổng, MACHINE_LABEL theo từng máy. Bỏ UID/GID: là biến readonly của bash (compose tự đọc từ .env).
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
APP_PORT=${APP_PORT:-8080}
export PROMETHEUS_PORT=${PROMETHEUS_PORT:-59090}

STRATEGIES=${STRATEGIES:-"V0_NAIVE V1_SELECT_FOR_UPDATE V2_CONDITIONAL_UPDATE"}
RUNS=${RUNS:-3}
TICKETS=${TICKETS:-1000}
REQUESTS=${REQUESTS:-5000}
VUS=${VUS:-200}
WARMUP_REQUESTS=${WARMUP_REQUESTS:-10000}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
echo "machine: $(python3 -c "import json;d=json.load(open('$OUT_DIR/machine.json'));print(d['label'], '|', d['cpu_model'], '|', d['cpus'], 'CPU |', d['mem_gb'], 'GB')")"
echo "infra up..."
docker compose up -d --wait postgres redis redpanda prometheus postgres-exporter grafana >/dev/null 2>&1
if [ -n "${DB_RTT_MS:-}" ]; then
  export COMPOSE_FILE=compose.yaml:compose.slowdb.yaml
  trap 'docker compose --profile app rm -sf slowdb app >/dev/null 2>&1' EXIT   # app đang trỏ vào proxy: không để lại cho lần sau
  docker compose --profile app up -d slowdb >/dev/null 2>&1; sleep 2
  curl -sf -o /dev/null -XPOST "localhost:${SLOWDB_PORT:-58474}/proxies/pg/toxics" \
    -d "{\"name\":\"rtt\",\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":$DB_RTT_MS}}"
  echo "$DB_RTT_MS" > "$OUT_DIR/db-rtt-ms.txt"
fi
echo "build app image..."
./gradlew bootJar -q && docker compose --profile app build -q app

psql() { docker compose exec -T postgres psql -U ticketing -d ticketing -Atq "$@"; }

k6run() { # $1=strategy, $2=file (rỗng = warm-up), rest = env
  local strategy=$1 file=$2; shift 2
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e STRATEGY="$strategy" \
    -e OUT="$BATCH/$file" -e SAVE=$([ -n "$file" ] && echo 1 || echo 0) "$@" \
    k6 run -q -o experimental-prometheus-rw /scripts/oversell-ga.js 2>&1 | grep -E '^=== ' || true
}

for spec in $STRATEGIES; do
  strategy=${spec%%:*}                                   # "V2C_BUCKETED:16" → V2C_BUCKETED, 16 bucket
  buckets=$([ "$spec" != "$strategy" ] && echo "${spec#*:}" || echo 1)
  s=$([ "$buckets" -gt 1 ] && echo "$strategy-$buckets" || echo "$strategy")   # nhãn trong kết quả
  echo "##### $s"
  t_sweep=$(date +%s)   # hold hết hạn trước mốc này chắc chắn được dọn ở lần sweep lúc khởi động
  SWEEPER_INTERVAL=1h GA_STRATEGY=$strategy GA_BUCKETS=$buckets docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
  for i in $(seq 1 60); do
    curl -sf localhost:$APP_PORT/actuator/health >/dev/null && \
      docker compose exec -T app sh -c 'env | grep -q "GA_STRATEGY='"$strategy"'$" && env | grep -q "GA_BUCKETS='"$buckets"'$"' && break
    sleep 2
  done
  # Sweeper chỉ chạy một lần lúc khởi động (SWEEPER_INTERVAL=1h). Chờ dọn xong hold quá hạn của các lần chạy trước,
  # nếu không nó tranh I/O với lần đo (đã làm sai batch v2c đầu tiên).
  for i in $(seq 1 120); do
    left=$(psql -c "select count(*) from hold where status = 'ACTIVE' and expires_at < to_timestamp($t_sweep)")
    [ "$left" = 0 ] && break
    sleep 2
  done
  [ "$left" = 0 ] || { echo "sweeper chưa dọn xong: còn $left hold quá hạn" >&2; exit 1; }
  echo "warm-up..."
  k6run "$s" "" -e TICKETS="$WARMUP_REQUESTS" -e REQUESTS="$WARMUP_REQUESTS" -e VUS="$VUS" >/dev/null

  for run in $(seq 1 "$RUNS"); do
    file="$s-$run.json"
    python3 scripts/bench_fsync.py wait
    psql -c "select pg_stat_statements_reset()" >/dev/null
    ckpt_before=$(psql -c "select num_timed + num_requested from pg_stat_checkpointer")
    t0=$(date +%s)
    python3 scripts/bench_fsync.py > "$OUT_DIR/.host.json" & probe=$!
    k6run "$s" "$file" -e TICKETS="$TICKETS" -e REQUESTS="$REQUESTS" -e VUS="$VUS"
    kill $probe; wait $probe || true
    t1=$(date +%s); t1_exact=$(date +%s.%N)
    # v3 trả 201 trước khi ghi DB: chờ DB bắt kịp rồi mới kiểm tra invariant (chiến lược khác: xong ngay)
    perf=$(python3 -c "import json;print(json.load(open('$OUT_DIR/$file'))['performanceId'])")
    for i in $(seq 1 240); do
      curl -s "localhost:$APP_PORT/api/admin/invariants/$perf" > "$OUT_DIR/.inv.json"
      python3 -c "import json,sys;sys.exit(any(r['unsettled'] for r in json.load(open('$OUT_DIR/.inv.json'))['redis']))" && break
      sleep 0.5
    done
    drain_s=$(python3 -c "import time;print(round(time.time()-$t1_exact,1))")
    psql -c "select json_build_object('calls', sum(calls), 'exec_ms', round(sum(total_exec_time)::numeric)) from pg_stat_statements" > "$OUT_DIR/.db.json"
    ckpt_after=$(psql -c "select num_timed + num_requested from pg_stat_checkpointer")
    sleep 6 # cho Prometheus scrape lần cuối
    psql -c "select coalesce(json_agg(t), '[]') from (
               select calls, round(mean_exec_time::numeric, 2) as mean_ms, round(max_exec_time::numeric, 1) as max_ms,
                      left(regexp_replace(query, '\s+', ' ', 'g'), 100) as query
               from pg_stat_statements where query ilike '%ga_inventory%' and calls > 100
               order by total_exec_time desc limit 5) t" > "$OUT_DIR/.pgss.json"
    python3 scripts/bench_enrich.py "$OUT_DIR/$file" "$OUT_DIR/.inv.json" "$OUT_DIR/.pgss.json" \
      "$((ckpt_after - ckpt_before))" "$t0" "$t1" "$OUT_DIR/.db.json" "$drain_s" "$OUT_DIR/.host.json"
  done
done
rm -f "$OUT_DIR"/.inv.json "$OUT_DIR"/.pgss.json "$OUT_DIR"/.db.json "$OUT_DIR"/.host.json
python3 scripts/bench_summary.py "$OUT_DIR"
