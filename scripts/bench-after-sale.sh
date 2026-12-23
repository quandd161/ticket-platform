#!/usr/bin/env bash
# P6: sau khi bán. Kết quả: docs/benchmarks/raw/<BATCH>/
#   PART=gate     phát 40.000 vé cho 10.000 đơn đã trả tiền, rồi giờ mở cổng: 40 máy quét, 4 máy offline (~2 phút)
#   PART=notify   thư báo vé chen vào giữa một đợt nhắc hàng loạt, có và không có mức ưu tiên (~1 phút)
#   PART=voucher  nhiều người checkout bằng cùng một mã (v3, để chỗ nghẽn không nằm ở kho vé) (~2 phút)
# Dùng DB riêng bench_app và Redis DB 14, xoá khi xong. Dừng app và các service tách nếu đang chạy.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080}
PART=${PART:-"gate notify voucher"}
ORDERS=${ORDERS:-10000}
SECONDS_=${MEASURE_SECONDS:-60}
ROUNDS=${ROUNDS:-3}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-after-sale}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
k6run() { local script=$1; shift; docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 "$@" k6 run -q "/scripts/$script" >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
jit_ms() { # CPU của các luồng biên dịch JIT
  docker exec ticketing-app-1 bash -c 'for t in /proc/1/task/*; do s=$(<$t/stat) || continue; [[ $s == *"CompilerThre"* ]] && { r=(${s##*) }); echo $((r[11] + r[12])); }; done; true' 2>/dev/null \
    | awk '{n += $1} END {print n * 10}'
}
now_ms() { date +%s%3N; }
merge() { python3 - "$OUT_DIR/$1" "$2" <<'PY'
import json, os, sys
f, extra = sys.argv[1:]
r = json.load(open(f)) if os.path.exists(f) else {}
r.update(json.loads(extra)); json.dump(r, open(f, "w"), indent=2, ensure_ascii=False)
PY
}
clean() {
  docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1
  DB=ticketing sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb async >/dev/null
  for t in $(docker compose exec -T redpanda rpk topic list | awk '$1 ~ /^bench-/ {print $1}'); do docker compose exec -T redpanda rpk topic delete "$t" >/dev/null; done
}
fresh() { # $1 = chiến lược trừ kho, $2 = số thư mỗi giây
  clean; DB=ticketing sql -c "create database bench_app"
  GA_STRATEGY=$1 NOTIFICATION_RATE=$2 HOLD_TTL=1h APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX="bench-app-$(date +%s)." \
    docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
  for _ in $(seq 60); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && return; sleep 1; done; echo "app không khởi động" >&2; exit 1
}
post() { curl -sf -H 'Content-Type: application/json' -d "$2" "localhost:$APP_PORT$1"; }
new_performance() { # $1 = số vé; in id suất diễn
  local v e; v=$(post /api/admin/venues "{\"name\":\"Gate\",\"city\":\"HCM\",\"sections\":[{\"code\":\"GA\",\"name\":\"GA\",\"kind\":\"GA\",\"capacity\":$1}]}" | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
  e=$(post /api/admin/events '{"name":"Gate","organizer":"bench"}' | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
  local p; p=$(post /api/admin/performances "{\"eventId\":$e,\"venueId\":$v,\"startsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"priceZones\":[{\"code\":\"GA\",\"name\":\"GA\",\"price\":1500000,\"sectionCodes\":[\"GA\"]}]}" | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
  post "/api/admin/performances/$p/sale-phases" "{\"startsAt\":\"$(date -u -d '-1 min' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"perUserLimit\":4}" >/dev/null
  echo "$p"
}

gate() {
  fresh V2B_LOCK_LATE_PRECHECK 2000
  local round orders secs perf t0 issue_ms app0 pg0
  for round in warmup run; do
    if [ $round = warmup ]; then orders=2500 secs=20; else orders=$ORDERS secs=$SECONDS_; fi
    perf=$(new_performance $((orders * 4 + 100)))
    app0=$(cpu_ms app); pg0=$(cpu_ms postgres)
    sql -v perf="$perf" -v orders="$orders" -f - < scripts/seed-paid-orders.sql; t0=$(now_ms)
    while [ "$(sql -c "select exists (select 1 from orders where status = 'PAID')")" = t ]; do sleep 0.1; done
    issue_ms=$(($(now_ms) - t0)); local issue_cpu="\"issueCpuMs\": {\"app\": $(($(cpu_ms app) - app0)), \"postgresWithSeeding\": $(($(cpu_ms postgres) - pg0))}"
    while [ "$(sql -c "select exists (select 1 from notification where status = 'PENDING')")" = t ]; do sleep 0.5; done
    sql -c "select qr from ticket where performance_id = $perf order by id" > "$OUT_DIR/.qrs.txt"
    app0=$(cpu_ms app); pg0=$(cpu_ms postgres)
    k6run gate.js -e PERF="$perf" -e QRS="$BATCH/.qrs.txt" -e SECONDS=$secs -e OUT="$BATCH/gate-$round.json"
    merge "gate-$round.json" "{\"issueMs\": $issue_ms, $issue_cpu, \"scanCpuMs\": {\"app\": $(($(cpu_ms app) - app0)), \"postgres\": $(($(cpu_ms postgres) - pg0))},
      \"report\": $(curl -s "localhost:$APP_PORT/api/admin/performances/$perf/gate-report" | python3 -c 'import json,sys; r=json.load(sys.stdin); r["incidents"]=len(r["incidents"]); print(json.dumps(r))'),
      \"invariantsOk\": $(curl -s "localhost:$APP_PORT/api/admin/invariants/$perf" | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin)["ok"]))')}"
  done
  rm -f "$OUT_DIR/.qrs.txt" "$OUT_DIR/gate-warmup.json"
  python3 - "$OUT_DIR/gate-run.json" <<'PY'
import json, sys
r = json.load(open(sys.argv[1])); s = r["scanMs"]; x = r["results"]
print(f"phát {r['tickets']} vé trong {r['issueMs']/1000:.1f}s | quét online {r['onlineScans']} lượt/{r['seconds']}s p50/p99/max {s['med']:.1f}/{s['p(99)']:.1f}/{s['max']:.0f} ms, lô offline {r['syncBatchMs']['med']:.0f}/{r['syncBatchMs']['max']:.0f} ms")
print(f"  kết quả {x}\n  tính trước {r['expected']} | server: đã vào {r['report']['checkedIn']}, sự cố {r['report']['incidents']} | CPU {r['scanCpuMs']} | invariant {r['invariantsOk']}")
PY
}

notify() { # 10.000 thư nhắc đến hạn cùng lúc, tốc độ 500/giây; trong 10 giây đầu, mỗi giây có 10 thư báo vé
  fresh V2B_LOCK_LATE_PRECHECK 500
  local mode prio
  for mode in warmup priority fifo; do
    prio=0; [ $mode = fifo ] && prio=1
    sql -c "insert into notification (id, user_id, priority, dedup_key, subject, body, send_at)
            select gen_random_uuid(), n, 1, '$mode-bulk-' || n, 'nhắc', 'nội dung', now() from generate_series(1, 10000) n"
    for i in $(seq 10); do
      sql -c "insert into notification (id, user_id, priority, dedup_key, subject, body, send_at)
              select gen_random_uuid(), n, $prio, '$mode-ticket-$i-' || n, 'vé', 'nội dung', now() from generate_series(1, 10) n"; sleep 0.9
    done
    while [ "$(sql -c "select exists (select 1 from notification where status = 'PENDING')")" = t ]; do sleep 0.3; done
    [ $mode = warmup ] || merge "notify-$mode.json" "$(sql -c "select json_build_object('mode', '$mode',
        'ticketMails', (select json_build_object('sent', count(*), 'p50Ms', round((1000 * percentile_cont(0.5) within group (order by extract(epoch from sent_at - created_at)))::numeric), 'maxMs', round(1000 * max(extract(epoch from sent_at - created_at))))
                        from notification where dedup_key like '$mode-ticket-%' and status = 'SENT'),
        'bulk', (select json_build_object('sent', count(*), 'perSecond', round(count(*) / extract(epoch from max(sent_at) - min(sent_at)))) from notification where dedup_key like '$mode-%' and status = 'SENT'),
        'delivered', (select count(*) from mock_mail m join notification n on n.id = m.message_id where n.dedup_key like '$mode-%'))")"
    [ $mode = warmup ] || python3 -c "import json; print(json.load(open('$OUT_DIR/notify-$mode.json')))"
  done
}

voucher() {
  fresh V3_REDIS_KAFKA 200
  local r mode name pg0 app0 jit0 perf
  # JVM 2 CPU biên dịch hàng phút và chậm đi nhiều lần trong lúc đó: cho mượn CPU lúc warm-up. jitMs ở mỗi lượt cho biết đã nóng chưa.
  docker update --cpus 4 ticketing-app-1 >/dev/null
  for mode in none hot exhausted none hot; do k6run voucher.js -e MODE=$mode -e SECONDS="${WARMUP:-15}" -e OUT="$BATCH/.warm.json"; done
  docker update --cpus 2 ticketing-app-1 >/dev/null
  for r in $(seq "$ROUNDS"); do
    for mode in $([ $((r % 2)) = 1 ] && echo "none hot exhausted" || echo "exhausted hot none"); do
      name="voucher-$mode-$r.json"; pg0=$(cpu_ms postgres); app0=$(cpu_ms app); jit0=$(jit_ms)
      k6run voucher.js -e MODE=$mode -e SECONDS=10 -e OUT="$BATCH/$name"
      merge "$name" "{\"jitMs\": $(($(jit_ms) - jit0)), \"cpuMs\": {\"app\": $(($(cpu_ms app) - app0)), \"postgres\": $(($(cpu_ms postgres) - pg0))}}"
      perf=$(python3 -c "import json; print(json.load(open('$OUT_DIR/$name'))['performanceId'])")
      for _ in $(seq 20); do curl -s "localhost:$APP_PORT/api/admin/invariants/$perf" > "$OUT_DIR/.inv.json"; grep -q '"ok":true' "$OUT_DIR/.inv.json" && break; sleep 0.5; done
      merge "$name" "{\"invariantsOk\": $(python3 -c "import json; print(json.dumps(json.load(open('$OUT_DIR/.inv.json'))['ok']))")}"
      python3 -c "
import json; r = json.load(open('$OUT_DIR/$name')); c = r['checkoutMs']
print(f\"{r['mode']:10} {r['ordersPerSecond']:5} đơn/s checkout p50/p99 {c['med']:.1f}/{c['p(99)']:.1f} ms hết mã {r['exhausted']} lỗi {r['failed']} CPU {r['cpuMs']} JIT {r['jitMs']} ok={r['invariantsOk']}\")"
    done
  done
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app >/dev/null 2>&1
for p in $PART; do echo "##### $p"; $p; done
clean
rm -f "$OUT_DIR"/.k6.log "$OUT_DIR"/.inv.json "$OUT_DIR"/.warm.json
