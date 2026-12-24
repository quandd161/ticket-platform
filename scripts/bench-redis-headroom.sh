#!/usr/bin/env bash
# Redis được dùng bao nhiêu phần RAM của container thì ghi lại AOF không bị giết (ADR-0027)? Container riêng, xoá khi xong (~1 phút).
#   PERCENTS="50 60" MEMORY_MB="512 1536" ROUNDS=3 scripts/bench-redis-headroom.sh
# Nạp hold giống hệt v3 tới khi Redis từ chối (chưa bật AOF, để đĩa chậm không lẫn vào), rồi bật AOF: Redis fork và ghi lại toàn bộ, trong lúc các hold ngẫu nhiên
# bị sửa liên tục (xấu nhất: mỗi trang nhớ bị sửa thành hai bản).
set -euo pipefail
cd "$(dirname "$0")/.."
PERCENTS=${PERCENTS:-"50 60 70 80"} MEMORY_MB=${MEMORY_MB:-512} ROUNDS=${ROUNDS:-3}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-redis-headroom}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
PREFIX=ticketing-headroom
trap 'docker ps -aq --filter "name=^$PREFIX-" | xargs -r docker rm -f >/dev/null' EXIT
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"

FILL='local id = ARGV[1]
redis.call("INCRBY", "quota:1:" .. id, 1) redis.call("PEXPIRE", "quota:1:" .. id, 9e6)
redis.call("HSET", "hold:0197f3a2-7c1e-7000-8000-" .. id, "status", "ACTIVE", "ga", "1", "perf", "1", "qty", "1", "user", id, "key", "bench-1766561234-" .. id,
  "expires", "1766561834123", "created", "1766561234123", "phase", "1")
redis.call("PEXPIRE", "hold:0197f3a2-7c1e-7000-8000-" .. id, 4.2e6)
redis.call("SET", "idem:" .. id .. ":bench-1766561234-" .. id, "0197f3a2-7c1e-7000-8000-" .. id, "PX", 4.2e6)
return 1'
TOUCH='#!lua flags=allow-oom
for i = 1, 20 do local k = redis.call("RANDOMKEY") if string.sub(k, 1, 4) == "hold" then redis.call("HSET", k, "status", "RELEASED") end end return 1'

measure() { # $1 = %, $2 = MB, $3 = vòng
  local c="$PREFIX-$1-$2-$3" fill touch used holds anon peak=0 t0
  cli() { docker exec "$c" redis-cli "$@" 2>/dev/null | tr -d '\r' || true; }   # đã bị giết thì trả về rỗng
  docker run -d --name "$c" --cpus 1 -m "$2m" --memory-swap "$2m" redis:8-alpine redis-server --appendfsync everysec --save "" --maxmemory "$(($2 * $1 / 100))mb" >/dev/null
  until [ "$(cli ping)" = PONG ]; do sleep 0.2; done
  fill=$(cli script load "$FILL"); touch=$(cli script load "$TOUCH")
  for _ in $(seq 100); do [[ $(docker exec "$c" redis-benchmark -q -n 200000 -c 20 -P 32 -r 100000000 evalsha "$fill" 0 __rand_int__ 2>&1) != *OOM* ]] || break; done
  used=$(cli info memory | awk -F: '$1 == "used_memory" {print int($2 / 1048576)}'); holds=$(cli dbsize)
  docker exec -d "$c" redis-benchmark -q -n 100000000 -c 20 -P 4 evalsha "$touch" 0 2>/dev/null || true
  sleep 1; cli config set appendonly yes >/dev/null; t0=$(date +%s)
  while anon=$(docker exec "$c" awk '/^anon / {print int($2 / 1048576)}' /sys/fs/cgroup/memory.stat 2>/dev/null) && [ -n "$anon" ]; do
    [ "$anon" -le "$peak" ] || peak=$anon
    if [ $(($(date +%s) - t0)) -gt 60 ] || { [ $(($(date +%s) - t0)) -gt 2 ] && [[ $(cli info persistence) == *aof_rewrite_in_progress:0* ]]; }; then break; fi
    sleep 0.05
  done
  echo "{\"percent\": $1, \"memoryMb\": $2, \"round\": $3, \"holds\": $((${holds:-0} / 3)), \"usedMb\": ${used:-0}, \"peakMb\": $peak, \"peakPercent\": $((peak * 100 / $2)), \"oomKilled\": $(docker inspect -f '{{.State.OOMKilled}}' "$c"), \"alive\": $(docker inspect -f '{{.State.Running}}' "$c")}" | tee "$OUT_DIR/$1-$2-$3.json"
  docker rm -f "$c" >/dev/null
}
for memory in $MEMORY_MB; do for percent in $PERCENTS; do
  for round in $(seq "$ROUNDS"); do measure "$percent" "$memory" "$round" & done; wait
done; done
