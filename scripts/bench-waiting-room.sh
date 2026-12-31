#!/usr/bin/env bash
# Phòng chờ và bốc thăm (~4 phút). Kết quả: docs/benchmarks/raw/<BATCH>/
#   1. 5.000 người cùng lúc giữ ghế: vào thẳng so với qua phòng chờ, xen kẽ ROUNDS vòng
#   2. 500.000 người vào phòng chờ trong 60 giây
#   3. bốc thăm Verified Fan với 500.000 người đăng ký
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
APP_PORT=${APP_PORT:-8080}
ROUNDS=${ROUNDS:-3}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-waiting-room}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app
t_start=$(date +%s)
# CROWD_LIMIT=0: k6 không gửi lại khi bị từ chối, và số cũ được đo khi chưa có giới hạn
CROWD_LIMIT=${CROWD_LIMIT:-0} SWEEPER_INTERVAL=1h SEAT_AVOID_ORPHANS=false RATE_LIMIT_ENABLED=false docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
for i in $(seq 1 60); do curl -sf "localhost:$APP_PORT/actuator/health" >/dev/null && break; sleep 1; done

psql() { docker compose exec -T postgres psql -U ticketing -d ticketing -Atq "$@"; }
redis() { docker compose exec -T redis redis-cli "$@"; }
cpu_us() { docker compose exec -T "$1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print $2}'; }
k6run() { # dừng cả script nếu k6 không chạy được hoặc báo vi phạm invariant
  local log; log=$(mktemp)
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 "$@" k6 run -q /scripts/waiting-room.js >"$log" 2>&1 \
    || { cat "$log" >&2; exit 1; }
  if grep -q 'level=error' "$log"; then grep -m5 'level=error' "$log" >&2; exit 1; fi
  grep '^{' "$log"; rm -f "$log"
}
cpu_of() { # chạy lệnh, in thêm CPU đã dùng của app và Redis
  local a0 r0; a0=$(cpu_us app); r0=$(cpu_us redis)
  "$@"
  echo "    CPU app $((($(cpu_us app) - a0) / 1000)) ms, redis $((($(cpu_us redis) - r0) / 1000)) ms"
}

# Dọn hold quá hạn của các lần chạy trước tranh đĩa với phép đo. SWEEPER_INTERVAL=1h: chỉ dọn một lần lúc khởi động.
overdue() { psql -c "select count(*) from hold where status = 'ACTIVE' and expires_at < to_timestamp($t_start)"; }
for i in $(seq 1 120); do [ "$(overdue)" = 0 ] && break; sleep 5; done
[ "$(overdue)" = 0 ] || { echo "sweeper chưa dọn xong hold quá hạn" >&2; exit 1; }
last_perf=$(psql -c "select coalesce(max(id), 0) from performance")
echo "warm-up"; for m in direct queued direct; do k6run -e MODE=$m -e USERS=3000 -e ADMIT=2000 >/dev/null; done
for r in $(seq 1 "$ROUNDS"); do
  for m in direct queued; do cpu_of k6run -e MODE=$m -e OUT="$BATCH/$m-$r.json"; done
done

echo "500.000 người trong 60 giây"
mem0=$(redis info memory | tr -d '\r' | awk -F: '/^used_memory:/ {print $2}')
cpu_of k6run -e MODE=arrive -e OUT="$BATCH/arrive.json"
perf=$(python3 -c "import json;print(json.load(open('$OUT_DIR/arrive.json'))['performanceId'])")
mem1=$(redis info memory | tr -d '\r' | awk -F: '/^used_memory:/ {print $2}')
echo "    trong hàng: $(redis zcard "wr:{$perf}:queue"), Redis thêm $(((mem1 - mem0) / 1024 / 1024)) MB" | tee "$OUT_DIR/redis.txt"

echo "bốc thăm 500.000 người đăng ký"
psql -c "select pg_stat_statements_reset()" >/dev/null
phase=$(psql -c "delete from sale_phase where performance_id = $perf" -c "
  insert into sale_phase (performance_id, kind, starts_at, ends_at, per_user_limit, registration_ends_at, winner_count, lottery_seed)
  values ($perf, 'VERIFIED_FAN', now() + interval '1 day', now() + interval '2 days', 4, now() + interval '1 hour', 50000, sha256('bench'))
  returning id")
psql -c "insert into sale_phase_registration (sale_phase_id, user_id, device_id) select $phase, g, 'device-' || g / 2 from generate_series(1, 500000) g" \
     -c "analyze sale_phase_registration" -c "update sale_phase set registration_ends_at = now() where id = $phase"
until docker compose --profile app logs app 2>&1 | grep -q "winners for sale phase $phase$"; do sleep 1; done
psql -c "select 'trúng: ' || rows || ', câu bốc thăm mất ' || round(max_exec_time) || ' ms' from pg_stat_statements
         where query ilike 'insert into sale_phase_access%' and rows > 0" | tee "$OUT_DIR/draw.txt"
docker compose --profile app stop app >/dev/null 2>&1
# phòng chờ còn đó thì app tick mãi
for p in $(psql -c "delete from waiting_room where performance_id > $last_perf returning performance_id"); do
  redis del "wr:{$p}:queue" "wr:{$p}:active" "wr:{$p}:meta" >/dev/null
done
