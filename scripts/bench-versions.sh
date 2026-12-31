#!/usr/bin/env bash
# Bản đang có so với một commit cũ, chạy xen kẽ trong cùng một batch: những gì thêm vào từ đó tới nay có làm chậm đường chính không?
#   OLD=ea78156 scripts/bench-versions.sh        # 3 vòng, ~5 phút mỗi bản mỗi vòng
#   STEPS="hold gate" ROUNDS=1 OLD=HEAD~1 scripts/bench-versions.sh
# Mỗi lượt là một app mới (JVM và DB mới, chiến lược mặc định), làm nóng rồi đi qua các bước:
#   hold      giữ vé đứng với token thật, 200 người cùng lúc (hai lần)
#   seats     10.000 người tranh 200 ghế, 3 phòng
#   pay       1.500 lượt mua tới lúc trả tiền, webhook trùng, trễ, mất
#   gate      phát 20.000 vé rồi quét trong 30 giây, 10% máy quét offline
#   arrive    8.334 người mỗi giây vào phòng chờ trong 20 giây
# Script k6 lấy từ bản đang có, nên API mà nó gọi phải có ở cả hai bản. Dùng DB riêng bench_app và Redis DB 14, xoá khi xong. Dừng app nếu đang chạy.
# Kết quả: docs/benchmarks/raw/<BATCH>/<bản>-<bước>-<vòng>.json và bảng tổng hợp (xem scripts/bench_versions_summary.py).
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080} JWT_SECRET=bench-only-jwt-key-bench-only-jwt-key
OLD=$(git rev-parse --short "${OLD:?OLD=<commit để so>}")
ROUNDS=${ROUNDS:-3}
STEPS=${STEPS:-"hold seats pay gate arrive"}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-versions}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
IMAGE=ticketing-app

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
now_ms() { date +%s%3N; }
api() { curl -sf "localhost:$APP_PORT$1"; }
k6run() { local script=$1; shift; docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 "$@" k6 run -q "/scripts/$script" >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; return 1; }; }
merge() { python3 - "$OUT_DIR/$1" "$2" <<'PY'
import json, os, sys
f, extra = sys.argv[1:]
r = json.load(open(f)) if os.path.exists(f) else {}
r.update(json.loads(extra)); json.dump(r, open(f, "w"), indent=1, ensure_ascii=False)
PY
}
clean() {
  docker compose --profile app stop app >/dev/null 2>&1
  DB=postgres sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb >/dev/null
  for t in $(docker compose exec -T redpanda rpk topic list | awk '$1 ~ /^bench-/ {print $1}'); do docker compose exec -T redpanda rpk topic delete "$t" >/dev/null; done
}
fresh() { # $1 = old | new
  clean; DB=postgres sql -c "create database bench_app"
  docker tag "$IMAGE:bench-$1" "$IMAGE:latest"
  # Ghế lẻ bị từ chối chỉ có ở bản mới, và người trong bài đo chọn ghế ngẫu nhiên. CROWD_LIMIT=0: k6 không gửi lại khi bị từ chối
  CROWD_LIMIT=0 SEAT_AVOID_ORPHANS=false HOLD_TTL=1h NOTIFICATION_RATE=2000 APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX="bench-app-$(date +%s)." \
    docker compose --profile app up -d --no-build --force-recreate app >/dev/null 2>&1
  for _ in $(seq 90); do api "/api/events?limit=1" >/dev/null && return; sleep 1; done; echo "app không khởi động" >&2; exit 1
}

hold() { k6run oversell-ga.js -e JWT_SECRET="$JWT_SECRET" -e TICKETS="${2:-60000}" -e REQUESTS="${2:-50000}" -e STRATEGY="$ver" -e OUT="$BATCH/$1"; }
seats() { k6run seats.js -e MODE=pick -e LABEL="$ver" -e USERS="${2:-10000}" -e OUT="$BATCH/$1"; }
pay() {
  k6run payment-storm.js -e ORDERS="${2:-1500}" -e WEBHOOK_DELAY_MS=10000 -e OUT="$BATCH/$1"
  local perf; perf=$(python3 -c "import json;print(json.load(open('$OUT_DIR/$1'))['performanceId'])")
  for _ in $(seq 240); do
    [ "$(sql -c "select count(*) from payment p join orders o on o.id = p.order_id where o.performance_id = $perf and p.status in ('INITIATED', 'RECEIVED', 'REFUND_PENDING')")" = 0 ] && break; sleep 0.5
  done
  merge "$1" "{\"db\": $(sql -c "select json_build_object('paid', (select count(*) from orders where performance_id = $perf and paid_at is not null), 'unfinished',
      (select count(*) from payment p join orders o on o.id = p.order_id where o.performance_id = $perf and p.status in ('INITIATED', 'RECEIVED', 'REFUND_PENDING')))"),
    \"sqlViolations\": $(cat scripts/check-invariants.sql scripts/check-invariants-payment.sql | sql -v perf="$perf" -f - | grep -vc '^---' || true)}"
}
gate() {
  local orders=${2:-5000} secs=${3:-30} perf t0 issue_ms cpu
  perf=$(docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e CAPACITY=$((orders * 4 + 100)) k6 run -q /scripts/ga-setup.js 2>/dev/null | grep -oE '"performanceId":[0-9]+' | cut -d: -f2)
  sql -v perf="$perf" -v orders="$orders" -f - < scripts/seed-paid-orders.sql; t0=$(now_ms)
  while [ "$(sql -c "select exists (select 1 from orders where status = 'PAID')")" = t ]; do sleep 0.1; done; issue_ms=$(($(now_ms) - t0))
  while [ "$(sql -c "select exists (select 1 from notification where status = 'PENDING')")" = t ]; do sleep 0.3; done
  sql -c "select qr from ticket where performance_id = $perf order by id" > "$OUT_DIR/.qrs.txt"
  cpu=$(cpu_ms app); local pg; pg=$(cpu_ms postgres)
  k6run gate.js -e PERF="$perf" -e QRS="$BATCH/.qrs.txt" -e SECONDS="$secs" -e OUT="$BATCH/$1"
  merge "$1" "{\"issueMs\": $issue_ms, \"scanCpuMs\": {\"app\": $(($(cpu_ms app) - cpu)), \"postgres\": $(($(cpu_ms postgres) - pg))},
    \"report\": $(api "/api/admin/performances/$perf/gate-report" | python3 -c 'import json,sys; r=json.load(sys.stdin); r["incidents"]=len(r["incidents"]); print(json.dumps(r))')}"
}
arrive() { k6run waiting-room.js -e MODE=arrive -e SECONDS="${2:-20}" -e OUT="$BATCH/$1"; }

measure() { # $1 = bước, $2 = tên file
  python3 scripts/bench_fsync.py wait
  local a p r probe; a=$(cpu_ms app); p=$(cpu_ms postgres); r=$(cpu_ms redis)
  python3 scripts/bench_fsync.py > "$OUT_DIR/.host.json" & probe=$!
  "$1" "$2" || { kill $probe; echo "LỖI: $2" >&2; exit 1; }
  kill $probe; wait $probe || true
  merge "$2" "{\"cpuMs\": {\"app\": $(($(cpu_ms app) - a)), \"postgres\": $(($(cpu_ms postgres) - p)), \"redis\": $(($(cpu_ms redis) - r))}, \"host\": $(cat "$OUT_DIR/.host.json")}"
}

docker compose up -d --wait postgres redis redpanda prometheus >/dev/null 2>&1
echo "build hai bản: $OLD và $(git describe --always --dirty)"
tree=$(mktemp -d)
trap 'clean; rm -f "$OUT_DIR"/.[a-z]*; git worktree remove --force "$tree" 2>/dev/null; docker tag $IMAGE:bench-new $IMAGE:latest 2>/dev/null; docker rmi $IMAGE:bench-old $IMAGE:bench-new >/dev/null 2>&1' EXIT
git worktree add -q --detach "$tree" "$OLD"
(cd "$tree" && ./gradlew bootJar -q && docker build -q -t "$IMAGE:bench-old" . >/dev/null)
./gradlew bootJar -q && docker build -q -t "$IMAGE:bench-new" . >/dev/null
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
echo "{\"old\": \"$OLD\", \"new\": \"$(git describe --always --dirty)\"}" > "$OUT_DIR/versions.json"

for round in $(seq "$ROUNDS"); do
  order="old new"; [ $((round % 2)) = 0 ] && order="new old"
  for ver in $order; do
    fresh "$ver"; t0=$(date +%s)
    # JVM 2 CPU biên dịch hàng phút: cho mượn CPU lúc làm nóng
    docker update --cpus 6 ticketing-app-1 >/dev/null
    for step in $STEPS; do
      case $step in hold) hold .warm.json 40000 ;; seats) seats .warm.json 3000 ;; pay) k6run payment-storm.js -e ORDERS=1000 -e WEBHOOK_DELAY_MS=1000 -e DROP_RATE=0 -e OUT="$BATCH/.warm.json" ;;
        gate) gate .warm.json 1000 8 ;; arrive) arrive .warm.json 5 ;; esac
    done
    docker update --cpus 2 ticketing-app-1 >/dev/null
    for step in $STEPS; do
      measure "$step" "$ver-$step-$round.json"
      [ "$step" != hold ] || measure hold "$ver-hold-$round.2.json"
    done
    echo "vòng $round, bản $ver: $(($(date +%s) - t0))s"
  done
done
python3 scripts/bench_versions_summary.py "$OUT_DIR"
