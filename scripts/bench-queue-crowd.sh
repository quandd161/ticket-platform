#!/usr/bin/env bash
# 500.000 người đang ở trong phòng chờ cùng hỏi: trước giờ mở, đúng giờ mở, rồi chờ tới lượt (ADR-0014). Project riêng, chỉ chạy
# gateway + queue + Redis + Postgres, xoá khi xong. So hai bản code: chạy script này ở hai worktree.
#   LABEL=after scripts/bench-queue-crowd.sh            mọi người đã ở trong hàng từ trước (~4,5 phút)
#   ARRIVE="-60:0 -30:0 -30:30" scripts/bench-queue-crowd.sh   mọi người vào hàng trong khoảng đó, tính bằng giây so với giờ mở (~3 phút mỗi khoảng)
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL=${LABEL:-after} USERS=${USERS:-500000} ADMIT=${ADMIT:-500} SECONDS_=${SECONDS_:-120} K6_CPUS=${K6_CPUS:-4}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-queue-crowd}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
export COMPOSE_PROJECT_NAME=ticketing-crowd QUEUE_CPUS=${QUEUE_CPUS:-2} QUEUE_JVM_CPUS=${QUEUE_JVM_CPUS:-2} QUEUE_ASKS_PER_SECOND=${QUEUE_ASKS_PER_SECOND:-5000}
export POSTGRES_PORT=58711 REDIS_PORT=58712 REDPANDA_PORT=58713 GATEWAY_PORT=58714
PERF=1 LEAD=45 ARRIVE=${ARRIVE:-}
url="localhost:$GATEWAY_PORT/api"
redis() { docker compose exec -T redis redis-cli -n 1 "$@" | tr -d '\r'; }
cpu_file() { echo "/sys/fs/cgroup/system.slice/docker-$(docker compose ps -q "$1").scope/cpu.stat"; }
sample() { # mỗi giây một dòng: giây so với giờ mở, CPU-giây đã dùng của queue, gateway, redis
  local q g r; q=$(cpu_file queue) g=$(cpu_file gateway) r=$(cpu_file redis)
  while :; do
    echo "$(($(date +%s) - opens)) $(awk 'FNR == 1 {printf "%.2f ", $2 / 1e6}' "$q" "$g" "$r")"; sleep 1
  done
}
room() { # $1 = giờ mở (epoch giây)
  curl -sf -X PUT "$url/admin/performances/$PERF/waiting-room" -H 'Content-Type: application/json' \
    -d "{\"opensAt\":\"$(date -u -d "@$1" +%FT%TZ)\",\"admitPerSecond\":$ADMIT,\"maxActive\":1000000,\"passTtlSeconds\":300}"
}
empty() { redis del "wr:{$PERF}:queue" "wr:{$PERF}:active" "wr:{$PERF}:meta" >/dev/null; }
seed() { # điểm rải đều trong [0, 1) như lúc vào trước giờ mở
  empty
  redis eval "for i = 1, ARGV[1] do redis.call('ZADD', KEYS[1], string.format('%.9f', i * 0.6180339887498949 % 1), i) end return redis.call('ZCARD', KEYS[1])" \
    1 "wr:{$PERF}:queue" "$USERS"
}
crowd() { # $1 = file kết quả, $2 = số giây sau giờ mở
  docker run --rm --name ticketing-crowd-k6 --network ticketing-crowd_default --cpus "$K6_CPUS" -u "$(id -u):$(id -g)" \
    -v "$PWD/k6:/scripts:ro" -v "$PWD/docs/benchmarks/raw:/results" grafana/k6:latest run -q -e BASE_URL=http://gateway:8080 -e USERS="$USERS" -e PERF=$PERF \
    -e OPENS_AT="${opens}000" -e LEAD=$LEAD -e SECONDS="$2" -e OUT="$BATCH/$1" ${window:+-e ARRIVE_FROM="${window%:*}" -e ARRIVE_TO="${window#*:}"} /scripts/queue-crowd.js >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
}
trap 'docker rm -f ticketing-crowd-k6 >/dev/null 2>&1; docker compose --profile split down -v >/dev/null 2>&1' EXIT

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q; docker compose --profile split build -q queue >/dev/null 2>&1
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
docker compose --profile split run --rm -T db-init >/dev/null 2>&1
docker compose --profile split up -d --no-deps queue gateway >/dev/null 2>&1
up=0; for _ in $(seq 90); do room $(($(date +%s) + 3600)) 2>/dev/null && { up=1; break; }; sleep 1; done
[ $up = 1 ] || { docker compose logs --tail 20 queue gateway >&2; exit 1; }

start() { # dời giờ mở trước rồi mới nạp người: phòng của lượt trước còn mở thì người mới nạp được cho vào ngay
  opens=$(($(date +%s) + LEAD + 8)); room "$opens"; if [ -z "$window" ]; then seed >/dev/null; else empty; fi
  while [ "$(date +%s)" -lt $((opens - LEAD)) ]; do sleep 0.2; done
}
report() { # $1 = nhãn
python3 - "$OUT_DIR" "$1" <<'PY'
import json, sys
out, label = sys.argv[1:]
r = json.load(open(f"{out}/{label}.json"))
cpu = {int(l.split()[0]): list(map(float, l.split()[1:])) for l in open(f"{out}/{label}-cpu.txt") if len(l.split()) == 4}
print("  giây | vào/s  riêng/s  tiến độ/s  lỗi/s | CPU queue gateway redis")
for b in r["timeline"]:
    t, n = b["from"], r["step"]
    a, z = cpu.get(t), cpu.get(t + n)
    used = "  ".join(f"{(y - x) / n:5.2f}" for x, y in zip(a, z)) if a and z else ""
    print(f"{t:6} | {b['join'] / n:5.0f} {b['personal'] / n:7.0f} {b['progress'] / n:9.0f} {b['failed'] / n:6.0f} | {used}")
fmt = lambda s: "-" if not s else f"p50 {s['med']:.0f} p99 {s['p(99)']:.0f} max {s['max']:.0f}"
for p in r["delay_ms"]:
    print(f"{p}: chờ câu trả lời (ms) {fmt(r['delay_ms'][p])} | riêng HTTP {fmt(r['http_ms'][p])}")
if r["join_delay_ms"]: print(f"vào hàng: chờ (ms) {fmt(r['join_delay_ms'])}, {r['join_delay_ms']['count']} người")
print(f"biết số thứ tự sau giờ mở (s): {fmt(r['ticket_after_s'])}, {r['ticket_after_s']['count'] if r['ticket_after_s'] else 0} người")
print(f"mất bao nhiêu giây của pass: {fmt(r['pass_lost_s'])}, {r['admitted']} người cầm pass")
PY
}
measure() { # $1 = nhãn
  sleep 5; start
  sample > "$OUT_DIR/$1-cpu.txt" & sampler=$!
  crowd "$1.json" "$SECONDS_"
  kill "$sampler"; wait "$sampler" 2>/dev/null || true
  echo "== $1: đã cho vào $(redis hget "wr:{$PERF}:meta" admitted), OOM/khởi động lại queue: $(docker inspect -f '{{.State.OOMKilled}} {{.RestartCount}}' "$(docker compose ps -q queue)")"
  grep -o 'msg="mất[^"]*' "$OUT_DIR/.k6.log" | cut -c6- > "$OUT_DIR/$1-late.txt" || rm -f "$OUT_DIR/$1-late.txt"
  report "$1"
}
window=""; start; crowd .warmup.json 15   # chạy nóng JVM
if [ -z "$ARRIVE" ]; then measure "$LABEL"; fi
for window in $ARRIVE; do LEAD=$((5 - ${window%:*})); measure "$LABEL-arrive${window/:/to}"; done
docker compose logs --no-log-prefix gateway 2>&1 | grep -E '\[(error|crit|alert)\]' | sed -E 's/^.*#[0-9]+: (\*[0-9]+ )?//; s/, (client|request):.*//' | sort | uniq -c | sort -rn | head -5 || true
rm -f "$OUT_DIR"/.[a-z]*
