#!/usr/bin/env bash
# Dashboard cho ban tổ chức (ADR-0020).
#   scripts/dashboard.sh up [db]     bật Debezium + service dashboard, đọc từ database [db]: ticketing (monolith, mặc định) hoặc core (bản tách service)
#   scripts/dashboard.sh status      trạng thái connector và lượng WAL đang bị giữ lại
#   scripts/dashboard.sh down [db]   tắt, và XOÁ replication slot
# Tắt bằng `docker compose stop connect` thì slot vẫn còn, Postgres giữ lại WAL chờ nó (tối đa max_slot_wal_keep_size).
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
DB=${2:-ticketing}
[ "$DB" = core ] && default_prefix=split. || default_prefix=
export TOPIC_PREFIX=${DASHBOARD_TOPIC_PREFIX:-${default_prefix}}
SLOT="dashboard_$DB"
CONNECT="http://localhost:${CONNECT_PORT:-58083}"
sql() { docker compose exec -T postgres psql -U ticketing -d "$DB" -Atq "$@"; }
wait_for() { # $1 = service, $2 = địa chỉ
  for _ in $(seq 60); do
    curl -sf "$2" >/dev/null && return
    [ "$(docker inspect -f '{{.RestartCount}}' "ticketing-$1-1")" -lt 2 ] || break
    sleep 1
  done
  echo "$1 không khởi động được: docker logs ticketing-$1-1" >&2; exit 1
}
config() { sed "s/@DB@/$DB/; s/@SLOT@/$SLOT/; s/@TOPIC_PREFIX@/$TOPIC_PREFIX/" infra/debezium/connector.json; }
connect_api() { # Connect nhận request từ trước khi vào nhóm xong, lúc đó trả 409: thử lại
  local method=$1 path=$2 body answer; shift 2
  [ $# = 0 ] || body=$(cat)
  for _ in $(seq 20); do
    answer=$(curl -sS --fail-with-body -X "$method" -H 'Content-Type: application/json' ${body:+-d "$body"} "$CONNECT$path" 2>&1) && return
    sleep 1
  done
  echo "Connect từ chối $method $path: $answer" >&2; exit 1
}

case "${1:-}" in
up)
  [ "$(sql -c "select to_regclass('cdc_heartbeat') is not null")" = t ] || { echo "Database $DB chưa có migration V14: chạy app một lần trước" >&2; exit 1; }
  DASHBOARD_TOPIC_PREFIX=$TOPIC_PREFIX docker compose --profile dashboard up -d connect dashboard
  # Dashboard tạo các topic (compact) trước, để Debezium không tự tạo với cấu hình khác
  wait_for dashboard "localhost:${DASHBOARD_PORT:-58081}/actuator/health"
  wait_for connect "$CONNECT/connectors"
  # Chưa có slot mà còn offset (lần trước tắt dở, hoặc DB đã tạo lại) thì Debezium tưởng đã chụp rồi và dashboard trống trơn: đăng ký ở
  # trạng thái dừng, xoá offset, rồi mới cho chạy
  if [ -z "$(sql -c "select 1 from pg_replication_slots where slot_name = '$SLOT'")" ]; then
    curl -s -X DELETE "$CONNECT/connectors/$SLOT" >/dev/null
    config | sed "1s/.*/{ \"name\": \"$SLOT\", \"initial_state\": \"STOPPED\", \"config\": {/; \$a }" | connect_api POST /connectors -
    connect_api DELETE "/connectors/$SLOT/offsets"
    connect_api PUT "/connectors/$SLOT/resume"
  else
    config | connect_api PUT "/connectors/$SLOT/config" -
  fi
  state=
  for _ in $(seq 60); do
    state=$(curl -s "$CONNECT/connectors/$SLOT/status" | python3 -c "import json, sys; t = json.load(sys.stdin).get('tasks') or [{}]; print(t[0].get('state', ''), t[0].get('trace', '')[:400])" 2>/dev/null) || true
    case $state in RUNNING*) break ;; FAILED*) break ;; esac; sleep 1
  done
  [[ $state == RUNNING* ]] || { echo "Debezium không chạy được: $state" >&2; exit 1; }
  echo "http://localhost:${DASHBOARD_PORT:-58081}/dashboard"
  ;;
status)
  curl -s "$CONNECT/connectors?expand=status" | python3 -c "
import json, sys
for n, c in json.load(sys.stdin).items():
    print(n, c['status']['connector']['state'], [t['state'] for t in c['status']['tasks']])" || echo "Connect chưa chạy"
  sql -c "select slot_name, active, wal_status, pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) as wal_giu_lai from pg_replication_slots"
  ;;
down)
  curl -s -X DELETE "$CONNECT/connectors/$SLOT" >/dev/null || true
  docker compose --profile dashboard stop connect
  docker compose --profile dashboard rm -fs dashboard   # cả bảng RocksDB trong container, vì các topic nguồn sắp bị xoá
  for _ in $(seq 20); do [ "$(sql -c "select active from pg_replication_slots where slot_name = '$SLOT'")" = t ] || break; sleep 0.5; done
  sql -c "select pg_drop_replication_slot(slot_name) from pg_replication_slots where slot_name = '$SLOT'" -c "drop publication if exists dashboard" >/dev/null
  # Bật lại thì chụp từ đầu: không có slot thì những thay đổi ở giữa không ai giữ
  for t in $(docker compose exec -T redpanda rpk topic list | awk -v p="$TOPIC_PREFIX" 'index($1, p "cdc") == 1 || index($1, "__debezium-heartbeat." p "cdc") == 1 || index($1, p "dashboard") == 1 {print $1}'); do
    docker compose exec -T redpanda rpk topic delete "$t" >/dev/null
  done
  docker compose exec -T redpanda rpk group delete "${TOPIC_PREFIX}dashboard" >/dev/null 2>&1 || true
  ;;
*) grep '^#  ' "$0"; exit 1 ;;
esac
