#!/usr/bin/env bash
# Redis đầy vì hold thì bao lâu sau bán lại được (ADR-0027)? Project riêng với Redis nhỏ, xoá khi xong (~3 phút). So hai bản code: chạy script này ở hai worktree.
#   LABEL=after scripts/bench-redis-release.sh
# 60 khách giữ vé rồi trả lại liên tục trong SECONDS_ giây, nghỉ REST giây, rồi mua tiếp 10 giây.
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL=${LABEL:-after} SECONDS_=${SECONDS_:-75} REST=${REST:-75}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-redis-release}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
export COMPOSE_PROJECT_NAME=ticketing-release REDIS_MEMORY=${REDIS_MEMORY:-128m} GA_STRATEGY=V3_REDIS_KAFKA
export POSTGRES_PORT=58701 REDIS_PORT=58702 REDPANDA_PORT=58703 APP_PORT=58704
redis() { docker compose exec -T redis redis-cli "$@" | tr -d '\r'; }
sample() { # mỗi giây một dòng: giây, MB đã dùng, số key
  local t0; t0=$(date +%s)
  while :; do echo "$(($(date +%s) - t0)) $(redis info memory | awk -F: '$1 == "used_memory" {print $2 / 1048576}') $(redis dbsize)"; sleep 1; done
}
k6run() { docker compose --profile loadtest run --rm -q -T --no-deps -e BASE_URL=http://app:8080 "$@" k6 run -q /scripts/redis-release.js >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }; }
field() { python3 -c "import json, sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])" "$OUT_DIR/.$1.json" "$2"; }
trap 'docker compose --profile app --profile loadtest down -v >/dev/null 2>&1' EXIT

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q; docker compose --profile app build -q app >/dev/null 2>&1
docker compose --profile app up -d app >/dev/null 2>&1
for _ in $(seq 90); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && break; sleep 1; done
sample > "$OUT_DIR/$LABEL-memory.txt" & sampler=$!
k6run -e SECONDS="$SECONDS_" -e OUT="$BATCH/.load.json"
perf=$(field load performanceId) ga=$(field load gaInventoryId)
sleep "$REST"
k6run -e SECONDS=10 -e OUT="$BATCH/.again.json" -e PERF="$perf" -e GA="$ga" -e FIRST_USER=100000000
kill "$sampler"; wait "$sampler" 2>/dev/null || true
for _ in $(seq 60); do inv=$(curl -s "localhost:$APP_PORT/api/admin/invariants/$perf"); [[ $inv == *'"ok":true'* && $(redis hget "ga:$ga" unsettled) = 0 ]] && break; sleep 1; done
python3 - "$OUT_DIR" "$LABEL" "$inv" <<'PY'
import json, sys
out, label, inv = sys.argv[1:]
load, again = (json.load(open(f"{out}/.{n}.json")) for n in ("load", "again"))
mem = [tuple(map(float, l.split())) for l in open(f"{out}/{label}-memory.txt") if len(l.split()) == 3]
r = dict(label=label, load=load, again=again, peakMb=round(max(m[1] for m in mem), 1), endMb=round(mem[-1][1], 1), invariantsOk=json.loads(inv)["ok"])
json.dump(r, open(f"{out}/{label}.json", "w"), indent=1)
print(f"{label}: nhận {load['accepted']} hold, từ chối {load['full']} (lỗi khác {load['other']}) | sau khi nghỉ: nhận {again['accepted']}, từ chối {again['full']} | RAM đỉnh {r['peakMb']} MB, cuối {r['endMb']} MB | invariant {r['invariantsOk']}")
PY
rm -f "$OUT_DIR"/.[a-z]*
