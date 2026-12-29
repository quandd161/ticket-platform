#!/usr/bin/env bash
# Nhiều instance cho service inventory (ADR-0016). Project riêng với cả bản tách service, xoá khi xong. Mỗi instance 1 CPU.
#   PART=scale    bão giữ vé với từng số instance trong REPLICAS="3 2 1" (~1 phút mỗi mức, cộng ~3 phút dựng)
#   PART=faults   dừng hẳn hoi, giết, treo lần lượt từng instance trong lúc có người giữ vé, mua trọn vẹn và xem trực tiếp; rồi đối chiếu tiền ↔ đơn ↔ vé (~6 phút)
#   PART=overload như faults nhưng không gây sự cố: xem hệ thống ra sao khi HOLDS vượt quá sức nó
#   STRATEGY=V3_REDIS_KAFKA (mặc định) hoặc V2B_LOCK_LATE_PRECHECK, V2B_COMMIT_TOGETHER (tên file kết quả đều là V2B, phân biệt bằng LABEL); LABEL= tên trong kết quả
set -euo pipefail
cd "$(dirname "$0")/.."
PART=${PART:-scale faults} STRATEGY=${STRATEGY:-V3_REDIS_KAFKA} LABEL=${LABEL:-after} REPLICAS=${REPLICAS:-3 2 1} ROUNDS=${ROUNDS:-2}
HOLDS=${HOLDS:-1500} BUYS=${BUYS:-30} SECONDS_=${SECONDS_:-120} VIEWERS=${VIEWERS:-600} FREEZE=${FREEZE:-15}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-inventory-instances}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
export COMPOSE_PROJECT_NAME=ticketing-instances GA_STRATEGY=$STRATEGY HOLD_TTL=1h QUEUE_CPUS=0.5 CORE_CPUS=1 INVENTORY_REPLICAS=${REPLICAS%% *}
export INVENTORY_DB_POOL=${INVENTORY_DB_POOL:-20}
export POSTGRES_PORT=58721 REDIS_PORT=58722 REDPANDA_PORT=58723 GATEWAY_PORT=58724
inv=ticketing-instances-inventory; most=${REPLICAS%% *}
redis() { docker compose exec -T redis redis-cli -n 1 "$@" | tr -d '\r'; }
sql() { local db=$1; shift; docker compose exec -T postgres psql -U ticketing -d "$db" -v ON_ERROR_STOP=1 -Atq "$@"; }
k6() { # $1 = script, còn lại là các -e
  local s=$1; shift
  docker run --rm --network ticketing-instances_default --cpus 2.5 -u "$(id -u):$(id -g)" -v "$PWD/k6:/scripts:ro" -v "$PWD/docs/benchmarks/raw:/results" \
    grafana/k6:latest run -q -e BASE_URL=http://gateway:8080 "$@" "/scripts/$s" 2>"$OUT_DIR/.k6.log" || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
}
cpu_s() { cat "/sys/fs/cgroup/system.slice/docker-$(docker inspect -f '{{.Id}}' "$1").scope/cpu.stat" 2>/dev/null | awk '/^usage_usec/ {printf "%.2f", $2 / 1e6; f = 1} END {if (!f) printf "0"}'; }
idle() { awk '/^cpu / {print $5 + $6, $2 + $3 + $4 + $5 + $6 + $7 + $8 + $9}' /proc/stat; }
trap 'pkill -f "[s]se_viewers.py $GATEWAY_PORT" 2>/dev/null || true; docker compose --profile split down -v >/dev/null 2>&1' EXIT

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q; docker compose --profile split build -q core inventory queue >/dev/null 2>&1
INVENTORY_CPUS=2 docker compose --profile split up -d --wait gateway core inventory queue >"$OUT_DIR/.up.log" 2>&1 || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }
cpus() { for i in $(seq "$most"); do docker update --cpus "$1" $inv-$i >/dev/null; done; docker update --cpus "$1" ticketing-instances-core-1 >/dev/null; }
warm() { # JIT biên dịch xong rồi mới trả về 1 CPU. Không làm bước này thì cả hệ thống sập ngay giây đầu, chưa cần sự cố nào
  local ids; cpus 3
  k6 isolation.js -e QUIET=1 -e BROWSE=20 -e SECONDS=25 -e VUS=300 >/dev/null
  ids=$(k6 ga-setup.js | grep '^{')
  k6 inventory-instances.js -e PERF="$(field performanceId "$ids")" -e GA="$(field gaInventoryId "$ids")" -e START="$(date +%s)000" -e LABEL="warm-$(date +%s)" \
    -e HOLDS=300 -e BUYS=60 -e SECONDS=20 -e OUT="$BATCH/.warm.json"
  cpus 1; settled "$(field performanceId "$ids")" >/dev/null
}
field() { python3 -c 'import json, sys; print(json.loads(sys.argv[2])[sys.argv[1]])' "$1" "$2"; }

settled() { # chờ sổ cái theo kịp; in số giây phải chờ
  local t0; t0=$(date +%s)
  for _ in $(seq 120); do a=$(curl -s -m 5 "localhost:$GATEWAY_PORT/api/admin/invariants/$1") || a=""; [[ $a == '{"performanceId":'*',"ok":true'* ]] && { echo $(($(date +%s) - t0)); return; }; sleep 1; done; echo null
}
scale() {
  local n r c0 c1 i0 i1 out perf names
  for n in $REPLICAS; do
    for i in $(seq "$most"); do if [ "$i" -gt "$n" ]; then docker stop $inv-$i >/dev/null 2>&1; fi; done; sleep 6   # gateway hỏi lại DNS
    names="$(for i in $(seq "$n"); do echo $inv-$i; done) ticketing-instances-gateway-1 ticketing-instances-redis-1 ticketing-instances-postgres-1 ticketing-instances-redpanda-1"
    for r in $(seq "$ROUNDS"); do
      c0=$(for c in $names; do cpu_s $c; echo; done); i0=$(idle)
      out=$(k6 isolation.js -e QUIET=2 -e BROWSE=20 -e SECONDS=15 -e VUS="${VUS:-400}" | grep '^{')
      c1=$(for c in $names; do cpu_s $c; echo; done); i1=$(idle)
      perf=$(field performanceId "$out")
      python3 - "$OUT_DIR/$LABEL-${STRATEGY%%_*}-x$n-$r.json" "$out" "$n" "$c0" "$c1" "$i0 $i1" "$(settled "$perf")" "$(echo $names)" <<'PY'
import json, sys
f, out, n, c0, c1, idle, wait, names = sys.argv[1:]
r = json.loads(out); a = list(map(float, idle.split()))
r["cpuS"] = {k.replace("ticketing-instances-", ""): round(float(y) - float(x), 1) for k, x, y in zip(names.split(), c0.split(), c1.split())}
r["instances"], r["hostIdle"], r["ledgerWaitS"] = int(n), round((a[2] - a[0]) / (a[3] - a[1]), 2), json.loads(wait)
json.dump(r, open(f, "w"), indent=1); h = r["holdMs"]
print(f"{f.split('/')[-1][:-5]}: {r['holdsPerSecond']} hold/s, p50/p99 {h['med']:.0f}/{h['p(99)']:.0f} ms, lỗi {r['holdFailed']} | CPU-giây {r['cpuS']} | máy còn rảnh {r['hostIdle']:.0%} | sổ cái sau {r['ledgerWaitS']}s", flush=True)
PY
    done
  done
  for i in $(seq "$most"); do docker start $inv-$i >/dev/null; done
  for i in $(seq "$most"); do until docker exec $inv-$i sh -c 'exit 0' && [ "$(docker inspect -f '{{.State.Health.Status}}' $inv-$i)" = healthy ]; do sleep 1; done; done
}

back() { local ip; until ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$1") && curl -s -m 1 -o /dev/null "$ip:8080/actuator/health"; do sleep 0.5; done; say "$1 trả lời lại"; }
say() { echo "$(($(date +%s) - T0)) $*"; }
until_s() { while [ "$(date +%s)" -lt $((T0 + $1)) ]; do sleep 0.2; done; }
faults() {
  local ids perf ga plan=${1:-faults} name="$LABEL-${1:-faults}-${STRATEGY%%_*}" watch viewers k wait fsync
  ids=$(k6 ga-setup.js | grep '^{'); perf=$(field performanceId "$ids"); ga=$(field gaInventoryId "$ids")
  ulimit -n 8192; python3 scripts/sse_viewers.py $GATEWAY_PORT "$perf" "$VIEWERS" "$OUT_DIR/$name-viewers.json" & viewers=$!
  python3 scripts/bench_fsync.py > "$OUT_DIR/.fsync.json" & fsync=$!
  sleep 5; T0=$(($(date +%s) + 2))
  ids=$(for i in $(seq "$most"); do docker inspect -f '{{.Id}}' $inv-$i; done)
  { while :; do
      echo "$(($(date +%s) - T0)) $(for i in $ids; do { cat "/sys/fs/cgroup/system.slice/docker-$i.scope/cpu.stat" || true; } | awk '/^usage_usec/ {printf "%.2f ", $2 / 1e6; f = 1} END {if (!f) printf "- "}'; done)$(
        docker exec ticketing-instances-redis-1 sh -c "redis-cli -n 1 xlen ga:events; redis-cli -n 1 get ga:relay-lock" | awk 'NR == 1 {n = $1} NR == 2 {o = substr($1, 1, 8)} END {print n, (o ? o : "-")}')"
      sleep 0.8; done; } > "$OUT_DIR/$name-seconds.txt" 2>/dev/null & watch=$!
  { [ "$plan" = faults ] || exit 0
    until_s 10; say "dừng hẳn hoi $inv-1"; docker stop $inv-1 >/dev/null; say "đã dừng"; docker start $inv-1 >/dev/null; back $inv-1 &
    until_s 45; say "giết $inv-2"; docker kill $inv-2 >/dev/null; until_s 52; docker start $inv-2 >/dev/null; back $inv-2 &
    until_s 85; say "treo $inv-3"; docker pause $inv-3 >/dev/null; until_s $((85 + FREEZE)); docker unpause $inv-3 >/dev/null; say "hết treo $inv-3"; wait; } > "$OUT_DIR/$name-events.txt" & k=$!
  k6 inventory-instances.js -e PERF="$perf" -e GA="$ga" -e START="${T0}000" -e LABEL="$name-$T0" -e HOLDS="$HOLDS" -e BUYS="$BUYS" -e SECONDS="$SECONDS_" -e OUT="$BATCH/$name.json"
  grep -o 'level=info msg=".*" source' "$OUT_DIR/.k6.log" | cut -c17- | sed 's/[0-9a-f-]\{36\}/:id/g' | sort | uniq -c | sort -rn | sed -n '1,12p' > "$OUT_DIR/$name-errors.txt" || true
  wait $k; kill $viewers $fsync; wait $fsync || true; wait $viewers || true
  wait=$(settled "$perf")
  for _ in $(seq 90); do left=$(sql core -c "select count(*) from orders where performance_id = $perf and status in ('PAYMENT_PROCESSING', 'CONFIRMING', 'PAID')"); [ "$left" = 0 ] && break; sleep 1; done
  kill $watch; wait $watch 2>/dev/null || true
  python3 - "$OUT_DIR" "$name" "$wait" "$(curl -s "localhost:$GATEWAY_PORT/api/admin/invariants/$perf")" \
    "$(sql inventory -c "select json_build_object('holdsInDb', count(*), 'users', count(distinct user_id), 'sold', count(*) filter (where status = 'CONVERTED')) from hold where performance_id = $perf")" \
    "$(sql core -c "select json_object_agg(status, n) from (select status, count(*) n from orders where performance_id = $perf group by 1) a")" \
    "$(sql core -v perf="$perf" -f - < scripts/check-invariants-payment.sql | grep -vc '^---' || true)" <<'PY'
import json, sys
out, name, wait, inv, holds, orders, bad = sys.argv[1:]
r = json.load(open(f"{out}/{name}.json"))
r.update(ledgerWaitS=json.loads(wait), invariantsOk=json.loads(inv)["ok"], db=json.loads(holds), orders=json.loads(orders), sqlViolations=int(bad), viewers=json.load(open(f"{out}/{name}-viewers.json")), fsyncMs=json.load(open(f"{out}/.fsync.json")))
json.dump(r, open(f"{out}/{name}.json", "w"), indent=1)
sec = {int(l.split()[0]): l.split()[1:] for l in open(f"{out}/{name}-seconds.txt") if len(l.split()) >= 5}
print(open(f"{out}/{name}-events.txt").read().strip())
print("  giây | giữ được/s  chờ p99/max ms | lỗi giữ/checkout/trả tiền | CPU từng instance | event chưa ghi, relay")
for b in r["timeline"][:-1]:
    t, n, d, f = b["from"], r["step"], b["done_ms"] or {"p(99)": 0, "max": 0}, b["failed"]
    a, z = sec.get(t), sec.get(t + n)
    cpu = " ".join("  -  " if "-" in (x, y) or float(y) < float(x) else f"{(float(y) - float(x)) / n:5.2f}" for x, y in zip(a[:-2], z[:-2])) if a and z else ""
    print(f"{t:6} | {b['ok'] / n:8.0f} {d['p(99)']:9.0f}/{d['max']:<6.0f} | {f['hold']:6} {f['checkout']:4} {f['pay']:4} | {cpu} | {' '.join(z[-2:]) if z else ''}")
fmt = lambda s: f"p50 {s['med']:.0f} p99 {s['p(99)']:.0f} max {s['max']:.0f}" if s else "-"
print("chờ tới lúc xong, gồm cả gửi lại (ms): " + " | ".join(f"{k} {fmt(v)}" for k, v in r["doneMs"].items()))
print(f"giữ được {r['acknowledged']} (gửi lại mới biết đã giữ: {r['replayed']}), DB có {r['db']} | trả tiền {r['paid']}, đơn {r['orders']} | bỏ cuộc {r['gaveUp']} k6 bỏ {r['dropped']}")
print(f"invariant {r['invariantsOk']}, truy vấn tiền ↔ đơn sai {r['sqlViolations']} dòng, sổ cái theo kịp sau {r['ledgerWaitS']}s | người xem {r['viewers']} | fsync của máy (ms) {r['fsyncMs']}")
print("lỗi mẫu:\n" + open(f"{out}/{name}-errors.txt").read())
PY
}
overload() { faults overload; }   # chỉ có tải HOLDS, không gây sự cố
for p in $PART; do echo "== $LABEL $p ${STRATEGY%%_*}"; warm; "$p"; done
docker compose logs --no-log-prefix gateway 2>&1 | grep -E '\[(error|crit|alert)\]' | sed -E 's/^.*#[0-9]+: (\*[0-9]+ )?//; s/, (client|request):.*//' | sort | uniq -c | sort -rn | sed -n '1,6p' || true
rm -f "$OUT_DIR"/.[a-z]*
