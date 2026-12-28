#!/usr/bin/env bash
# P7, kịch bản 5: phá từng thứ một trong lúc 40 khách đang mua vé, rồi đối chiếu mọi điều đã hứa với khách (vé, đơn, tiền) với DB.
#   scripts/chaos.sh                        mọi kịch bản, ~80 giây mỗi cái
#   SCENARIOS="v3:redis-failover" scripts/chaos.sh
# Kịch bản = <v2b|v3>:<tên>:
#   kill-app         giết 1 trong 2 instance, 10 giây sau bật lại (worker ghi sổ, relay, các job đều nằm trong app)
#   redis-restart    giết Redis, 5 giây sau bật lại từ AOF
#   redis-failover   đường sao chép đứt 1 giây thì primary chết hẳn; replica lên thay, thay đổi của giây cuối mất
#   redis-failover-kafka-down   như trên, nhưng Kafka chết trước đó 3 giây nên thay đổi ở Redis chưa tới được Postgres
#   kafka-down       Redpanda chết 12 giây
#   postgres-crash   giết Postgres, 5 giây sau bật lại
#   postgres-silent  mạng tới Postgres đứng 10 giây: kết nối không đứt nhưng không có gì đi qua
#   postgres-host-gone   máy database biến mất (không ai trả lời, kể cả báo đóng kết nối), máy khác lên thay dưới cùng tên, IP khác
#   redis-host-gone  như trên, với Redis; máy mới có đủ dữ liệu
#   redis-full       bộ nhớ Redis bị thứ khác chiếm hết trong 12 giây rồi được dọn (ADR-0027)
#   none             không phá gì, để so
# Stack riêng (compose.chaos.yaml), xoá sạch khi xong. KEEP=1 để giữ lại mà xem.
set -euo pipefail
cd "$(dirname "$0")/.."
ALL="v3:none v3:kill-app v3:redis-restart v3:redis-failover v3:redis-failover-kafka-down v3:redis-full v3:kafka-down v3:postgres-crash v3:postgres-silent v3:postgres-host-gone v3:redis-host-gone v2b:kill-app v2b:postgres-crash v2b:postgres-silent v2b:postgres-host-gone"
SCENARIOS=${SCENARIOS:-$ALL}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-chaos}
OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
TOXI="localhost:${TOXIPROXY_PORT:-58474}"
APP1="localhost:${CHAOS_APP1_PORT:-58091}"; APP2="localhost:${CHAOS_APP2_PORT:-58092}"
dc() { docker compose -f compose.chaos.yaml "$@"; }
sql() { dc exec -T postgres psql -U ticketing -d ticketing -v ON_ERROR_STOP=1 -Atq "$@"; }
toxi() { curl -sSf -X "$1" "$TOXI$2" ${3:+-d "$3"} >/dev/null; }
NET_PREFIX=ticketing-chaos; NET=${NET_PREFIX}_default
down() { [ -n "${KEEP:-}" ] || dc --profile loadtest down -v --remove-orphans >/dev/null 2>&1; }
trap down EXIT
wait_up() { for _ in $(seq 90); do curl -sf -m 2 "$1/api/events?limit=1" >/dev/null && return; sleep 1; done; echo "app không lên ($1)" >&2; exit 1; }

host_gone() { # rút dây mạng của lối vào $1; lối vào thứ hai nhận tên đó. Phía sau vẫn là một server, nên coi như replica không thiếu gì
  # Nối máy mới trước khi rút máy cũ, để nó không được cấp lại đúng IP cũ: khi đó kết nối cũ bị từ chối ngay, không còn là "biến mất"
  docker network disconnect "$NET" "$NET_PREFIX-$1-standby-1"; docker network connect --alias "$1" "$NET" "$NET_PREFIX-$1-standby-1"
  docker network disconnect "$NET" "$NET_PREFIX-$1-1"
}
break_it() {
  case $1 in
    none) ;;
    kill-app) dc kill -s KILL app2; sleep 10; dc start app2 ;;
    redis-restart) dc kill -s KILL redis-primary; sleep 5; dc start redis-primary ;;
    redis-failover)
      # Cắt đường sao chép chứ không làm chậm: toxiproxy vẫn giao nốt dữ liệu đang bị làm chậm, kể cả sau khi primary đã chết
      toxi POST /proxies/replication '{"enabled": false}'; sleep 1
      dc kill -s KILL redis-primary
      sleep 3   # thời gian để ai đó phát hiện ra; ở đây là script chứ không phải Sentinel
      dc exec -T redis-replica redis-cli replicaof no one
      # Xoá rồi tạo lại: đổi upstream của proxy đang có nhiều kết nối dở thì toxiproxy treo và trả 503. Xoá cũng có khi 503, nên làm tới khi được
      for _ in $(seq 10); do
        curl -s -m 5 -o /dev/null -X DELETE "$TOXI/proxies/redis" || true
        curl -s -m 5 -o /dev/null -d '{"name": "redis", "listen": "0.0.0.0:6379", "upstream": "redis-replica:6379"}' "$TOXI/proxies" || true
        curl -s -m 5 "$TOXI/proxies/redis" | grep -q redis-replica && return; sleep 0.5
      done
      echo "không chuyển được proxy sang replica" >&2; return 1 ;;
    redis-failover-kafka-down) dc kill -s KILL redpanda; sleep 3; break_it redis-failover || return 1; dc start redpanda ;;
    redis-full)
      docker update --restart unless-stopped "$NET_PREFIX-redis-primary-1"   # như compose.yaml: chết vì hết RAM thì tự bật lại
      local limit used; limit=$(dc exec -T redis-primary redis-cli config get maxmemory | tail -1 | tr -d '\r')
      # Ghi rác vào DB 5 tới khi Redis từ chối (hoặc chết). Client ghi rác vừa ngắt là trống ra một ít, nên hạ trần xuống để nó đầy hẳn trong 12 giây
      dc exec -T redis-primary timeout 30 sh -c 'until redis-benchmark -q -n 25000 -c 10 -P 50 -t set -d 1000 -r 1000000000 --dbnum 5 2>&1 | grep -q OOM; do :; done' || true
      if [ "$limit" -gt 0 ]; then
        used=$(dc exec -T redis-primary redis-cli info memory | tr -d '\r' | awk -F: '$1 == "used_memory" {print $2}')
        dc exec -T redis-primary redis-cli config set maxmemory $((used * 9 / 10))
      fi
      echo "FULL $(date +%s)"; sleep 12; echo "FREE $(date +%s)"
      dc exec -T redis-primary redis-cli config set maxmemory "$limit" || true; dc exec -T redis-primary redis-cli -n 5 flushdb async || true ;;
    kafka-down) dc kill -s KILL redpanda; sleep 12; dc start redpanda ;;
    postgres-crash) dc kill -s KILL postgres; sleep 5; dc start postgres ;;
    postgres-host-gone) host_gone db
      sql -c "select pg_terminate_backend(pid) from pg_stat_activity where backend_type = 'client backend' and pid <> pg_backend_pid()" ;;  # máy mới không có các phiên cũ
    redis-host-gone) host_gone cache ;;
    postgres-silent) toxi POST /proxies/postgres/toxics '{"name": "silent", "type": "timeout", "attributes": {"timeout": 0}}'
      toxi POST /proxies/postgres/toxics '{"name": "silent-up", "type": "timeout", "stream": "upstream", "attributes": {"timeout": 0}}'
      sleep 10; toxi DELETE /proxies/postgres/toxics/silent; toxi DELETE /proxies/postgres/toxics/silent-up ;;
  esac
}

run() { # $1 = v2b|v3, $2 = kịch bản
  local name="$1-$2" stuck try k6 perf t0 settled=null inv report
  dc --profile loadtest down -v --remove-orphans >/dev/null 2>&1
  export GA_STRATEGY; GA_STRATEGY=$([ "$1" = v3 ] && echo V3_REDIS_KAFKA || echo V2B_LOCK_LATE_PRECHECK)
  for try in 1 2 3; do # cổng 5xxxx nằm trong dải cổng tạm của Linux: thỉnh thoảng một kết nối đi ra ngoài đang chiếm nó
    dc up -d >"$OUT_DIR/.up.log" 2>&1 && break
    [ "$try" -lt 3 ] || { tail -5 "$OUT_DIR/.up.log" >&2; exit 1; }; sleep 5
  done
  wait_up "$APP1"; wait_up "$APP2"
  rm -f "$OUT_DIR/.$name.promises"   # k6 ghi nối tiếp vào file cũ
  dc --profile loadtest run --rm -q -T -e OUT="$BATCH/$name.json" k6 run -q --console-output "/results/$BATCH/.$name.promises" /scripts/chaos.js >"$OUT_DIR/.k6.log" 2>&1 & k6=$!
  sleep 14   # k6 cần ~2 giây để tạo suất diễn; phá vào khoảng giây thứ 10 của 25 giây bán
  break_it "$2" >"$OUT_DIR/.break.log" 2>&1 || { cat "$OUT_DIR/.break.log" >&2; exit 1; }
  wait $k6 || { tail -5 "$OUT_DIR/.k6.log" >&2; exit 1; }
  perf=$(python3 -c "import json; print(json.load(open('$OUT_DIR/$name.json'))['performanceId'])")
  t0=$(date +%s)   # yên = không còn hold chờ hết hạn, không còn tiền chờ xử lý, mọi đơn trả tiền đã có vé, và invariant đúng
  for _ in $(seq 90); do
    inv=$(curl -s -m 5 "$APP1/api/admin/invariants/$perf" || true)
    if python3 -c 'import json, sys; sys.exit(not json.loads(sys.argv[1])["ok"])' "$inv" 2>/dev/null && [ "$(sql -c "select (select count(*) from hold where status = 'ACTIVE') + (select count(*) from orders where status in ('RESERVED', 'PAYMENT_PROCESSING', 'CONFIRMING', 'PAID'))
        + (select count(*) from payment where status in ('INITIATED', 'RECEIVED', 'REFUND_PENDING'))")" = 0 ]; then settled=$(($(date +%s) - t0)); break; fi
    sleep 1
  done
  # Có khách bỏ cuộc, hoặc sau 90 giây hệ thống chưa yên: giữ log và tình trạng Kafka để tìm lý do
  if [ "$settled" = null ] || [ "$(python3 -c "import json; print(json.load(open('$OUT_DIR/$name.json'))['gaveUp'])")" != 0 ]; then { dc exec -T redpanda timeout 10 rpk group describe inventory-ledger; cat "$OUT_DIR/.break.log"; dc logs --no-color --timestamps toxiproxy redpanda app1 app2; } 2>&1 | grep -vE ' at |\.\.\. [0-9]+' > "$OUT_DIR/$name.log"; fi
  stuck=$(for a in "$APP1" "$APP2"; do for _ in 1 2 3 4 5 6 7 8; do curl -s -m 5 "$a/actuator/prometheus" | awk '/^hikaricp_connections_active/ {print int($2)}'; sleep 0.2; done | sort -n | head -1; done | awk '{n += $1} END {print n + 0}')
  report=$({ echo "create temp table promise (kind text, id uuid, hold uuid); copy promise from stdin with (delimiter ' ', null '');"
    python3 - "$OUT_DIR/.$name.promises" <<'PY'
import re, sys
for l in open(sys.argv[1]):
    m = re.search(r'\b([HOP]) ([0-9a-f-]{36})(?: ([0-9a-f-]{36}))?', l)
    if m: print(m[1], m[2], m[3] or "")
PY
    cat <<'Q'
\.
select json_build_object(
  'holdsPromised', (select count(*) from promise where kind = 'H'),
  'holdsLost', (select count(*) from promise p where kind = 'H' and not exists (select 1 from hold where id = p.id)),
  'ordersPromised', (select count(*) from promise where kind = 'O'),
  'ordersLost', (select count(*) from promise p where kind = 'O' and not exists (select 1 from orders where id = p.id)),
  'moneyTaken', (select count(*) from promise where kind = 'P'),
  -- Trả tiền rồi thì phải có vé, hoặc được hoàn tiền
  'paidGotTickets', (select count(*) from promise p join orders o on o.id = p.id where kind = 'P' and o.status = 'TICKET_ISSUED'),
  'paidRefunded', (select count(*) from promise p where kind = 'P' and exists (select 1 from payment where order_id = p.id and status = 'REFUNDED')),
  'paidGotNothing', (select count(*) from promise p left join orders o on o.id = p.id where kind = 'P' and o.status is distinct from 'TICKET_ISSUED'
                     and not exists (select 1 from payment where order_id = p.id and status = 'REFUNDED')),
  'soldTicketsBackInStock', (select count(*) from orders o join hold h on h.id = o.hold_id where o.status in ('PAID', 'TICKET_ISSUED') and h.status <> 'CONVERTED'),
  'ticketsIssued', (select count(*) from ticket));
Q
  } | sql -f -)
  python3 - "$OUT_DIR" "$name" "$settled" "$report" "$inv" "$stuck" <<'PY'
import json, re, sys
out, name, settled, report, inv, stuck = sys.argv[1:]
r = json.load(open(f"{out}/{name}.json")); r["scenario"] = name; r["settledS"] = json.loads(settled); r["promises"] = json.loads(report); r["dbConnectionsStuck"] = int(stuck)
r["invariants"] = json.loads(inv) if inv.startswith("{") else None
at = [int(m[1]) for l in open(f"{out}/.{name}.promises") if (m := re.search(r'\bE (\d+) \d+', l))]
r["errorWindowS"] = [min(at), max(at)] if at else None
full = {k: int(t) for k, t in re.findall(r"^(FULL|FREE) (\d+)", open(f"{out}/.break.log").read(), re.M)}
if full: # Trong lúc Redis đầy: khách mới bị từ chối, khách đang mua dở vẫn đi tiếp được không?
    from datetime import datetime
    from collections import Counter
    seen = [(datetime.fromisoformat(m[1]).timestamp(), m[2], m[3]) for l in open(f"{out}/.{name}.promises") if (m := re.search(r'time="([^"]+)".*?\b([HOPE]) \S+?(?: (\d+))?(?=[" ]|$)', l))]
    seen = [(kind, status) for t, kind, status in seen if full["FULL"] + 1 <= t < full["FREE"]]
    r["whileFull"] = {k: sum(kind == k for kind, _ in seen) for k in "HOPE"}
    r["whileFull"]["errors"] = Counter(s or "?" for kind, s in seen if kind == "E")
    w = r["whileFull"]
    print(f"{'':20} lúc Redis đầy: {w['H']} hold mới, {w['O']} đơn, {w['P']} lần trả tiền, lỗi theo mã {dict(w['errors'])}")
json.dump(r, open(f"{out}/{name}.json", "w"), indent=2, ensure_ascii=False)
p = r["promises"]; ok = (r["invariants"] or {}).get("ok")
print(f"{name:20} hold {p['holdsPromised']} (mất {p['holdsLost']}) | trả tiền {p['moneyTaken']}: có vé {p['paidGotTickets']}, hoàn {p['paidRefunded']}, MẤT TRẮNG {p['paidGotNothing']}"
      f" | vé đã bán quay lại kho {p['soldTicketsBackInStock']} | lỗi {r['errors']}/{r['requests']} request, giây {r['errorWindowS']}, bị từ chối {r['refused']}, bỏ cuộc {r['gaveUp']}"
      f" | chờ lâu nhất {r['stepMs']['max'] / 1000:.1f}s | kết nối DB treo {r['dbConnectionsStuck']}/40 | yên sau {r['settledS']}s | invariant {'ĐÚNG' if ok else 'SAI'}", flush=True)
if r["gaveUp"] or r["settledS"] is None:
    print("     có khách bỏ cuộc hoặc không yên lại, log ở", f"{out}/{name}.log", flush=True)
if not ok:
    print("    ", json.dumps({k: v for k, v in (r["invariants"] or {}).items() if k not in ("performanceId", "seats")}), flush=True)
PY
}

python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
./gradlew bootJar -q && dc build -q app1 app2 >/dev/null 2>&1
for s in $SCENARIOS; do run "${s%%:*}" "${s#*:}"; done
rm -f "$OUT_DIR"/.[a-z]*
