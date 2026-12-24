#!/usr/bin/env bash
# Vận hành stack hai vùng (compose.regions.yaml, ADR-0024). Thay cho người trực và cho Patroni: mọi quyết định chuyển vùng đều do người ra lệnh.
#   up                     dựng cả hai vùng, nối bản sao, đặt độ trễ RTT ms (mặc định 180)
#   status                 ai đang làm chủ, bản sao trễ bao nhiêu, cửa vào đang gửi đi đâu
#   latency <ms>           đổi thời gian khứ hồi giữa hai vùng
#   cut | heal             cắt / nối lại mạng giữa hai vùng (gói tin mất hút, không ai báo đóng kết nối)
#   kill <vn|eu>           cả vùng chết
#   failover <1|2>         nâng bản sao của cụm lên làm chủ, cửa vào chuyển theo. Làm được cả khi vùng cũ đã chết
#   alone <1|2>            cho chủ hiện tại của cụm nhận tiền mà không cần bản sao (vùng kia chết hẳn). KHÔNG dùng khi chưa chắc nó đã chết
#   rejoin <1|2>           vùng đã mất quyền làm chủ xoá dữ liệu cũ, chép lại từ chủ mới và thành bản sao
#   down                   xoá sạch
set -euo pipefail
cd "$(dirname "$0")/.."
RTT=${RTT:-180}
WAN="localhost:${WAN_PORT:-58475}"
export UID GID=${GID:-$(id -g)}
dc() { docker compose -f compose.regions.yaml "$@"; }
sql() { local db=$1; shift; dc exec -T "$db" psql -U ticketing -d ticketing -v ON_ERROR_STOP=1 -Atq "$@"; }
running() { dc ps --status running --services 2>/dev/null | grep -qx "$1"; }
other() { [ "$1" = vn ] && echo eu || echo vn; }
is_primary() { [ "$(timeout 5 docker compose -f compose.regions.yaml exec -T "$1" psql -U ticketing -d ticketing -Atqc 'select pg_is_in_recovery()' 2>/dev/null)" = f ]; }
# Số timeline tăng một mỗi lần có bản sao được nâng lên làm chủ; 0 = là bản sao hoặc không trả lời
timeline() { local n; n=$(timeout 5 docker compose -f compose.regions.yaml exec -T "$1" psql -U ticketing -d ticketing -Atqc \
  "select case when pg_is_in_recovery() then 0 else ('x' || substr(pg_walfile_name(pg_current_wal_lsn()), 1, 8))::bit(32)::int end" 2>/dev/null) || true; echo "${n:-0}"; }
# Ai đang làm chủ cụm $1. Vùng cũ bị cô lập vẫn tưởng mình là chủ, và cửa vào ở đó cũng nói vậy, nên so timeline: nhầm ở đây thì rejoin xoá mất dữ liệu thật.
# Chủ đã chết và chưa ai lên thay thì mới hỏi cửa vào.
writer() { local v e r; v=$(timeline "db-c$1-vn"); e=$(timeline "db-c$1-eu")
  if [ "$v" -gt "$e" ]; then echo vn; elif [ "$e" -gt "$v" ]; then echo eu
  elif [ "$v" != 0 ]; then echo "cụm $1: cả hai vùng đều là chủ trên cùng timeline $v, phải tự xem" >&2; return 1
  else for r in vn eu; do running "edge-$r" && dc exec -T "edge-$r" cat /etc/nginx/cells/writers.map | awk -v c="$1" '$1 == c {sub(";", "", $2); print $2}' && return; done; fi; }
toxi() { curl -sSf -m 5 -X "$1" "$WAN$2" ${3:+-d "$3"} >/dev/null; }
proxies() { python3 -c "import json; print(*[p['name'] for p in json.load(open('infra/region/wan.json'))])"; }
wait_for() { local what=$1 i; shift; for i in $(seq "${TRIES:-120}"); do "$@" >/dev/null 2>&1 && return; sleep 0.5; done; echo "chờ mãi không thấy: $what" >&2; exit 1; }

latency() { local p s; for p in $(proxies); do for s in upstream downstream; do
  curl -s -o /dev/null -X DELETE "$WAN/proxies/$p/toxics/far-$s"
  [ "$1" = 0 ] || toxi POST "/proxies/$p/toxics" "{\"name\": \"far-$s\", \"type\": \"latency\", \"stream\": \"$s\", \"attributes\": {\"latency\": $(($1 / 2))}}"; done; done; }
cut_wan() { local p s; for p in $(proxies); do for s in upstream downstream; do toxi POST "/proxies/$p/toxics" "{\"name\": \"cut-$s\", \"type\": \"timeout\", \"stream\": \"$s\", \"attributes\": {\"timeout\": 0}}"; done; done; }
# Tắt rồi bật proxy để bỏ hẳn các kết nối đã chết trong lúc cắt
heal_wan() { local p s; for p in $(proxies); do for s in upstream downstream; do curl -s -o /dev/null -X DELETE "$WAN/proxies/$p/toxics/cut-$s"; done; toxi POST "/proxies/$p" '{"enabled": false}'; toxi POST "/proxies/$p" '{"enabled": true}'; done; }
healthy() { TRIES=300 wait_for "$1" dc exec -T gateway-db wget -qO- -T 2 "http://$1:8080/actuator/health"; }   # image của app không có wget
copies() { sql "$1" -c "alter system set synchronous_standby_names = '$2'" -c "select pg_reload_conf()" >/dev/null; }
streaming() { [ "$(sql "$1" -c "select count(*) from pg_stat_replication where state = 'streaming'")" -ge 1 ]; }
# ONLY_EDGE=eu: người trực không với tới được cửa vào của vùng kia, nên nó vẫn gửi tới chủ cũ
route() { local r; for r in ${ONLY_EDGE:-vn eu}; do running "edge-$r" && dc exec -T "edge-$r" sh -c "sed -i 's/^$1 .*/$1 $2;/' /etc/nginx/cells/writers.map && nginx -s reload" 2>/dev/null; done; sleep 0.5; }   # worker cũ của nginx còn nhận kết nối một lát

case ${1:-} in
  up)
    dc up -d db-c1-vn db-c2-eu gateway-db redis-vn redis-eu wan >/dev/null 2>&1
    TRIES=240 wait_for "database chủ" is_primary db-c1-vn; wait_for "database chủ" is_primary db-c2-eu
    # Bản sao chép dữ liệu lúc mạng còn nhanh. Cửa vào bật sau cùng: hỏi DNS lúc app chưa có thì nginx nhớ câu trả lời hỏng thêm một lúc
    dc up -d db-c2-vn db-c1-eu app-c1-vn app-c2-vn app-c1-eu app-c2-eu gateway >/dev/null 2>&1
    for d in db-c1-vn db-c2-eu; do wait_for "bản sao của $d" streaming $d; copies $d 'ANY 1 (*)'; done
    for a in app-c1-vn app-c2-vn app-c1-eu app-c2-eu gateway; do healthy "$a"; done
    dc up -d >/dev/null 2>&1
    for r in vn eu; do wait_for "cửa vào $r" dc exec -T "edge-$r" wget -qO- http://127.0.0.1:8080/edge/health; done
    latency "$RTT"; "$0" status ;;
  status)
    for c in 1 2; do w=$(writer $c); printf 'cụm %s: ghi ở %s' $c "$w"
      running "db-c$c-$w" && sql "db-c$c-$w" -c "select format(', bản sao: %s, trễ %s ms, chờ bản sao trước khi nhận tiền: %s', coalesce((select state || '/' || sync_state from pg_stat_replication limit 1), 'không có'),
        coalesce((select round(extract(epoch from write_lag) * 1000) from pg_stat_replication limit 1)::text, '?'), case current_setting('synchronous_standby_names') when '' then 'không' else 'có' end)"; done ;;
  latency) latency "$2" ;;
  cut) cut_wan ;;
  heal) heal_wan ;;
  kill) dc kill -s KILL "db-c1-$2" "db-c2-$2" "app-c1-$2" "app-c2-$2" "redis-$2" "edge-$2" >/dev/null 2>&1 ;;
  failover)
    from=$(writer "$2"); to=$(other "$from"); db="db-c$2-$to"
    # Chuyển vùng có kế hoạch: vùng cũ còn sống và còn nối được thì dừng nó trước, chờ bản sao nhận hết, nên không mất gì
    if [ "${PLANNED:-}" = 1 ]; then
      dc stop -t 15 "app-c$2-$from" >/dev/null 2>&1
      lsn=$(sql "db-c$2-$from" -c "select pg_current_wal_lsn()"); wait_for "bản sao nhận hết" sh -c "[ \"\$(docker compose -f compose.regions.yaml exec -T $db psql -U ticketing -d ticketing -Atqc \"select pg_last_wal_replay_lsn() >= '$lsn'::pg_lsn\")\" = t ]"
      dc stop "db-c$2-$from" >/dev/null 2>&1
    fi
    # Chủ mới chưa có bản sao nào, nên phải cho nó chạy một mình cho tới lúc rejoin
    sql "$db" -c "select pg_promote()" >/dev/null; copies "$db" ''
    route "$2" "$to"; echo "cụm $2: $from → $to" ;;
  alone) copies "db-c$2-$(writer "$2")" '' ;;
  rejoin)
    w=$(writer "$2"); old=$(other "$w"); db="db-c$2-$old"
    dc rm -sfv "$db" "app-c$2-$old" >/dev/null 2>&1
    port=$([ "$2$w" = 1vn ] && echo 5411; [ "$2$w" = 1eu ] && echo 5412; [ "$2$w" = 2vn ] && echo 5421; [ "$2$w" = 2eu ] && echo 5422; true)
    override=$(mktemp); trap 'rm -f "$override"' EXIT
    printf 'services:\n  %s:\n    user: postgres\n    entrypoint: ["/standby.sh"]\n    command: ["-c", "config_file=/etc/postgresql/postgres.conf"]\n    environment: { PRIMARY_HOST: wan, PRIMARY_PORT: %s }\n' "$db" "$port" > "$override"
    docker compose -f compose.regions.yaml -f "$override" up -d "$db" "redis-$old" "app-c$2-$old" >/dev/null 2>&1
    TRIES=240 wait_for "bản sao bắt kịp" streaming "db-c$2-$w"; copies "db-c$2-$w" 'ANY 1 (*)'
    healthy "app-c$2-$old"; dc up -d --no-deps "edge-$old" >/dev/null 2>&1
    wait_for "cửa vào $old" dc exec -T "edge-$old" wget -qO- http://127.0.0.1:8080/edge/health; ONLY_EDGE=$old route "$2" "$w"
    echo "cụm $2: $old là bản sao của $w" ;;
  down) dc --profile loadtest down -v --remove-orphans >/dev/null 2>&1 ;;
  *) sed -n '2,13p' "$0"; exit 1 ;;
esac
