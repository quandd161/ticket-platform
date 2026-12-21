#!/usr/bin/env bash
# Benchmark các chiến lược trừ kho vé đứng trên cùng kịch bản k6/oversell-ga.js.
#   scripts/bench-ga.sh                                   # cả 3 chiến lược, 3 lần mỗi chiến lược
#   STRATEGIES="V2_CONDITIONAL_UPDATE" RUNS=5 scripts/bench-ga.sh
#   TICKETS=60000 REQUESTS=50000 scripts/bench-ga.sh      # kịch bản A: tranh ghi thuần (luôn còn vé)
#   TICKETS=1000 REQUESTS=5000 scripts/bench-ga.sh        # kịch bản B: bán vượt cung (80% bị từ chối)
# Lần chạy nên dài >= 30s để số Prometheus (scrape 5s) có nghĩa.
# Mỗi chiến lược: khởi động lại app (JVM sạch) → warm-up (không lưu) → RUNS lần đo.
# Kết quả: docs/benchmarks/raw/<BATCH>/<strategy>-<run>.json, rồi in bảng tổng hợp.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . ./.env; set +a   # cổng, MACHINE_LABEL theo từng máy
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
docker compose up -d --wait postgres prometheus postgres-exporter grafana >/dev/null 2>&1
echo "build app image..."
./gradlew bootJar -q && docker compose --profile app build -q app

psql() { docker compose exec -T postgres psql -U ticketing -d ticketing -Atq "$@"; }

k6run() { # $1=strategy, $2=file (rỗng = warm-up), rest = env
  local strategy=$1 file=$2; shift 2
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e STRATEGY="$strategy" \
    -e OUT="$BATCH/$file" -e SAVE=$([ -n "$file" ] && echo 1 || echo 0) "$@" \
    k6 run -q -o experimental-prometheus-rw /scripts/oversell-ga.js 2>&1 | grep -E '^=== ' || true
}

for s in $STRATEGIES; do
  echo "##### $s"
  GA_STRATEGY=$s docker compose --profile app up -d app >/dev/null 2>&1
  for i in $(seq 1 60); do
    curl -sf localhost:$APP_PORT/actuator/health >/dev/null && \
      docker compose exec -T app sh -c 'env | grep -q "GA_STRATEGY='"$s"'"' && break
    sleep 2
  done
  echo "warm-up..."
  k6run "$s" "" -e TICKETS="$WARMUP_REQUESTS" -e REQUESTS="$WARMUP_REQUESTS" -e VUS="$VUS" >/dev/null

  for run in $(seq 1 "$RUNS"); do
    file="$s-$run.json"
    psql -c "select pg_stat_statements_reset()" >/dev/null
    ckpt_before=$(psql -c "select num_timed + num_requested from pg_stat_checkpointer")
    t0=$(date +%s)
    k6run "$s" "$file" -e TICKETS="$TICKETS" -e REQUESTS="$REQUESTS" -e VUS="$VUS"
    t1=$(date +%s)
    ckpt_after=$(psql -c "select num_timed + num_requested from pg_stat_checkpointer")
    sleep 6 # cho Prometheus scrape lần cuối
    perf=$(python3 -c "import json;print(json.load(open('$OUT_DIR/$file'))['performanceId'])")
    curl -s "localhost:$APP_PORT/api/admin/invariants/$perf" > "$OUT_DIR/.inv.json"
    psql -c "select coalesce(json_agg(t), '[]') from (
               select calls, round(mean_exec_time::numeric, 2) as mean_ms, round(max_exec_time::numeric, 1) as max_ms,
                      left(regexp_replace(query, '\s+', ' ', 'g'), 100) as query
               from pg_stat_statements where query ilike '%ga_inventory%' and calls > 100
               order by total_exec_time desc limit 5) t" > "$OUT_DIR/.pgss.json"
    python3 scripts/bench_enrich.py "$OUT_DIR/$file" "$OUT_DIR/.inv.json" "$OUT_DIR/.pgss.json" \
      "$((ckpt_after - ckpt_before))" "$t0" "$t1"
  done
done
rm -f "$OUT_DIR"/.inv.json "$OUT_DIR"/.pgss.json
python3 scripts/bench_summary.py "$OUT_DIR"
