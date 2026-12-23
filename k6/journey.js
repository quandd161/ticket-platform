// Trọn một lần mua: giữ vé → checkout → mở thanh toán → trả tiền, RATE đơn mỗi giây, đều đặn. Dùng để tính chi phí mỗi đơn (scripts/bench-cost.sh),
// nên tốc độ cố định và thấp hơn sức chịu: hai cấu hình làm cùng một lượng việc.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { createGaPerformance } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL;
const RATE = parseInt(__ENV.RATE || '100');
const SECONDS = parseInt(__ENV.SECONDS || '20');
const paid = new Counter('paid');
const failed = new Counter('flow_failed');
const journeyMs = new Trend('journey_ms', true);

export const options = {
  scenarios: { buy: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${SECONDS}s`, preAllocatedVUs: 200, maxVUs: 400 } },
  summaryTrendStats: ['med', 'p(99)', 'max'],
};

export function setup() {
  const label = `journey-${Date.now()}`;
  const ids = createGaPerformance(BASE_URL, RATE * SECONDS + 1000, label);
  http.put(`${BASE_URL}/mock-gateway/config`, JSON.stringify({ latencyMs: 0, failureRate: 0, duplicateWebhookRate: 0, webhookDelayMs: 100, dropWebhookRate: 0 }),
    { headers: { 'Content-Type': 'application/json' } });
  return { ...ids, label };
}

export default function (d) {
  const user = exec.scenario.iterationInTest + 1;
  const start = Date.now();
  const post = (path, body) => http.post(`${BASE_URL}${path}`, body ? JSON.stringify(body) : null,
    { headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${d.label}-${user}` } });
  const hold = post(`/api/performances/${d.performanceId}/holds`, { gaInventoryId: d.gaInventoryId, quantity: 1 });
  if (hold.status !== 201) return failed.add(1);
  const order = post(`/api/holds/${hold.json('holdId')}/checkout`, null);
  if (order.status !== 201) return failed.add(1);
  const payment = post(`/api/orders/${order.json('orderId')}/payments`, null);
  if (payment.status !== 200) return failed.add(1);
  if (post(`${payment.json('redirectUrl')}?outcome=SUCCESS`, null).status !== 200) return failed.add(1);
  journeyMs.add(Date.now() - start);
  paid.add(1);
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  return { [`/results/${__ENV.OUT}`]: JSON.stringify({ performanceId: data.setup_data.performanceId, rate: RATE, seconds: SECONDS, paid: count('paid'),
    failed: count('flow_failed'), dropped: count('dropped_iterations'), journeyMs: data.metrics.journey_ms.values }) };
}
