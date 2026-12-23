// Khách mua vé trong lúc hệ thống bị phá: giữ vé → checkout → trả tiền. Bước nào lỗi thì gửi lại đúng request đó (cùng Idempotency-Key),
// luân phiên hai instance như sau một load balancer. Mỗi điều đã được hứa với khách in ra một dòng, để scripts/chaos.sh đối chiếu với DB:
//   H <hold>  đã nhận 201 cho giữ vé     O <đơn> <hold>  đã nhận đơn     P <đơn>  cổng thanh toán đã thu tiền
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { createGaPerformance } from './lib/setup.js';

const APPS = ['http://app1:8080', 'http://app2:8080'];
const SECONDS = parseInt(__ENV.SECONDS || '25');
const GIVE_UP_AFTER_MS = 40000;
const requests = new Counter('app_requests');
const errors = new Counter('app_errors');
const gaveUp = new Counter('gave_up');
const refused = new Counter('refused');
const stepMs = new Trend('step_ms', true);

export const options = {
  scenarios: { buyers: { executor: 'constant-vus', vus: parseInt(__ENV.VUS || '40'), duration: `${SECONDS}s`, gracefulStop: '45s' } },
  summaryTrendStats: ['med', 'p(99)', 'max'],
};

export function setup() {
  const label = `chaos-${Date.now()}`;
  const ids = createGaPerformance(APPS[0], parseInt(__ENV.TICKETS || '20000'), label);
  http.put(`${APPS[0]}/mock-gateway/config`, JSON.stringify({ latencyMs: 5, failureRate: 0, duplicateWebhookRate: 0.3, webhookDelayMs: 3000, dropWebhookRate: 0.05 }),
    { headers: { 'Content-Type': 'application/json' } });
  return { ...ids, label, startedAt: Date.now() };
}

/** Gửi tới khi có câu trả lời dứt khoát. 5xx, mất kết nối, quá giờ: chưa biết đã làm hay chưa, nên phải gửi lại. */
function step(data, path, user, key, body) {
  const start = Date.now();
  for (let i = 0; Date.now() - start < GIVE_UP_AFTER_MS; i++) {
    const res = http.post(`${APPS[(user + i) % 2]}${path}`, body ? JSON.stringify(body) : null, {
      headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': key }, timeout: '4s',
    });
    requests.add(1);
    if (res.status > 0 && res.status < 500) {
      stepMs.add(Date.now() - start);
      return res;
    }
    errors.add(1);
    console.log(`E ${Math.round((Date.now() - data.startedAt) / 1000)} ${res.status}`);
    sleep(0.3);
  }
  gaveUp.add(1);
  return null;
}

export default function (data) {
  const user = exec.scenario.iterationInTest + 1;
  const key = `${data.label}-${user}`;
  const hold = step(data, `/api/performances/${data.performanceId}/holds`, user, key, { gaInventoryId: data.gaInventoryId, quantity: 1 });
  if (!hold) return;
  if (hold.status > 201) return refused.add(1);
  console.log(`H ${hold.json('holdId')}`);
  if (user % 10 === 0) return; // bỏ giữa chừng, để hold tự hết hạn
  sleep(Math.random());
  const order = step(data, `/api/holds/${hold.json('holdId')}/checkout`, user, key, null);
  if (!order) return;
  if (order.status > 201) return refused.add(1); // đã được hứa vé mà không checkout được
  console.log(`O ${order.json('orderId')} ${hold.json('holdId')}`);
  const payment = step(data, `/api/orders/${order.json('orderId')}/payments`, user, key, null);
  if (!payment) return;
  if (payment.status !== 200) return refused.add(1);
  const paid = step(data, `${payment.json('redirectUrl')}?outcome=SUCCESS`, user, key, null);
  if (paid && paid.status === 200) console.log(`P ${order.json('orderId')}`);
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  return { [`/results/${__ENV.OUT}`]: JSON.stringify({ performanceId: data.setup_data.performanceId, gaInventoryId: data.setup_data.gaInventoryId,
    requests: count('app_requests'), errors: count('app_errors'), refused: count('refused'), gaveUp: count('gave_up'), stepMs: data.metrics.step_ms.values }) };
}
