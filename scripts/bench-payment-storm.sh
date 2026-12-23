#!/usr/bin/env bash
# Kịch bản 3: bão callback thanh toán, rồi chờ mọi payment có kết quả và kiểm tra tiền ↔ đơn ↔ vé.
#   scripts/bench-payment-storm.sh
#   STRATEGIES="V3_REDIS_KAFKA" ORDERS=5000 WEBHOOK_DELAY_MS=10000 scripts/bench-payment-storm.sh
# Webhook mất chỉ được phát hiện sau reconcile-after (1 phút), nên mỗi chiến lược mất khoảng 2 phút.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; [ -f .env ] && . <(grep -vE "^(UID|GID)=" .env); set +a
APP_PORT=${APP_PORT:-8080}
STRATEGIES=${STRATEGIES:-"V2B_LOCK_LATE_PRECHECK V3_REDIS_KAFKA"}
BATCH=${BATCH:-storm-$(date +%Y%m%d-%H%M%S)}
OUT_DIR="docs/benchmarks/raw/$BATCH"
mkdir -p "$OUT_DIR"
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
docker compose up -d --wait postgres redis redpanda prometheus >/dev/null 2>&1
./gradlew bootJar -q && docker compose --profile app build -q app >/dev/null 2>&1
psql() { docker compose exec -T postgres psql -U ticketing -d ticketing -Atq "$@"; }

for s in $STRATEGIES; do
  echo "##### $s"
  GA_STRATEGY=$s docker compose --profile app up -d --force-recreate app >/dev/null 2>&1
  for i in $(seq 60); do curl -sf localhost:$APP_PORT/actuator/health >/dev/null && break; sleep 1; done
  docker compose --profile loadtest run --rm -q -e BASE_URL=http://app:8080 -e OUT="$BATCH/$s.json" \
    ${ORDERS:+-e ORDERS=$ORDERS} ${VUS:+-e VUS=$VUS} ${WEBHOOK_DELAY_MS:+-e WEBHOOK_DELAY_MS=$WEBHOOK_DELAY_MS} \
    ${DROP_RATE:+-e DROP_RATE=$DROP_RATE} ${FAILURE_RATE:+-e FAILURE_RATE=$FAILURE_RATE} \
    k6 run -q /scripts/payment-storm.js > "$OUT_DIR/.k6.txt" 2>&1 || { tail -30 "$OUT_DIR/.k6.txt"; exit 1; }
  perf=$(python3 -c "import json;print(json.load(open('$OUT_DIR/$s.json'))['performanceId'])")
  t0=$(date +%s)
  for i in $(seq 240); do
    left=$(psql -c "select count(*) from payment p join orders o on o.id = p.order_id where o.performance_id = $perf and p.status in ('INITIATED', 'RECEIVED', 'REFUND_PENDING')")
    [ "$left" = 0 ] && break
    sleep 1
  done
  settle=$(( $(date +%s) - t0 )); sleep 2   # v3: chờ event cuối vào DB
  counts=$(psql -c "select json_build_object(
      'orders', (select json_object_agg(status, n) from (select status, count(*) n from orders where performance_id = $perf group by 1) a),
      'payments', (select json_object_agg(status, n) from (select p.status, count(*) n from payment p join orders o on o.id = p.order_id where o.performance_id = $perf group by 1) b),
      'webhook_events', (select count(*) from payment_webhook_event e join payment p on p.id = (e.payload->>'merchantRef')::uuid join orders o on o.id = p.order_id where o.performance_id = $perf))")
  curl -s localhost:$APP_PORT/actuator/prometheus | grep '^ticketing_payments_total' > "$OUT_DIR/.metrics.txt" || true
  curl -s localhost:$APP_PORT/api/admin/invariants/$perf > "$OUT_DIR/.inv.json"
  violations=$(cat scripts/check-invariants.sql scripts/check-invariants-payment.sql | docker compose exec -T postgres psql -U ticketing -d ticketing -At -v perf=$perf -f - | grep -vc '^---' || true)
  python3 - "$OUT_DIR" "$s" "$left" "$settle" "$counts" "$violations" <<'PY'
import json, re, sys
out, s, left, settle, counts, violations = sys.argv[1:]
f = f"{out}/{s}.json"; r = json.load(open(f))
r.update(strategy=s, unfinishedPayments=int(left), settleS=int(settle), db=json.loads(counts), sqlViolations=int(violations),
         invariants=json.load(open(f"{out}/.inv.json")),
         paymentMetrics={re.search('outcome="([^"]+)"', l)[1]: float(l.split()[-1]) for l in open(f"{out}/.metrics.txt")})
json.dump(r, open(f, "w"), indent=2, ensure_ascii=False)
paid = sum(r["db"]["orders"].get(s, 0) for s in ("PAID", "TICKET_ISSUED"))   # có vé rồi vẫn là đơn đã trả tiền
print(f"gateway thu tiền={r['gatewayPaid']} đơn PAID={paid} payments={r['db']['payments']} luồng lỗi={r['flowFailed']} "
      f"chưa xong={left} sau {settle}s | vi phạm SQL={violations} invariants_ok={r['invariants']['ok']}\n  metrics={r['paymentMetrics']}")
PY
done
rm -f "$OUT_DIR"/.k6.txt "$OUT_DIR"/.metrics.txt "$OUT_DIR"/.inv.json
