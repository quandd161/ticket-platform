#!/usr/bin/env bash
# Nhiều instance cho service inventory, core, hoặc cả ba (ADR-0016). Project riêng với cả bản tách service, xoá khi xong. Mỗi instance 1 CPU.
#   PART=scale    bão giữ vé với từng số instance trong REPLICAS="3 2 1" (~1 phút mỗi mức, cộng ~3 phút dựng)
#   PART=faults   dừng hẳn hoi, giết, treo lần lượt từng instance trong lúc có người giữ vé, mua trọn vẹn và xem trực tiếp; rồi đối chiếu tiền ↔ đơn ↔ vé (~6 phút)
#   PART=overload như faults nhưng không gây sự cố: xem hệ thống ra sao khi HOLDS vượt quá sức nó
#   PART=crowd   CROWDS="500 2000 5000" người, mỗi người một kết nối, cùng giữ vé (SERVICE=core: cùng xem sự kiện), trong lúc 30 người mỗi giây mua trọn vẹn (~1,5 phút mỗi mức)
#   SERVICE=core  gây sự cố ở core, inventory giữ một instance; tải mặc định là 80 người mua và 200 lượt xem mỗi giây. PART=scale thì đo số người mua xong mỗi giây
#   SERVICE=all   core, inventory, queue đều có REPLICAS instance; instance số i của cả ba coi như nằm trên máy i, và sự cố là mất cả máy. Mọi người mua qua phòng chờ
#   STRATEGY=V3_REDIS_KAFKA (mặc định) hoặc V2B_LOCK_LATE_PRECHECK, V2B_COMMIT_TOGETHER (tên file kết quả đều là V2B, phân biệt bằng LABEL); LABEL= tên trong kết quả
set -euo pipefail
cd "$(dirname "$0")/.."
SERVICE=${SERVICE:-inventory}
svcs=$SERVICE; [ "$SERVICE" = all ] && svcs="core inventory queue"
[ "$SERVICE" = inventory ] || { STRATEGY=${STRATEGY:-V2B_COMMIT_TOGETHER} HOLDS=${HOLDS:-20} BUYS=${BUYS:-80} BROWSE=${BROWSE:-200} VIEWERS=${VIEWERS:-50} CORE_DB_POOL=${CORE_DB_POOL:-7}; export CORE_DB_POOL; TRACK=buy; }
[ "$SERVICE" = all ] && { INVENTORY_DB_POOL=${INVENTORY_DB_POOL:-7} ROOM=1; }; export ROOM=${ROOM:-}
PART=${PART:-scale faults} STRATEGY=${STRATEGY:-V3_REDIS_KAFKA} LABEL=${LABEL:-after} REPLICAS=${REPLICAS:-3 2 1} ROUNDS=${ROUNDS:-2} BROWSE=${BROWSE:-0} TRACK=${TRACK:-hold}
HOLDS=${HOLDS:-1500} BUYS=${BUYS:-30} SECONDS_=${SECONDS_:-120} VIEWERS=${VIEWERS:-600} FREEZE=${FREEZE:-15}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-$SERVICE-instances}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
export COMPOSE_PROJECT_NAME=ticketing-instances GA_STRATEGY=$STRATEGY HOLD_TTL=1h QUEUE_CPUS=0.5 CORE_CPUS=1
for s in $svcs; do export "${s^^}_REPLICAS=${REPLICAS%% *}"; done
export INVENTORY_DB_POOL=${INVENTORY_DB_POOL:-20}
export POSTGRES_PORT=58721 REDIS_PORT=58722 REDPANDA_PORT=58723 GATEWAY_PORT=58724
most=${REPLICAS%% *}
box() { local s; for s in $svcs; do echo "ticketing-instances-$s-$1"; done; }   # những container bị gây sự cố cùng lúc
boxes() { local i; for i in $(seq "$1"); do box "$i"; done; }
case $SERVICE in core) other=ticketing-instances-inventory-1;; inventory) other=ticketing-instances-core-1;; *) other=;; esac
redis() { docker compose exec -T redis redis-cli -n 1 "$@" | tr -d '\r'; }
sql() { local db=$1; shift; docker compose exec -T postgres psql -U ticketing -d "$db" -v ON_ERROR_STOP=1 -Atq "$@"; }
k6() { # $1 = script, còn lại là các -e
  local s=$1; shift
  docker run --rm --network ticketing-instances_default --cpus 2.5 --memory 7g -u "$(id -u):$(id -g)" -v "$PWD/k6:/scripts:ro" -v "$PWD/docs/benchmarks/raw:/results" \
    grafana/k6:latest run -q -e BASE_URL=http://gateway:8080 "$@" "/scripts/$s" 2>"$OUT_DIR/.k6.log" || { tail -20 "$OUT_DIR/.k6.log" >&2; exit 1; }
}
cpu_s() { cat "/sys/fs/cgroup/system.slice/docker-$(docker inspect -f '{{.Id}}' "$1").scope/cpu.stat" 2>/dev/null | awk '/^usage_usec/ {printf "%.2f", $2 / 1e6; f = 1} END {if (!f) printf "0"}'; }
idle() { awk '/^cpu / {print $5 + $6, $2 + $3 + $4 + $5 + $6 + $7 + $8 + $9}' /proc/stat; }
trap 'pkill -f "[s]se_viewers.py $GATEWAY_PORT" 2>/dev/null || true; docker compose --profile split down -v >/dev/null 2>&1' EXIT

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q; docker compose --profile split build -q core inventory queue >/dev/null 2>&1
INVENTORY_CPUS=2 CORE_CPUS=2 docker compose --profile split up -d --wait gateway core inventory queue >"$OUT_DIR/.up.log" 2>&1 || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }
cpus() { local c; for c in $(boxes "$most") $other; do case $c in *-queue-*) [ "$1" = 1 ] && docker update --cpus $QUEUE_CPUS "$c" || docker update --cpus "$1" "$c";; *) docker update --cpus "$1" "$c";; esac >/dev/null; done; }
room() { # bật phòng chờ cho suất diễn $1. Cho vào nhanh hơn số người tới, nên chỉ chờ một hai giây
  [ -z "$ROOM" ] && return
  curl -sf -X PUT "localhost:$GATEWAY_PORT/api/admin/performances/$1/waiting-room" -H 'Content-Type: application/json' \
    -d "{\"opensAt\":\"$(date -u -d '-1 minute' +%FT%TZ)\",\"admitPerSecond\":${ADMIT:-500},\"maxActive\":1000000,\"passTtlSeconds\":300}"; sleep 3   # instance khác đọc lại mỗi 2 giây
}
warm() { # JIT biên dịch xong rồi mới trả về 1 CPU. Không làm bước này thì cả hệ thống sập ngay giây đầu, chưa cần sự cố nào
  local ids; cpus 3
  k6 isolation.js -e QUIET=1 -e BROWSE=20 -e SECONDS=25 -e VUS=300 >/dev/null
  ids=$(k6 ga-setup.js | grep '^{'); room "$(field performanceId "$ids")"
  k6 inventory-instances.js -e PERF="$(field performanceId "$ids")" -e GA="$(field gaInventoryId "$ids")" -e START="$(date +%s)000" -e LABEL="warm-$(date +%s)" \
    -e ROOM="$ROOM" -e HOLDS=300 -e BUYS="$([ "$SERVICE" = inventory ] && echo 60 || echo 150)" -e BROWSE="$BROWSE" -e SECONDS="$([ "$SERVICE" = inventory ] && echo 20 || echo 40)" -e OUT="$BATCH/.warm.json"
  cpus 1; settled "$(field performanceId "$ids")" >/dev/null
}
field() { python3 -c 'import json, sys; print(json.loads(sys.argv[2])[sys.argv[1]])' "$1" "$2"; }

settled() { # chờ sổ cái theo kịp; in số giây phải chờ
  local t0; t0=$(date +%s)
  for _ in $(seq 120); do a=$(curl -s -m 5 "localhost:$GATEWAY_PORT/api/admin/invariants/$1") || a=""; [[ $a == '{"performanceId":'*',"ok":true'* ]] && { echo $(($(date +%s) - t0)); return; }; sleep 1; done; echo null
}
case $SERVICE in all) tag=all-${STRATEGY%%_*};; core) tag=core;; *) tag=${STRATEGY%%_*};; esac   # trong tên file kết quả
scale_core() { # BUYERS người mua liên tục, từ giữ vé tới trả tiền. Không qua phòng chờ: vài giây chờ tới lượt sẽ thành trần của số đo
  local n r c0 c1 i0 i1 fsync names ids perf f
  for n in $REPLICAS; do
    for i in $(seq "$most"); do if [ "$i" -gt "$n" ]; then docker stop $(box "$i") >/dev/null 2>&1; fi; done; sleep 6
    names="$(boxes "$n") $other ticketing-instances-gateway-1 ticketing-instances-postgres-1 ticketing-instances-redpanda-1"
    for r in $(seq "$ROUNDS"); do
      ids=$(k6 ga-setup.js | grep '^{'); perf=$(field performanceId "$ids"); f=$LABEL-$tag-x$n-$r.json
      python3 scripts/bench_fsync.py wait; python3 scripts/bench_fsync.py > "$OUT_DIR/.fsync.json" & fsync=$!
      c0=$(for c in $names; do cpu_s $c; echo; done); i0=$(idle)
      k6 inventory-instances.js -e PERF="$perf" -e GA="$(field gaInventoryId "$ids")" -e START="$(date +%s)000" -e LABEL="scale-$n-$r-$(date +%s)" -e HOLDS=1 -e BUYERS="${BUYERS:-150}" -e BROWSE="$BROWSE" \
        -e TRACK=buy -e SECONDS=20 -e OUT="$BATCH/$f"
      c1=$(for c in $names; do cpu_s $c; echo; done); i1=$(idle); kill $fsync; wait $fsync || true
      python3 - "$OUT_DIR/$f" "$n" "$names" "$c0" "$c1" "$(settled "$perf")" "$i0 $i1" "$OUT_DIR/.fsync.json" <<'PY'
import json, sys
f, n, names, c0, c1, wait, idle, fsync = sys.argv[1:]; a = list(map(float, idle.split()))
r = json.load(open(f)); failed = {k: sum(b["failed"][k] for b in r["timeline"]) for k in r["timeline"][0]["failed"]}
r["cpuS"] = {k.replace("ticketing-instances-", ""): round(float(y) - float(x), 1) for k, x, y in zip(names.split(), c0.split(), c1.split())}
r.update(instances=int(n), buysPerSecond=round(r["paid"] / r["seconds"], 1), ledgerWaitS=json.loads(wait), hostIdle=round((a[2] - a[0]) / (a[3] - a[1]), 2), fsyncMs=json.load(open(fsync))); json.dump(r, open(f, "w"), indent=1)
print(f"{f.split('/')[-1][:-5]}: {r['buysPerSecond']} người mua xong/s, checkout p50/p99 {r['doneMs']['checkout']['med']:.0f}/{r['doneMs']['checkout']['p(99)']:.0f} ms, xem p99 {r['doneMs']['browse']['p(99)']:.0f} ms, lỗi {failed} | CPU-giây {r['cpuS']} | máy còn rảnh {r['hostIdle']:.0%} | fsync {r['fsyncMs']}", flush=True)
PY
    done
  done
  docker start $(boxes "$most") >/dev/null
}
scale() {
  [ "$SERVICE" = inventory ] || { scale_core; return; }
  local n r c0 c1 i0 i1 out perf names
  for n in $REPLICAS; do
    for i in $(seq "$most"); do if [ "$i" -gt "$n" ]; then docker stop $(box "$i") >/dev/null 2>&1; fi; done; sleep 6   # gateway hỏi lại DNS
    names="$(boxes "$n") ticketing-instances-gateway-1 ticketing-instances-redis-1 ticketing-instances-postgres-1 ticketing-instances-redpanda-1"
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
  docker start $(boxes "$most") >/dev/null
  for c in $(boxes "$most"); do until [ "$(docker inspect -f '{{.State.Health.Status}}' "$c")" = healthy ]; do sleep 1; done; done
}

back() { local ip; until ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$1") && curl -s -m 1 -o /dev/null "$ip:8080/actuator/health"; do sleep 0.5; done; say "$1 trả lời lại"; }
say() { echo "$(($(date +%s) - T0)) $*"; }
until_s() { while [ "$(date +%s)" -lt $((T0 + $1)) ]; do sleep 0.2; done; }
faults() {
  local ids perf ga plan=${1:-faults} name="$LABEL-${1:-faults}-$tag" watch viewers k wait fsync
  python3 scripts/bench_fsync.py wait
  ids=$(k6 ga-setup.js | grep '^{'); perf=$(field performanceId "$ids"); ga=$(field gaInventoryId "$ids"); room "$perf"
  ulimit -n 8192; python3 scripts/sse_viewers.py $GATEWAY_PORT "$perf" "$VIEWERS" "$OUT_DIR/$name-viewers.json" & viewers=$!
  python3 scripts/bench_fsync.py > "$OUT_DIR/.fsync.json" & fsync=$!
  sleep 5; T0=$(($(date +%s) + 2))
  ids=$(docker inspect -f '{{.Id}}' $(boxes "$most") ticketing-instances-gateway-1 ticketing-instances-postgres-1)
  { while :; do
      echo "$(($(date +%s) - T0)) $(for i in $ids; do { cat "/sys/fs/cgroup/system.slice/docker-$i.scope/cpu.stat" || true; } | awk '/^usage_usec/ {printf "%.2f ", $2 / 1e6; f = 1} END {if (!f) printf "- "}'; done)$(awk '/^cpu / {printf "%.2f ", ($5 + $6) / 100}' /proc/stat)$(
        docker exec ticketing-instances-redis-1 sh -c "redis-cli -n 1 xlen ga:events; redis-cli -n 1 get ga:relay-lock" | awk 'NR == 1 {n = $1} NR == 2 {o = substr($1, 1, 8)} END {print n, (o ? o : "-")}')"
      sleep 0.8; done; } > "$OUT_DIR/$name-seconds.txt" 2>/dev/null & watch=$!
  { [ "$plan" = faults ] || exit 0
    until_s 10; say "dừng hẳn hoi" $(box 1); docker stop $(box 1) >/dev/null; say "đã dừng"; docker start $(box 1) >/dev/null; for c in $(box 1); do back "$c" & done
    until_s 45; say "giết" $(box 2); docker kill $(box 2) >/dev/null; until_s 52; docker start $(box 2) >/dev/null; for c in $(box 2); do back "$c" & done
    until_s 85; say "treo" $(box 3); docker pause $(box 3) >/dev/null; until_s $((85 + FREEZE)); docker unpause $(box 3) >/dev/null; say "hết treo" $(box 3); wait; } > "$OUT_DIR/$name-events.txt" & k=$!
  k6 inventory-instances.js -e PERF="$perf" -e GA="$ga" -e START="${T0}000" -e LABEL="$name-$T0" -e HOLDS="$HOLDS" -e BUYS="$BUYS" -e BROWSE="$BROWSE" -e ROOM="$ROOM" -e TRACK="$TRACK" -e SECONDS="$SECONDS_" -e OUT="$BATCH/$name.json"
  grep -o 'level=info msg=".*" source' "$OUT_DIR/.k6.log" | cut -c17- | sed 's/[0-9a-f-]\{36\}/:id/g' | sort | uniq -c | sort -rn | sed -n '1,12p' > "$OUT_DIR/$name-errors.txt" || true
  wait $k; kill $viewers $fsync; wait $fsync || true; wait $viewers || true
  wait=$(settled "$perf")
  for _ in $(seq 90); do left=$(sql core -c "select count(*) from orders where performance_id = $perf and status in ('PAYMENT_PROCESSING', 'CONFIRMING', 'PAID')"); [ "$left" = 0 ] && break; sleep 1; done
  kill $watch; wait $watch 2>/dev/null || true
  python3 - "$OUT_DIR" "$name" "$wait" "$(curl -s "localhost:$GATEWAY_PORT/api/admin/invariants/$perf")" \
    "$(sql inventory -c "select json_build_object('holdsInDb', count(*), 'users', count(distinct user_id), 'sold', count(*) filter (where status = 'CONVERTED')) from hold where performance_id = $perf")" \
    "$(sql core -c "select json_object_agg(status, n) from (select status, count(*) n from orders where performance_id = $perf group by 1) a")" \
    "$(sql core -v perf="$perf" -f - < scripts/check-invariants-payment.sql | grep -vc '^---' || true)" \
    "$(sql core -c "select json_build_object('orders', count(*), 'p50', percentile_cont(0.5) within group (order by s), 'p99', percentile_cont(0.99) within group (order by s), 'max', max(s), 'over10s', count(*) filter (where s > 10))
                    from (select extract(epoch from min(t.issued_at) - min(p.created_at))::numeric(8, 2) s from ticket t join payment p on p.order_id = t.order_id where t.performance_id = $perf group by t.order_id) a")" <<'PY'
import json, sys
out, name, wait, inv, holds, orders, bad, issue = sys.argv[1:]
r = json.load(open(f"{out}/{name}.json"))
r.update(ledgerWaitS=json.loads(wait), invariantsOk=json.loads(inv)["ok"], db=json.loads(holds), orders=json.loads(orders), sqlViolations=int(bad), paymentToTicketS=json.loads(issue), viewers=json.load(open(f"{out}/{name}-viewers.json")), fsyncMs=json.load(open(f"{out}/.fsync.json")))
json.dump(r, open(f"{out}/{name}.json", "w"), indent=1)
sec = {int(l.split()[0]): l.split()[1:] for l in open(f"{out}/{name}-seconds.txt") if len(l.split()) >= 5}
print(open(f"{out}/{name}-events.txt").read().strip())
print(f"  giây | {'giữ được' if r['buysPerSecond'] < r['holdsPerSecond'] else 'mua xong'}/s  chờ p99/max ms | lỗi giữ/checkout/trả tiền/xem/hàng đợi | CPU từng instance, gateway, Postgres, số nhân máy còn rảnh | event chưa ghi, relay")
for b in r["timeline"][:-1]:
    t, n, d, f = b["from"], r["step"], b["done_ms"] or {"p(99)": 0, "max": 0}, b["failed"]
    a, z = sec.get(t), sec.get(t + n)
    cpu = " ".join("  -  " if "-" in (x, y) or float(y) < float(x) else f"{(float(y) - float(x)) / n:5.2f}" for x, y in zip(a[:-2], z[:-2])) if a and z else ""
    print(f"{t:6} | {b['ok'] / n:8.0f} {d['p(99)']:9.0f}/{d['max']:<6.0f} | {f['hold']:6} {f['checkout']:4} {f['pay']:4} {f.get('browse', 0):4} {f.get('queue', 0):4} | {cpu} | {' '.join(z[-2:]) if z else ''}")
fmt = lambda s: f"p50 {s['med']:.0f} p99 {s['p(99)']:.0f} max {s['max']:.0f}" if s else "-"
print("chờ tới lúc xong, gồm cả gửi lại (ms): " + " | ".join(f"{k} {fmt(v)}" for k, v in [*r["doneMs"].items(), ("cả phòng chờ", r.get("roomMs"))]))
print(f"giữ được {r['acknowledged']} (gửi lại mới biết đã giữ: {r['replayed']}), DB có {r['db']} | trả tiền {r['paid']}, đơn {r['orders']} | bỏ cuộc {r['gaveUp']} k6 bỏ {r['dropped']}")
print(f"invariant {r['invariantsOk']}, truy vấn tiền ↔ đơn sai {r['sqlViolations']} dòng, sổ cái theo kịp sau {r['ledgerWaitS']}s | người xem {r['viewers']} | fsync của máy (ms) {r['fsyncMs']}")
print(f"từ lúc mở thanh toán tới lúc có vé (giây): {r['paymentToTicketS']}")
print("lỗi mẫu:\n" + open(f"{out}/{name}-errors.txt").read())
PY
}
crowd() { # hàng nghìn kết nối cùng lúc: hệ thống còn làm được bao nhiêu, và người đã giữ được vé có trả tiền được không
  local n ids perf f names c0 c1 i0 i1 fsync target=hold; [ "$SERVICE" = core ] && target=browse
  names="$(boxes "$most") $other ticketing-instances-gateway-1 ticketing-instances-postgres-1"
  for n in ${CROWDS:-500 2000 5000}; do
    ids=$(k6 ga-setup.js | grep '^{'); perf=$(field performanceId "$ids"); f=$LABEL-$target-$n.json
    python3 scripts/bench_fsync.py wait; python3 scripts/bench_fsync.py > "$OUT_DIR/.fsync.json" & fsync=$!
    c0=$(for c in $names; do cpu_s $c; echo; done); i0=$(idle)
    k6 crowd.js -e TARGET=$target -e CROWD="$n" -e BUYS="${CROWD_BUYS:-30}" -e SECONDS="${CROWD_SECONDS:-30}" -e PERF="$perf" -e GA="$(field gaInventoryId "$ids")" -e LABEL="crowd-$n-$(date +%s)" -e OUT="$BATCH/$f"
    c1=$(for c in $names; do cpu_s $c; echo; done); i1=$(idle); kill $fsync; wait $fsync || true
    python3 - "$OUT_DIR/$f" "$names" "$c0" "$c1" "$(settled "$perf")" "$i0 $i1" "$OUT_DIR/.fsync.json" "$(docker inspect -f '{{.State.OOMKilled}}/{{.RestartCount}}' $(boxes "$most") $other | xargs)" \
      "$(for c in $names; do awk '{printf "%.0f ", $1 / 1048576}' "/sys/fs/cgroup/system.slice/docker-$(docker inspect -f '{{.Id}}' "$c").scope/memory.peak"; done)" <<'PY'
import json, sys
f, names, c0, c1, wait, idle, fsync, died, mem = sys.argv[1:]; a = list(map(float, idle.split())); r = json.load(open(f))
short = [k.replace("ticketing-instances-", "") for k in names.split()]
r["cpuS"] = {k: round(float(y) - float(x), 1) for k, x, y in zip(short, c0.split(), c1.split())}
r.update(memPeakMb=dict(zip(short, map(int, mem.split()))), oomOrRestarts=died, ledgerWaitS=json.loads(wait), hostIdle=round((a[2] - a[0]) / (a[3] - a[1]), 2), fsyncMs=json.load(open(fsync))); json.dump(r, open(f, "w"), indent=1)
t = lambda s: f"{s['med'] / 1000:.1f}/{s['p(99)'] / 1000:.1f}" if s else "-"
print(f"{f.split('/')[-1][:-5]}: xong mỗi giây {[round(b['ok'] / r['step']) for b in r['timeline']]}, lỗi mỗi giây {[round(b['failed'] / r['step']) for b in r['timeline']]}\n"
      f"   chờ tới lúc xong p50/p99 (giây): đám đông {t(r['doneMs']['crowd'])}, giữ vé {t(r['doneMs']['hold'])}, checkout {t(r['doneMs']['checkout'])}, trả tiền {t(r['doneMs']['pay'])}, cả lượt mua {t(r['buyMs'])}\n"
      f"   mua xong {r['paid']}/{r['buyers']} (k6 bỏ {r['dropped']}), lỗi {r['failed']}\n"
      f"   CPU-giây {r['cpuS']} | RAM cao nhất MB {r['memPeakMb']} | chết/khởi động lại {died} | sổ cái sau {wait}s | máy còn rảnh {r['hostIdle']:.0%} | fsync {r['fsyncMs']}", flush=True)
PY
  done
}
overload() { faults overload; }   # chỉ có tải HOLDS, không gây sự cố
for p in $PART; do echo "== $LABEL $p ${STRATEGY%%_*}"; warm; "$p"; done
# Dòng "upstream_failure queue" (từ chối vì hết chỗ) chỉ là 1/1000 số lượt thật
docker compose logs --no-log-prefix gateway 2>&1 | grep -E '\[(error|crit|alert)\]|upstream_failure' | sed -E 's/^.*#[0-9]+: (\*[0-9]+ )?//; s/, (client|request):.*//; s/^.*(upstream_failure)/\1/; s/[0-9.]+:8080/instance/g; s/ \| [^|]* s \|/ |/' | sort | uniq -c | sort -rn | sed -n '1,6p' || true
rm -f "$OUT_DIR"/.[a-z]*
