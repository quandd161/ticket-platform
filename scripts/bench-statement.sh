#!/usr/bin/env bash
# Đối chiếu với sao kê của cổng thanh toán (ADR-0025). PART=scale (~2 phút): 10 nghìn tới 1 triệu giao dịch, có gài sẵn các khoản lệch, và một sự cố mất 5.000 đơn.
# PART=sale (~3 phút): bán vé trong lúc đối chiếu 1 triệu giao dịch liên tục, so với không đối chiếu. Mặc định chạy cả hai.
# Cổng giả lập nằm chung app và chung database, nên chi phí đo được gồm cả phần của cổng.
# Kết quả: docs/benchmarks/raw/<BATCH>/. Dùng DB riêng bench_app và Redis DB 14, xoá khi xong. Dừng app và các service tách nếu đang chạy.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
export APP_PORT=${APP_PORT:-8080}
PART=${PART:-all}
ROUNDS=${ROUNDS:-3}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-statement}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"

sql() { docker compose exec -T postgres psql -U ticketing -d "${DB:-bench_app}" -v ON_ERROR_STOP=1 -Atq "$@"; }
cpu_ms() { docker exec "ticketing-$1-1" cat /sys/fs/cgroup/cpu.stat | awk '/^usage_usec/ {print int($2 / 1000)}'; }
post() { curl -sf -H 'Content-Type: application/json' -H 'X-User-Id: 1' -d "$2" "localhost:$APP_PORT$1"; }
id() { grep -o '"id":[0-9]*' | head -1 | cut -d: -f2; }
clean() {
  docker compose --profile app --profile split stop gateway core inventory queue app >/dev/null 2>&1
  DB=ticketing sql -c "drop database if exists bench_app with (force)" 2>/dev/null
  docker compose exec -T redis redis-cli -n 14 flushdb async >/dev/null
}
check() { post /api/admin/statement-checks "{\"from\":\"$(date -u -d '-24 hour' +%FT%TZ)\",\"to\":\"$(date -u +%FT%TZ)\"}"; }
seed() { # $1 giao dịch rải đều trong 23 giờ, khớp hết
  sql -c "truncate refund, payment, mock_gateway_payment, payment_issue, statement_run, statement_line" \
      -c "insert into payment (id, order_id, provider, provider_txn_id, amount, status, created_at, updated_at)
          select id, gen_random_uuid(), 'MOCK', 'seed-' || n, 1500000, case when n % 50 = 0 then 'REFUNDED' else 'SUCCEEDED' end, uuid_extract_timestamp(id), uuid_extract_timestamp(id)
          from (select n, uuidv7((n::float / $1 - 1) * interval '23 hours') as id from generate_series(1, $1) n) x" \
      -c "insert into mock_gateway_payment (txn_id, merchant_ref, amount, refunded_amount, currency, status, expires_at, created_at)
          select provider_txn_id, id, amount, case when status = 'REFUNDED' then amount else 0 end, 'VND', status, now(), created_at from payment" \
      -c "vacuum analyze payment" -c "vacuum analyze mock_gateway_payment"
}
spoil() { # $1 khoản cho mỗi loại lệch
  sql -c "create temp table pick as select id, row_number() over (order by random()) as n from payment where status = 'SUCCEEDED' order by n limit 4 * $1" \
      -c "delete from payment where id in (select id from pick where n <= $1)" \
      -c "delete from mock_gateway_payment where merchant_ref in (select id from pick where n > $1 and n <= 2 * $1)" \
      -c "update mock_gateway_payment set amount = amount - 1 where merchant_ref in (select id from pick where n > 2 * $1 and n <= 3 * $1)" \
      -c "update payment set status = 'REFUNDED' where id in (select id from pick where n > 3 * $1)" 
}
measure() { # $1 = tên file, $2 = số khoản lệch phải thấy
  local app0 pg0 t0 t1 result; app0=$(cpu_ms app); pg0=$(cpu_ms postgres); t0=$(date +%s%3N)
  result=$(check); t1=$(date +%s%3N)
  python3 - "$OUT_DIR/$1.json" "$result" $((t1 - t0)) $(($(cpu_ms app) - app0)) $(($(cpu_ms postgres) - pg0)) "$2" \
    "$(sql -c "select coalesce(json_object_agg(kind, n), '{}') from (select kind, count(*) n from payment_issue where resolved_at is null group by 1) x")" \
    "$(sql -c "select pg_total_relation_size('statement_line')")" "$(docker exec ticketing-app-1 cat /sys/fs/cgroup/memory.peak)" <<'PY'
import json, sys
f, run, ms, app, pg, want, kinds, size, mem = sys.argv[1:]
r = json.loads(run); out = dict(run=r, ms=int(ms), cpuMs=dict(app=int(app), postgres=int(pg)), issuesExpected=int(want), issuesByKind=json.loads(kinds), stagingBytes=int(size), appMemoryPeak=int(mem))
json.dump(out, open(f, "w"), indent=2)
print(f"{f.split('/')[-1]:22} {r['transactions']:8} khoản | {int(ms)/1000:6.2f}s | CPU app {int(app)} ms, postgres {int(pg)} ms | lệch {r['issues']} (gài {want}) {out['issuesByKind']}, chưa hỏi được {r['unverified']}"
      f" | bảng tạm {int(size)/1e6:.0f} MB | RAM app cao nhất {int(mem)/1e6:.0f} MB", flush=True)
PY
}
sale() { # $1 = off|on, $2 = tên file
  local v e perf ga zone app0 pg0; v=$(post /api/admin/venues '{"name":"Statement","city":"HCM","sections":[{"code":"GA","name":"GA","kind":"GA","capacity":60000}]}' | id)
  e=$(post /api/admin/events '{"name":"Statement","organizer":"bench"}' | id)
  perf=$(post /api/admin/performances "{\"eventId\":$e,\"venueId\":$v,\"startsAt\":\"$(date -u -d '+7 day' +%FT%TZ)\",\"priceZones\":[{\"code\":\"GA\",\"name\":\"GA\",\"price\":1500000,\"sectionCodes\":[\"GA\"]}]}" | id)
  post "/api/admin/performances/$perf/sale-phases" "{\"startsAt\":\"$(date -u -d '-1 min' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"perUserLimit\":4}" >/dev/null
  ga=$(sql -c "select id from ga_inventory where performance_id = $perf"); zone=$(sql -c "select id from price_zone where performance_id = $perf")
  local runs="$OUT_DIR/.runs" checker=""; : >"$runs"
  app0=$(cpu_ms app); pg0=$(cpu_ms postgres)
  if [ "$1" = on ]; then while :; do check >>"$runs" && echo >>"$runs"; done & checker=$!; fi
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e MODE=buy -e CHANGES=0 -e PERF="$perf" -e GA="$ga" -e ZONE="$zone" -e RUN="$perf" -e SECONDS="${SECS:-15}" \
    -e OUT="$BATCH/$2.json" k6 run -q /scripts/pricing.js >"$OUT_DIR/.k6.log" 2>&1 || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
  local cpu="{\"app\": $(($(cpu_ms app) - app0)), \"postgres\": $(($(cpu_ms postgres) - pg0))}"
  local progress; progress=$(sql -c "select json_build_object('finished', count(*) filter (where status = 'DONE'), 'linesOfCurrent', (select count(*) from statement_line))
    from statement_run where started_at > now() - ${SECS:-15} * interval '1 second' - interval '5 seconds'") # lúc ngừng bán đã đọc tới đâu
  if [ -n "$checker" ]; then # chờ lần đối chiếu dở dang xong rồi mới đo lượt sau
    kill "$checker"; wait "$checker" 2>/dev/null || true
    until [ "$(sql -c "select count(*) from statement_run where status = 'RUNNING'")" = 0 ]; do sleep 1; done
  fi
  python3 - "$OUT_DIR/$2.json" "$1" "$cpu" "$runs" "$(curl -s "localhost:$APP_PORT/api/admin/invariants/$perf")" "${SECS:-15}" "$progress" <<'PY'
import datetime as d, json, sys
f, mode, cpu, runs, inv, secs, progress = sys.argv[1:]
r = json.load(open(f)); done = [json.loads(l) for l in open(runs) if l.strip()]
r.update(statementCheck=mode, seconds=int(secs), perSecond=round(r["done"] / int(secs)), cpuMs=json.loads(cpu), atEndOfSale=json.loads(progress) if mode == "on" else None,
         checkSeconds=[round((d.datetime.fromisoformat(x["finishedAt"]) - d.datetime.fromisoformat(x["startedAt"])).total_seconds(), 1) for x in done], falseIssues=sum(d["issues"] for d in done), invariantsOk=json.loads(inv)["ok"])
json.dump(r, open(f, "w"), indent=2)
h, c = r["holdMs"], r["checkoutMs"]
print(f"đối chiếu {mode:3} | {r['perSecond']:5} đơn/s | giữ vé p50/p99 {h['med']:.0f}/{h['p(99)']:.0f} ms | checkout {c['med']:.0f}/{c['p(99)']:.0f} ms | lỗi {r['failed']} | CPU app {r['cpuMs']['app']} ms, postgres {r['cpuMs']['postgres']} ms"
      f" | lúc ngừng bán: {r['atEndOfSale']}, mỗi lần đối chiếu {r['checkSeconds']}s, lệch {r['falseIssues']} | invariant {r['invariantsOk']}", flush=True)
PY
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app >/dev/null 2>&1
clean; DB=ticketing sql -c "create database bench_app"
HOLD_TTL=1h APP_DB=bench_app APP_REDIS_DB=14 APP_TOPIC_PREFIX="bench-app-$(date +%s)." docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
for _ in $(seq 60); do curl -sf "localhost:$APP_PORT/api/events?limit=1" >/dev/null && break; sleep 1; done
docker update --cpus 4 ticketing-app-1 >/dev/null # JVM chưa nóng: cho mượn CPU lúc warm-up
seed 100000; for _ in 1 2 3; do check >/dev/null; done
if [ "$PART" != scale ]; then SECS=12; for _ in 1 2 3; do sale off .warm; done >/dev/null; unset SECS; fi
docker update --cpus 2 ticketing-app-1 >/dev/null

if [ "$PART" != sale ]; then
  for n in 10000 100000 1000000; do
    seed $n; measure "scale-$n-clean" 0; spoil 25; measure "scale-$n-spoiled" 100
  done
  # Chuyển vùng mà không chờ bản sao: mất 5.000 đơn đã trả tiền trong 100.000
  seed 100000; sql -c "delete from payment where id in (select id from payment where status = 'SUCCEEDED' order by id desc limit 5000)"
  measure disaster 5000
  python3 - "http://localhost:$APP_PORT" "$OUT_DIR/disaster.json" <<'PY'
import json, sys, time, urllib.request as u
def call(path, body=None):
    return json.load(u.urlopen(u.Request(sys.argv[1] + path, data=body and json.dumps(body).encode(), headers={"Content-Type": "application/json", "X-User-Id": "1"}), timeout=120))
t, refunded, failed = time.time(), 0, 0
while page := [i["reference"] for i in call("/api/admin/payment-issues?limit=500")["issues"]]:
    r = call("/api/admin/payment-issues/refund", {"references": page}); refunded += len(r["refunded"]); failed += len(r["failed"])
    if r["failed"]: break
d = json.load(open(sys.argv[2])); d.update(refunded=refunded, refundFailed=failed, refundSeconds=round(time.time() - t, 2)); json.dump(d, open(sys.argv[2], "w"), indent=2)
print(f"hoàn {refunded} khoản trong {d['refundSeconds']}s, không được {failed}", flush=True)
PY
fi
if [ "$PART" != scale ]; then
  seed 1000000
  for r in $(seq "$ROUNDS"); do
    for m in $([ $((r % 2)) = 1 ] && echo "off on" || echo "on off"); do sale "$m" "sale-$m-$r"; done
  done
fi
clean
rm -f "$OUT_DIR"/.k6.log "$OUT_DIR"/.warm.json "$OUT_DIR"/.runs
