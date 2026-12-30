#!/usr/bin/env bash
# Monolith (cấu hình mặc định) với hàng nghìn người cùng gửi request, mỗi người một kết nối, trong lúc 30 người mỗi giây mua trọn vẹn. Không có gateway đứng trước.
# Project riêng, xoá khi xong. Mỗi lượt ~1 phút, cộng ~2 phút dựng và làm nóng JVM.
#   RUNS="hold:2000 browse:5000"   hold = đám đông giữ vé, browse = đám đông xem sự kiện; số = bao nhiêu người. App chết thì được dựng lại và làm nóng lại trước lượt sau
#   LABEL=   tên trong kết quả;    APP_ENV="A=1 B=2"   biến môi trường thêm cho app, đổi được theo từng lượt: RUNS="hold:2000:A=1", ví dụ CROWD_LIMIT=0,MEMBERS_LIMIT=0 để bỏ giới hạn (ADR-0016 mục 12)
set -euo pipefail
cd "$(dirname "$0")/.."
RUNS=${RUNS:-hold:500 browse:500 hold:2000 browse:2000 hold:5000 browse:5000} LABEL=${LABEL:-now} SECONDS_=${SECONDS_:-30} BUYS=${BUYS:-30}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-monolith-crowd}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
export COMPOSE_PROJECT_NAME=ticketing-mono HOLD_TTL=1h GA_STRATEGY=${GA_STRATEGY:-V2B_COMMIT_TOGETHER}
# Dưới 32768: hệ điều hành không cấp các cổng này cho kết nối tạm, không thì lâu lâu app không mở được cổng
export POSTGRES_PORT=28731 REDIS_PORT=28732 REDPANDA_PORT=28733 APP_PORT=28734
APP=ticketing-mono-app-1 PG=ticketing-mono-postgres-1
k6() { # $1 = script, còn lại là các -e
  local s=$1; shift
  docker run --rm --name ticketing-mono-k6 --network ticketing-mono_default --cpus 2.5 --memory 7g -u "$(id -u):$(id -g)" -v "$PWD/k6:/scripts:ro" -v "$PWD/docs/benchmarks/raw:/results" \
    grafana/k6:latest run -q -e BASE_URL=http://app:8080 "$@" "/scripts/$s" 2>"$OUT_DIR/.k6.log" || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
}
field() { python3 -c 'import json, sys; print(json.loads(sys.argv[2])[sys.argv[1]])' "$1" "$2"; }
scope() { echo "/sys/fs/cgroup/system.slice/docker-$(docker inspect -f '{{.Id}}' "$1").scope"; }
cpu_s() { awk '/^usage_usec/ {printf "%.2f", $2 / 1e6; f = 1} END {if (!f) printf "0"}' "$(scope "$1")/cpu.stat" 2>/dev/null || printf 0; }
trap 'docker rm -f ticketing-mono-k6 >/dev/null 2>&1; docker compose --profile app down -v >/dev/null 2>&1' EXIT
crowd() { # $1 = hold/browse, $2 = số người, $3 = số giây, $4 = file kết quả
  local ids; ids=$(k6 ga-setup.js | grep '^{'); perf=$(field performanceId "$ids")
  k6 crowd.js -e TARGET="$1" -e CROWD="$2" -e BUYS="$BUYS" -e SECONDS="$3" -e PERF="$perf" -e GA="$(field gaInventoryId "$ids")" -e LABEL="mono-$(date +%s)" -e OUT="$BATCH/$4"
}
up() { # app mới, làm nóng với 4 CPU rồi trả về 2
  printf 'services:\n  app:\n    environment:\n      BENCH: "1"\n' > "$OUT_DIR/.env.yaml"
  local kv; for kv in $1; do printf '      %s: "%s"\n' "${kv%%=*}" "${kv#*=}" >> "$OUT_DIR/.env.yaml"; done
  docker compose -f compose.yaml -f "$OUT_DIR/.env.yaml" --profile app up -d --force-recreate --no-deps app >"$OUT_DIR/.up.log" 2>&1 || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }; docker update --cpus 4 $APP >/dev/null
  for _ in $(seq 120); do curl -sf -m 2 -o /dev/null "localhost:$APP_PORT/api/events?limit=1" && break; sleep 1; done
  crowd hold 150 15 .warm.json; crowd browse 150 10 .warm.json; docker update --cpus 2 $APP >/dev/null; now=$1
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q; docker compose --profile app build -q app >/dev/null 2>&1
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
now=-
for run in $RUNS; do
  IFS=: read -r target n extra <<< "$run"; env="${APP_ENV:-}${extra:+ ${extra//,/ }}"
  { [ "$env" = "$now" ] && [ "$(docker inspect -f '{{.State.Running}} {{.RestartCount}}' $APP)" = "true 0" ]; } || up "$env"
  f=$LABEL${extra:+-${extra//[^A-Za-z0-9]/_}}-$target-$n; while [ -e "$OUT_DIR/$f.json" ]; do f=$f-lai; done; f=$f.json
  python3 scripts/bench_fsync.py wait; python3 scripts/bench_fsync.py > "$OUT_DIR/.fsync.json" & fsync=$!
  r0=$(docker inspect -f '{{.RestartCount}}' $APP); began=$(date +%s); a0=$(cpu_s $APP) p0=$(cpu_s $PG); crowd "$target" "$n" "$SECONDS_" "$f"; a1=$(cpu_s $APP) p1=$(cpu_s $PG); kill $fsync; wait $fsync || true
  state=$(docker inspect -f '{{.State.Running}} {{.State.ExitCode}} {{.State.OOMKilled}}' $APP); oom=$(docker logs $APP 2>&1 | grep -c 'Terminating due to java.lang.OutOfMemoryError' || true)
  killed=$(docker events --since "$began" --until "$(date +%s)" --filter container=$APP --filter event=oom --format x | wc -l)   # sau khi tự bật lại thì OOMKilled không còn ghi lần trước
  mem=$(awk '{printf "%.0f", $1 / 1048576}' "$(scope $APP)/memory.peak" 2>/dev/null || echo 0); ok=null
  if [ "${state%% *}" = true ]; then for _ in $(seq 60); do ok=$(curl -s -m 5 "localhost:$APP_PORT/api/admin/invariants/$perf" | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin)["ok"]))' 2>/dev/null) || ok=null; [ "$ok" = true ] && break; sleep 1; done; fi
  python3 - "$OUT_DIR/$f" "$state" "$oom" "$mem" "$ok" "$a0 $a1 $p0 $p1" "$OUT_DIR/.fsync.json" "$(($(docker inspect -f '{{.RestartCount}}' $APP) - r0))" "$killed" <<'PY'
import json, sys
f, state, oom, mem, ok, cpu, fsync, restarts, killed = sys.argv[1:]; r = json.load(open(f)); c = list(map(float, cpu.split()))
r.update(appAlive=state.startswith("true"), appState=state, heapOom=int(oom), restarts=int(restarts), containerOom=int(killed), memPeakMb=int(mem or 0), invariantsOk=json.loads(ok), cpuS={"app": round(c[1] - c[0], 1) if c[1] > c[0] else None, "postgres": round(c[3] - c[2], 1)}, fsyncMs=json.load(open(fsync))); json.dump(r, open(f, "w"), indent=1)
t = lambda s: f"{s['med'] / 1000:.1f}/{s['p(99)'] / 1000:.1f}" if s else "-"
print(f"{f.split('/')[-1][:-5]}: xong mỗi giây {[round(b['ok'] / r['step']) for b in r['timeline']]}, lỗi mỗi giây {[round(b['failed'] / r['step']) for b in r['timeline']]}\n"
      f"   chờ p50/p99 (giây): đám đông {t(r['doneMs']['crowd'])}, giữ vé {t(r['doneMs']['hold'])}, checkout {t(r['doneMs']['checkout'])}, trả tiền {t(r['doneMs']['pay'])}, cả lượt mua {t(r['buyMs'])}\n"
      f"   mua xong {r['paid']}/{r['buyers']} (k6 bỏ {r['dropped']}), lỗi {r['failed']}\n"
      f"   app còn sống {r['appAlive']} (hết heap {oom}, hết RAM {killed}, tự bật lại {restarts} lần), RAM cao nhất {mem} MB, CPU-giây {r['cpuS']}, invariant {ok}, slowPct {r['fsyncMs']['slowPct']}", flush=True)
PY
done
rm -f "$OUT_DIR"/.[a-z]*
