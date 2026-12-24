#!/usr/bin/env bash
# Nhiều vùng (ADR-0024) trên stack của scripts/region.sh. Stack được dựng lại từ đầu và xoá khi xong (KEEP=1 để giữ).
#   PART=latency   khách ở gần và ở xa phải chờ bao lâu mỗi bước, so với chỉ có một vùng (~1,5 phút)
#   PART=hot       chờ vùng kia ở mọi COMMIT thì một dòng kho nóng bán được bao nhiêu (~3 phút)
#   PART=outage    vùng chết, mạng đứt, đối chiếu mọi điều đã hứa với khách (~2 phút mỗi kịch bản)
#     SCENARIOS="kill split standby-dies kill-nowait split-nowait"; -nowait = sao chép kiểu thường, không chờ gì, để so
set -euo pipefail
cd "$(dirname "$0")/.."
PART=${PART:-latency hot outage}
SCENARIOS=${SCENARIOS:-kill kill-nowait split split-nowait standby-dies}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-regions}
OUT="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT"
export RTT=${RTT:-180} UID GID=${GID:-$(id -g)}
R=scripts/region.sh
dc() { docker compose -f compose.regions.yaml "$@"; }
sql() { local db=$1; shift; dc exec -T "$db" psql -U ticketing -d ticketing -v ON_ERROR_STOP=1 -Atq "$@"; }
k6() { local script=$1; shift; dc --profile loadtest run --rm -q -T "$@" k6 run -q ${CONSOLE:+--console-output "$CONSOLE"} "/scripts/$script" >"$OUT/.k6.log" 2>&1 || { tail -5 "$OUT/.k6.log" >&2; exit 1; }; }
trap '[ -n "${KEEP:-}" ] || $R down' EXIT
invariants() { curl -s -m 10 "localhost:${2:-58101}/api/admin/invariants/$1" | python3 -c 'import json, sys; print("ĐÚNG" if json.load(sys.stdin)["ok"] else "SAI")'; }
field() { python3 -c "import json; print(json.load(open('$1'))$2)"; }

show() { python3 - "$1" "$2" <<'PY'
import json, sys
r = json.load(open(sys.argv[1]))
for g, ops in r["groups"].items():
    print(f"{sys.argv[2]:22} {g:10} " + " | ".join(f"{o} {v['med']:.0f}/{v['p(95)']:.0f} ms, {v['perSecond']}/s" for o, v in ops.items()) + f" | lỗi {r['failed']}", flush=True)
PY
}

latency_part() {
  $R down; $R up >/dev/null
  k6 region.js -e MODE=latency -e SECONDS=20 -e VUS=5 -e GROUPS=vn=http://edge-vn:8080,eu=http://edge-eu:8080 -e OUT="$BATCH/.warm.json"
  k6 region.js -e MODE=latency -e SECONDS=20 -e VUS=5 -e GROUPS=vn=http://edge-vn:8080,eu=http://edge-eu:8080 -e OUT="$BATCH/latency-two-regions.json"
  show "$OUT/latency-two-regions.json" "hai vùng"; echo "  invariant $(invariants "$(field "$OUT/latency-two-regions.json" '["performanceId"]')")"
  # Chỉ một vùng: khách ở eu gọi thẳng sang vn qua mạng xa, và không có bản sao nào để chờ
  $R alone 1; sleep 1
  k6 region.js -e MODE=latency -e SECONDS=20 -e VUS=5 -e GROUPS=vn=http://edge-vn:8080,eu=http://wan:8101 -e OUT="$BATCH/latency-one-region.json"
  show "$OUT/latency-one-region.json" "một vùng ở vn"
}

commit_mode() { sql db-c1-vn -c "alter system set synchronous_commit = $1" -c "select pg_reload_conf()" >/dev/null; sleep 1; }
hot() { # $1 = tên, $2 = RTT, $3 = synchronous_commit
  $R latency "$2"; commit_mode "$3"
  k6 region.js -e MODE=hot -e SECONDS="${HOT_SECONDS:-12}" -e VUS=50 -e OUT="$BATCH/hot-$1.json"; show "$OUT/hot-$1.json" "$1"
  echo "  invariant $(invariants "$(field "$OUT/hot-$1.json" '["performanceId"]')")"
}
hot_part() {
  $R down; $R up >/dev/null
  HOT_SECONDS=30 hot warm-up 180 local >/dev/null
  hot v2b-local-180 180 local; hot v2b-on-20 20 on; hot v2b-on-60 60 on; hot v2b-on-180 180 on
  commit_mode local
  k6 region.js -e MODE=pay -e SECONDS=12 -e VUS=150 -e OUT="$BATCH/pay-shared.json"; show "$OUT/pay-shared.json" "pay, chờ chung"
  # Mỗi khách tự chờ bằng transaction của mình: mỗi lượt chờ giữ một kết nối. 20 kết nối, bằng pool của app
  sql db-c1-vn -c "alter system set synchronous_commit = on" >/dev/null
  echo "begin; set local synchronous_commit = on; select pg_logical_emit_message(true, 'own', ''); commit;" | dc exec -T db-c1-vn sh -c 'cat > /tmp/own.sql; pgbench -n -U ticketing -d ticketing -f /tmp/own.sql -c 20 -j 2 -T 10' 2>&1 | grep -E "^(tps|latency average)" | tee "$OUT/pay-own-wait-pgbench.txt"
  commit_mode local
  GA_STRATEGY=V2C_BUCKETED dc up -d --no-deps app-c1-vn >/dev/null 2>&1
  for _ in $(seq 60); do curl -sf -m 2 "localhost:58101/api/events" >/dev/null && dc exec -T edge-vn wget -qO- http://app-c1-vn:8080/actuator/health >/dev/null 2>&1 && break; sleep 1; done
  hot v2c-on-180 180 on
}

settled_sql="select (select count(*) from hold where status = 'ACTIVE') + (select count(*) from orders where status in ('RESERVED', 'PAYMENT_PROCESSING', 'CONFIRMING', 'PAID'))
  + (select count(*) from payment where status in ('INITIATED', 'RECEIVED', 'REFUND_PENDING'))"
promises() { # $1 = tên kịch bản, $2 = database còn lại → đối chiếu mọi điều đã hứa với khách với database và với cổng thanh toán
  local log="$OUT/.$1.log"
  { echo "create temp table promise (kind text, id uuid, ref uuid); copy promise from stdin with (delimiter ' ', null '');"
    awk 'match($0, /@ [HOSPT] /) {split(substr($0, RSTART), a, /[ "]+/); print a[2], a[5], (a[2] ~ /[TP]/ ? a[6] : "")}' "$log"
    printf '\\.\ncreate temp table gw (ref uuid, status text); copy gw from stdin with (delimiter %s);\n' "' '"
    sql gateway-db -c "select merchant_ref || ' ' || status from mock_gateway_payment"
    cat <<'Q'
\.
select json_build_object(
  'holds', (select count(*) from promise where kind = 'H'),
  'holdsLost', (select count(*) from promise p where kind = 'H' and not exists (select 1 from hold where id = p.id)),
  'orders', (select count(*) from promise where kind = 'O'),
  'ordersLost', (select count(*) from promise p where kind = 'O' and not exists (select 1 from orders where id = p.id)),
  'paid', (select count(*) from promise where kind = 'P'),
  'paidGotTicket', (select count(*) from promise p join orders o on o.id = p.id where kind = 'P' and o.status = 'TICKET_ISSUED'),
  'paidRefunded', (select count(*) from promise p where kind = 'P' and exists (select 1 from gw where ref = p.ref and status = 'REFUNDED')),
  'paidGotNothing', (select count(*) from promise p where kind = 'P' and not exists (select 1 from orders where id = p.id and status = 'TICKET_ISSUED')
                       and not exists (select 1 from gw where ref = p.ref and status = 'REFUNDED')),
  'moneyNobodyKnows', (select count(*) from gw where status = 'SUCCEEDED' and not exists (select 1 from payment where id = gw.ref)),
  'refundedButHasTicket', (select count(*) from gw join payment y on y.id = gw.ref join orders o on o.id = y.order_id where gw.status = 'REFUNDED' and o.status = 'TICKET_ISSUED'
                       and not exists (select 1 from payment z join gw g on g.ref = z.id where z.order_id = o.id and g.status = 'SUCCEEDED')),
  'qrShown', (select count(*) from promise where kind = 'T'),
  'qrDead', (select count(*) from promise p where kind = 'T' and not exists (select 1 from ticket where id = p.ref and status in ('ISSUED', 'CHECKED_IN'))));
Q
  } | sql "$2" -f -
}
outage() {
  local name=$1 kind=${1%-nowait} k6pid w=eu port=58102 sticky="" t0 settled=null perf log="$OUT/.$1.log"
  $R down; HOLD_TTL=20s PAYMENT_GRACE=10s $R up >/dev/null
  if [ "$name" != "$kind" ]; then $R alone 1; fi
  if [ "$kind" = split ]; then sticky=1; fi
  mark() { echo "$(date +%s%3N) $*" >> "$OUT/$name.timeline"; }
  : > "$OUT/$name.timeline"; rm -f "$log"
  CONSOLE="/results/$BATCH/.$name.log" k6 region-outage.js -e OUT="$BATCH/$name.json" -e SECONDS=35 ${sticky:+-e STICKY=1} & k6pid=$!
  sleep 15
  case $kind in
    kill)          # mạng thường hỏng trước khi cả vùng mất: 3 giây cuối không sao chép được gì
      mark cut; $R cut; sleep 3; mark dead; $R kill vn; sleep 5; mark operator; $R failover 1 >/dev/null; mark switched ;;
    split)         # hai vùng đều sống nhưng không thấy nhau, và người trực không với tới cửa vào ở vn
      mark cut; $R cut; sleep 5; mark operator; ONLY_EDGE=eu $R failover 1 >/dev/null; mark switched; sleep 10; $R heal; mark healed ;;
    standby-dies) w=vn port=58101
      mark dead; $R kill eu; sleep 8; mark operator; $R alone 1; mark switched ;;
  esac
  wait $k6pid
  if [ "$kind" = split ]; then $R rejoin 1 >/dev/null; mark rejoined; fi
  perf=$(field "$OUT/$name.json" '["performanceId"]'); t0=$(date +%s)
  for _ in $(seq 90); do [ "$(sql "db-c1-$w" -c "$settled_sql")" = 0 ] && { settled=$(($(date +%s) - t0)); break; }; sleep 1; done
  promises "$name" "db-c1-$w" > "$OUT/.report"
  # Đối chiếu với sao kê của cổng (ADR-0025) rồi hoàn các khoản không ai biết, như người trực sẽ làm sau khi chuyển vùng
  python3 - "http://localhost:$port" > "$OUT/.statement" <<'PY'
import datetime as d, json, sys, time, urllib.request as u
def call(path, body=None):
    q = u.Request(sys.argv[1] + path + ("&" if "?" in path else "?") + "cell=1", data=body and json.dumps(body).encode(), headers={"Content-Type": "application/json", "X-User-Id": "1"})
    return json.load(u.urlopen(q, timeout=60))
now = d.datetime.now(d.timezone.utc); at = lambda s: (now + d.timedelta(seconds=s)).isoformat().replace("+00:00", "Z")
t = time.time(); run = call("/api/admin/statement-checks", {"from": at(-3600), "to": at(5)}); took = time.time() - t
issues = call("/api/admin/payment-issues?limit=500")["issues"]; unknown = [i["reference"] for i in issues if i["kind"] == "UNKNOWN"]
refunds = call("/api/admin/payment-issues/refund", {"references": unknown}) if unknown else {"refunded": [], "failed": []}
again = call("/api/admin/statement-checks", {"from": at(-3600), "to": at(5)})
print(json.dumps({"seconds": round(took, 2), "run": run, "unknown": len(unknown), "otherKinds": [i["kind"] for i in issues if i["kind"] != "UNKNOWN"], "refunded": len(refunds["refunded"]), "refundFailed": refunds["failed"], "issuesLeft": again["issues"]}))
PY
  promises "$name" "db-c1-$w" > "$OUT/.after"
  python3 - "$OUT" "$name" "$settled" "$(invariants "$perf" $port)" <<'PY'
import collections, json, os, re, sys
out, name, settled, inv = sys.argv[1:]
r = json.load(open(f"{out}/{name}.json")); r["promises"] = p = json.load(open(f"{out}/.report")); r["statementCheck"] = c = json.load(open(f"{out}/.statement")); r["promisesAfterRefunds"] = json.load(open(f"{out}/.after")); r["settledS"] = json.loads(settled); r["invariants"] = inv
ev = [(m[1], int(m[2]), m[3], m[4]) for l in open(f"{out}/.{name}.log") if (m := re.search(r'@ (\w) (\d+) (\w+) ([^"\n]*)', l))]
def gap(kind, who): # khoảng dài nhất không ai làm được bước này
    at = [0] + sorted(t for k, t, h, _ in ev if k == kind and h in who and t < 35000) + [35000] # tính cả khoảng ngừng kéo tới hết giờ bán
    return max(((b - a) / 1000, a / 1000) for a, b in zip(at, at[1:]))
r["longestPause"] = {f"{label}-{who}": dict(zip(("seconds", "from"), gap(k, [who]))) for k, label in (("V", "hold"), ("S", "pay")) for who in ("vn", "eu")}
r["errors"] = dict(collections.Counter(x[3] for x in ev if x[0] == "E").most_common()); r["denied"] = dict(collections.Counter(re.sub(r'[0-9a-f-]{13,}', ':id', x[3]) for x in ev if x[0] == "X")); r["gaveUp"] = sum(x[0] == "G" for x in ev)
tl = [l.split() for l in open(f"{out}/{name}.timeline")]; r["timelineS"] = {n: (int(t) - int(tl[0][0])) / 1000 for t, n in tl}
json.dump(r, open(f"{out}/{name}.json", "w"), indent=2, ensure_ascii=False); os.remove(f"{out}/{name}.timeline")
g = r["longestPause"]
print(f"{name:13} hold {p['holds']} (mất {p['holdsLost']}) | đơn {p['orders']} (mất {p['ordersLost']}) | đã thu tiền {p['paid']}: có vé {p['paidGotTicket']}, hoàn {p['paidRefunded']}, MẤT TRẮNG {p['paidGotNothing']}"
      f" | cổng thu mà không ai biết {p['moneyNobodyKnows']} | vừa hoàn vừa có vé {p['refundedButHasTicket']} | đã thấy QR {p['qrShown']} (chết {p['qrDead']})"
      f"\n{'':13} ngừng giữ vé: " + ", ".join(f"{w} {g['hold-' + w]['seconds']}s" for w in ("vn", "eu")) + " | ngừng nhận tiền: " + ", ".join(f"{w} {g['pay-' + w]['seconds']}s" for w in ("vn", "eu"))
      + f" | mốc {r['timelineS']} | yên sau {settled}s | bỏ cuộc {r['gaveUp']} | bị báo không có {sum(r['denied'].values())} | invariant {inv}"
      f"\n{'':13} đối chiếu sao kê: {c['run']['transactions']} khoản trong {c['seconds']}s, thấy {c['unknown']} khoản không ai biết, {len(c['otherKinds'])} loại khác, tự ghi nhận {c['run']['applied']}"
      f" | hoàn {c['refunded']} | sau đó: mất trắng {r['promisesAfterRefunds']['paidGotNothing']}, còn lệch {c['issuesLeft']}", flush=True)
PY
}

python3 scripts/bench_machine.py > "$OUT/machine.json"
./gradlew bootJar -q && dc build -q app-c1-vn >/dev/null 2>&1
for p in $PART; do case $p in latency) latency_part ;; hot) hot_part ;; outage) for s in $SCENARIOS; do outage "$s"; done ;; esac; done
rm -f "$OUT"/.[a-z]*
