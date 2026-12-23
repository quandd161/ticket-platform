// Kịch bản 3 (HANDOFF §8) — bão callback thanh toán: mỗi user giữ 1 vé → checkout → mở giao dịch → trả tiền, trong khi cổng
// giả lập gửi webhook trùng, trễ, mất và thỉnh thoảng lỗi. Chạy qua scripts/bench-payment-storm.sh để có phần kiểm tra cuối.
import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { textSummary } from 'https://jslib.k6.io/k6-summary/0.1.0/index.js';
import { createGaPerformance } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const ORDERS = parseInt(__ENV.ORDERS || '3000');
const VUS = parseInt(__ENV.VUS || '100');
const OUT = __ENV.OUT || `payment-storm-${Date.now()}.json`;
const GATEWAY = {
  latencyMs: parseInt(__ENV.LATENCY_MS || '50'),
  failureRate: parseFloat(__ENV.FAILURE_RATE || '0.05'),
  duplicateWebhookRate: parseFloat(__ENV.DUPLICATE_RATE || '0.5'),
  webhookDelayMs: parseInt(__ENV.WEBHOOK_DELAY_MS || '30000'),
  dropWebhookRate: parseFloat(__ENV.DROP_RATE || '0.1'),
};

const paid = new Counter('gateway_paid');
const declined = new Counter('gateway_declined');
const gatewayRetries = new Counter('gateway_retries');
const failed = new Counter('flow_failed');
const checkoutMs = new Trend('checkout_ms', true);
const startMs = new Trend('start_payment_ms', true);

export const options = {
  scenarios: { storm: { executor: 'shared-iterations', vus: VUS, iterations: ORDERS, maxDuration: '5m' } },
  thresholds: { flow_failed: ['count==0'] },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const label = `storm-${Date.now()}`;
  const ids = createGaPerformance(BASE_URL, ORDERS + parseInt(__ENV.SPARE || '0'), label); // SPARE: vé thừa, để thử giữ vé sau bão
  http.put(`${BASE_URL}/mock-gateway/config`, JSON.stringify(GATEWAY), { headers: { 'Content-Type': 'application/json' } });
  return { ...ids, label };
}

function post(path, user, key, body, name) {
  return http.post(`${BASE_URL}${path}`, body ? JSON.stringify(body) : null, {
    headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': key }, tags: { name },
  });
}

export default function (data) {
  const user = exec.scenario.iterationInTest + 1;
  const key = `${data.label}-${user}`;
  const hold = post(`/api/performances/${data.performanceId}/holds`, user, key, { gaInventoryId: data.gaInventoryId, quantity: 1 }, 'POST /holds');
  if (hold.status !== 201) return failed.add(1);
  const order = post(`/api/holds/${hold.json('holdId')}/checkout`, user, key, null, 'POST /checkout');
  if (order.status !== 201) return failed.add(1);
  checkoutMs.add(order.timings.duration);
  let payment;
  for (let i = 0; i < 10; i++) {
    payment = post(`/api/orders/${order.json('orderId')}/payments`, user, key, null, 'POST /payments');
    if (payment.status !== 503) break;
    gatewayRetries.add(1);
  }
  if (payment.status !== 200) return failed.add(1);
  startMs.add(payment.timings.duration);
  const outcome = Math.random() < 0.9 ? 'SUCCESS' : 'FAIL';
  const res = http.post(`${BASE_URL}${payment.json('redirectUrl')}?outcome=${outcome}`, null, { tags: { name: 'pay' } });
  if (res.status !== 200) return failed.add(1);
  (outcome === 'SUCCESS' ? paid : declined).add(1);
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  const trend = (m) => (data.metrics[m] ? data.metrics[m].values : null);
  const result = {
    performanceId: data.setup_data.performanceId, orders: ORDERS, vus: VUS, gateway: GATEWAY,
    gatewayPaid: count('gateway_paid'), gatewayDeclined: count('gateway_declined'),
    gatewayRetries: count('gateway_retries'), flowFailed: count('flow_failed'),
    durationS: data.state.testRunDurationMs / 1000,
    checkoutMs: trend('checkout_ms'), startPaymentMs: trend('start_payment_ms'),
  };
  return { stdout: textSummary(data, { indent: ' ' }), [`/results/${OUT}`]: JSON.stringify(result, null, 2) };
}
