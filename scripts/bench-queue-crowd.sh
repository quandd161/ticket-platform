#!/usr/bin/env bash
# 500.000 người đang ở trong phòng chờ cùng hỏi: trước giờ mở, đúng giờ mở, rồi chờ tới lượt (ADR-0014). Project riêng, chỉ chạy
# gateway + queue + Redis + Postgres, xoá khi xong. So hai bản code: chạy script này ở hai worktree.
#   LABEL=after scripts/bench-queue-crowd.sh            mọi người đã ở trong hàng từ trước (~4,5 phút)
#   ARRIVE="-60:0 -30:0 -30:30" scripts/bench-queue-crowd.sh   mọi người vào hàng trong khoảng đó, tính bằng giây so với giờ mở (~3 phút mỗi khoảng)
#   REPLICAS="3 2 1" QUEUE_CPUS=1 ...                   lặp lại mỗi khoảng với từng số instance queue
#   VUS=3000 QUEUE_CPUS=0.25 QUEUE_ASKS_PER_SECOND=750 ...   bấy nhiêu request cùng lúc (mặc định 500): hơn 1.000 mỗi instance là quá tải.
#                                                      Ít CPU thì phải hạ QUEUE_ASKS_PER_SECOND theo compose.yaml, mặc định ở đây là cho 2 CPU
#   FAULTS=1 REPLICAS=3 ARRIVE="-60:0" ...              dừng hẳn hoi, giết, rồi treo từng instance trong lúc đo
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL=${LABEL:-after} USERS=${USERS:-500000} ADMIT=${ADMIT:-500} SECONDS_=${SECONDS_:-120} K6_CPUS=${K6_CPUS:-4}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-queue-crowd}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
export COMPOSE_PROJECT_NAME=ticketing-crowd QUEUE_CPUS=${QUEUE_CPUS:-2} QUEUE_JVM_CPUS=${QUEUE_JVM_CPUS:-${QUEUE_CPUS:-2}} QUEUE_ASKS_PER_SECOND=${QUEUE_ASKS_PER_SECOND:-5000}
export POSTGRES_PORT=58711 REDIS_PORT=58712 REDPANDA_PORT=58713 GATEWAY_PORT=58714
PERF=1 LEAD=45 ARRIVE=${ARRIVE:-} REPLICAS=${REPLICAS:-1} FAULTS=${FAULTS:-}
export QUEUE_REPLICAS=${REPLICAS%% *}
url="localhost:$GATEWAY_PORT/api"
redis() { docker compose exec -T redis redis-cli -n 1 "$@" | tr -d '\r'; }
cpu_file() { local c; for c in $(docker compose ps -q "$1"); do echo "/sys/fs/cgroup/system.slice/docker-$c.scope/cpu.stat"; done; }
cpu_s() { cat "$@" 2>/dev/null | awk '/^usage_usec/ {n += $2} END {printf "%.2f ", n / 1e6}'; }
sample() { # mỗi giây một dòng: giây so với giờ mở, CPU-giây đã dùng của queue (mọi instance), gateway, redis
  local q g r; q=$(cpu_file queue) g=$(cpu_file gateway) r=$(cpu_file redis)
  while :; do echo "$(($(date +%s) - opens)) $(cpu_s $q)$(cpu_s $g)$(cpu_s $r)"; sleep 1; done
}
until_s() { while [ "$(date +%s)" -lt $((opens + $1)) ]; do sleep 0.2; done; }
back() { until curl -s -m 1 -o /dev/null "$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$1"):8080/actuator/health"; do sleep 0.5; done; echo "$(($(date +%s) - opens)) $1 trả lời lại"; }
faults() {
  local q=ticketing-crowd-queue
  until_s -40; echo "-40 dừng hẳn hoi $q-1"; docker stop $q-1 >/dev/null; docker start $q-1 >/dev/null; back $q-1
  until_s 5; echo "5 giết $q-2"; docker kill $q-2 >/dev/null; until_s 12; docker start $q-2 >/dev/null; back $q-2
  until_s 45; echo "45 treo $q-3"; docker pause $q-3 >/dev/null; until_s 60; docker unpause $q-3 >/dev/null; echo "60 hết treo $q-3"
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
    -e OPENS_AT="${opens}000" -e LEAD=$LEAD -e SECONDS="$2" -e VUS="${VUS:-500}" -e OUT="$BATCH/$1" ${window:+-e ARRIVE_FROM="${window%:*}" -e ARRIVE_TO="${window#*:}"} /scripts/queue-crowd.js >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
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
  opens=$(($(date +%s) + LEAD + 11)); room "$opens"; sleep 3   # instance khác đọc lại cấu hình phòng mỗi 2 giây
  if [ -z "$window" ]; then seed >/dev/null; else empty; fi
  while [ "$(date +%s)" -lt $((opens - LEAD)) ]; do sleep 0.2; done
}
report() { # $1 = nhãn
python3 - "$OUT_DIR" "$1" <<'PY'
import json, sys
out, label = sys.argv[1:]
r = json.load(open(f"{out}/{label}.json"))
cpu = {int(l.split()[0]): list(map(float, l.split()[1:])) for l in open(f"{out}/{label}-cpu.txt") if len(l.split()) == 4}
print("  giây | vào/s  riêng/s  tiến độ/s  lỗi/s (đã ở trong hàng)  chờ p99/max ms | CPU queue gateway redis")
for b in r["timeline"]:
    t, n = b["from"], r["step"]
    a, z = cpu.get(t), cpu.get(t + n)
    used = "  ".join(f"{(y - x) / n:5.2f}" for x, y in zip(a, z)) if a and z else ""
    print(f"{t:6} | {b['join'] / n:5.0f} {b['personal'] / n:7.0f} {b['progress'] / n:9.0f} {b['failed'] / n:6.0f} ({b['refused'] / n:.0f}) {(b['delay_ms'] or {}).get('p(99)', 0):8.0f}/{(b['delay_ms'] or {}).get('max', 0):<6.0f} | {used}")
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
  local f=""; [ -z "$FAULTS" ] || { faults > "$OUT_DIR/$1-faults.txt" & f=$!; }
  crowd "$1.json" "$SECONDS_"
  kill "$sampler"; wait "$sampler" 2>/dev/null || true
  [ -z "$f" ] || { wait "$f"; cat "$OUT_DIR/$1-faults.txt"; }
  echo "== $1: đã cho vào $(redis hget "wr:{$PERF}:meta" admitted), OOM/khởi động lại queue: $(docker inspect -f '{{.State.OOMKilled}}/{{.RestartCount}}' $(docker compose ps -q queue) | xargs), CPU-giây từng instance từ lúc bật: $(for x in $(cpu_file queue); do cpu_s "$x"; done)"
  grep -o 'msg="mất[^"]*' "$OUT_DIR/.k6.log" | cut -c6- | sed -n '1,50p' > "$OUT_DIR/$1-late.txt" || rm -f "$OUT_DIR/$1-late.txt"
  report "$1"
}
hot() { for c in $(docker compose ps -q queue); do docker update --cpus "$1" "$c" >/dev/null; done; }
hot 2; window=""; start; VUS=500 crowd .warmup.json 15; hot "$QUEUE_CPUS"   # chạy nóng JVM, với nhiều CPU: 0,25 CPU thì vài phút mới biên dịch xong
for n in $REPLICAS; do
  suffix=""; [ "$REPLICAS" = 1 ] || { suffix="-x$n"; docker compose --profile split up -d --no-deps --no-recreate --scale queue="$n" queue >/dev/null 2>&1; sleep 6; }   # gateway hỏi lại DNS mỗi 5 giây
  if [ -z "$ARRIVE" ]; then window="" LEAD=45; measure "$LABEL$suffix"; fi
  for window in $ARRIVE; do LEAD=$((5 - ${window%:*})); measure "$LABEL-arrive${window/:/to}$suffix"; done
done
# Dòng "upstream_failure queue" (từ chối vì hết chỗ) chỉ là 1/1000 số lượt thật
docker compose logs --no-log-prefix gateway 2>&1 | grep -E '\[(error|crit|alert)\]|upstream_failure' | sed -E 's/^.*#[0-9]+: (\*[0-9]+ )?//; s/, (client|request):.*//; s/^.*(upstream_failure)/\1/; s/[0-9.]+:8080/instance/g; s/ \| [^|]* s \|/ |/' | sort | uniq -c | sort -rn | head -5 || true
rm -f "$OUT_DIR"/.[a-z]*
