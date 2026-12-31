#!/usr/bin/env bash
# Kịch bản 2: tranh ghế (k6/seats.js). Mỗi vòng chạy lần lượt mọi cấu hình, để máy nóng/nguội không thiên vị cấu hình nào.
#   scripts/bench-seats.sh
#   CONFIGS="CONDITIONAL_UPDATE:true:pick SKIP_LOCKED:false:best" ROUNDS=1 scripts/bench-seats.sh
#   CONFIGS="CONDITIONAL_UPDATE:true:best" HALLS=1 USERS=6000 ROWS=50 PER_ROW=200 scripts/bench-seats.sh   # phòng lớn
# Cấu hình: <chiến lược>:<precheck>:<mode>. Kết quả: docs/benchmarks/raw/<BATCH>/, kèm bảng tổng hợp.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
APP_PORT=${APP_PORT:-8080}
CONFIGS=${CONFIGS:-"SELECT_FOR_UPDATE:false:pick CONDITIONAL_UPDATE:false:pick SKIP_LOCKED:false:pick CONDITIONAL_UPDATE:true:pick CONDITIONAL_UPDATE:true:best"}
ROUNDS=${ROUNDS:-2}
RUNS=${RUNS:-2}   # số lần đo mỗi vòng, sau warm-up
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-seats}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app

psql() { docker compose exec -T postgres psql -U ticketing -d ticketing -Atq "$@"; }
cpu_us() { docker compose exec -T "$1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print $2}'; }
k6run() { # $1 = file kết quả (rỗng = warm-up), còn lại = env
  local out=$1; shift
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e OUT="$out" "$@" k6 run -q /scripts/seats.js 2>&1 \
    | { [ -n "$out" ] && grep -vE '^\s*$' || cat >/dev/null; } || true
}
SIZE=(-e HALLS="${HALLS:-3}" -e USERS="${USERS:-10000}" -e ROWS="${ROWS:-10}" -e PER_ROW="${PER_ROW:-20}" -e QTY="${QTY:-2}" -e VUS="${VUS:-500}")

for round in $(seq 1 "$ROUNDS"); do
  for config in $CONFIGS; do
    IFS=: read -r strategy precheck mode <<<"$config"
    label="$strategy-$mode"; if [ "$precheck" = true ]; then label="$strategy+precheck-$mode"; fi
    # CROWD_LIMIT=0: đo cách khoá ghế với 500 kết nối, không đo việc từ chối bớt. SEAT_AVOID_ORPHANS=false: người trong bài đo chọn ghế ngẫu nhiên
    CROWD_LIMIT=${CROWD_LIMIT:-0} SWEEPER_INTERVAL=1h SEAT_STRATEGY=$strategy SEAT_PRECHECK=$precheck SEAT_AVOID_ORPHANS=false \
      docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
    for i in $(seq 1 60); do curl -sf "localhost:$APP_PORT/actuator/health" >/dev/null && break; sleep 1; done
    docker compose exec -T app sh -c "env | grep -q SEATS_STRATEGY=$strategy\$ && env | grep -q SEATS_PRECHECK=$precheck\$" \
      || { echo "app không chạy đúng cấu hình $config" >&2; exit 1; }
    k6run "" -e MODE="$mode" -e LABEL=warmup -e HALLS=3 -e USERS=5000 -e VUS=200
    for run in $(seq 1 "$RUNS"); do
      file="$label-r$round-$run.json"
      psql -c "select pg_stat_statements_reset()" >/dev/null
      app0=$(cpu_us app); pg0=$(cpu_us postgres)
      k6run "$BATCH/$file" -e MODE="$mode" -e LABEL="$label" "${SIZE[@]}"
      app1=$(cpu_us app); pg1=$(cpu_us postgres)
      db=$(psql -c "select json_build_object('calls', sum(calls), 'exec_ms', round(sum(total_exec_time)::numeric),
          'hold_exec_ms', round(sum(total_exec_time) filter (where query ilike '%seat_inventory%' and (query ilike 'update%' or query ilike '%for update%'))::numeric))
          from pg_stat_statements")
      python3 scripts/bench_seats_summary.py add "$OUT_DIR/$file" "$db" $(((app1 - app0) / 1000)) $(((pg1 - pg0) / 1000))
    done
  done
done
docker compose --profile app stop app >/dev/null 2>&1
python3 scripts/bench_seats_summary.py table "$OUT_DIR"
