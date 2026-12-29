// Nhiều instance inventory: HOLDS lượt giữ vé và BUYS lượt mua trọn vẹn mỗi giây trong SECONDS giây. Chạy qua scripts/bench-inventory-instances.sh.
// Bước nào lỗi (5xx, đứt, quá 10 giây) thì gửi lại sau 1 giây với cùng Idempotency-Key, như client thật. Đếm lần lỗi đầu và thời gian tới lúc xong.
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL;
const int = (name, fallback) => parseInt(__ENV[name] || fallback);
const [HOLDS, BUYS, SECONDS, PERF, GA] = [int('HOLDS', '1500'), int('BUYS', '30'), int('SECONDS', '120'), int('PERF'), int('GA')];
const START = int('START'); // epoch ms: mốc 0 của biểu đồ, trùng với đồng hồ của script gây sự cố
const LABEL = __ENV.LABEL;
const STEP = 5;
const steps = ['hold', 'checkout', 'pay'];
const buckets = Array.from({ length: Math.ceil(SECONDS / STEP) + 1 }, (_, i) => i);
const per = (make) => Object.fromEntries(steps.map((s) => [s, make(s)]));
const doneMs = per((s) => new Trend(`done_${s}`, true));
const doneAt = buckets.map((i) => new Trend(`done_at_${i}`, true));
const failedAt = per((s) => buckets.map((i) => new Counter(`failed_${s}_${i}`)));
const okAt = buckets.map((i) => new Counter(`ok_${i}`));
const acknowledged = new Counter('acknowledged');
const replayed = new Counter('replayed'); // lần đầu lỗi nhưng thật ra đã giữ được
const gaveUp = per((s) => new Counter(`gave_up_${s}`));
const paid = new Counter('paid');

const rate = (exec, r, vus) => ({ executor: 'constant-arrival-rate', exec, rate: r, timeUnit: '1s', duration: `${SECONDS}s`, preAllocatedVUs: vus, maxVUs: vus * 10, gracefulStop: '40s' });
export const options = {
  scenarios: { hold: rate('holdOnly', HOLDS, 300), buy: rate('buy', BUYS, 50) },
  summaryTrendStats: ['count', 'med', 'p(99)', 'max'],
};

function call(step, send) {
  const t0 = Date.now();
  for (let i = 0; i < 25; i++) {
    const res = send();
    const b = Math.min(buckets.length - 1, Math.max(0, Math.floor((Date.now() - START) / 1000 / STEP)));
    if (res.status >= 200 && res.status < 300) {
      doneMs[step].add(Date.now() - t0);
      if (step === 'hold') { doneAt[b].add(Date.now() - t0); okAt[b].add(1); }
      return res;
    }
    failedAt[step][b].add(1);
    if (i === 0 && Math.random() < 0.02) console.log(`${step} ${res.status} ${res.error || (res.body || '').slice(0, 160)}`);
    sleep(1);
  }
  gaveUp[step].add(1);
  return null;
}
const post = (path, user, body) => http.post(`${BASE_URL}${path}`, body && JSON.stringify(body),
  { headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${LABEL}-${user}` }, timeout: '10s' });
function hold(user) {
  const res = call('hold', () => post(`/api/performances/${PERF}/holds`, user, { gaInventoryId: GA, quantity: 1 }));
  if (!res) return null;
  acknowledged.add(1);
  if (res.status === 200) replayed.add(1);
  return res.json('holdId');
}
export function holdOnly() { hold(1000000 + exec.scenario.iterationInTest); }
export function buy() {
  const user = 1 + exec.scenario.iterationInTest;
  const holdId = hold(user);
  const order = holdId && call('checkout', () => post(`/api/holds/${holdId}/checkout`, user, null));
  const payment = order && call('pay', () => post(`/api/orders/${order.json('orderId')}/payments`, user, null));
  if (payment && call('pay', () => http.post(`${BASE_URL}${payment.json('redirectUrl')}?outcome=SUCCESS`, null, { timeout: '10s' }))) paid.add(1);
}

export function handleSummary(data) {
  const v = (n) => (data.metrics[n] ? data.metrics[n].values : null);
  const n = (name) => (v(name) ? v(name).count : 0);
  const result = {
    holdsPerSecond: HOLDS, buysPerSecond: BUYS, seconds: SECONDS, step: STEP, acknowledged: n('acknowledged'), replayed: n('replayed'), paid: n('paid'),
    dropped: n('dropped_iterations'), gaveUp: Object.fromEntries(steps.map((s) => [s, n(`gave_up_${s}`)])),
    doneMs: Object.fromEntries(steps.map((s) => [s, v(`done_${s}`)])),
    timeline: buckets.map((i) => ({ from: i * STEP, ok: n(`ok_${i}`), done_ms: v(`done_at_${i}`), failed: Object.fromEntries(steps.map((s) => [s, n(`failed_${s}_${i}`)])) })),
  };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(result, null, 1) };
}
