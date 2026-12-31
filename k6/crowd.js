// CROWD người cùng gửi request tới một service, mỗi người một kết nối, xong là có người khác thế chỗ. TARGET=hold: giữ vé (inventory); TARGET=browse: xem sự kiện và giá (core).
// Cùng lúc đó BUYS người mỗi giây mua trọn vẹn: giữ vé, checkout, trả tiền. Bị từ chối hay lỗi thì gửi lại sau ~2 giây với cùng Idempotency-Key.
// Chạy qua scripts/bench-inventory-instances.sh, PART=crowd.
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL;
const int = (name, fallback) => parseInt(__ENV[name] || fallback);
const [CROWD, BUYS, SECONDS, PERF, GA] = [int('CROWD', '3000'), int('BUYS', '30'), int('SECONDS', '40'), int('PERF'), int('GA')];
const BANK = __ENV.BANK || BASE_URL; // nơi có cổng thanh toán giả lập
const TARGET = __ENV.TARGET || 'hold';
const LABEL = __ENV.LABEL;
const STEP = 5;
const steps = ['crowd', 'hold', 'checkout', 'pay'];
const statuses = ['0', '409', '500', '502', '503', '504', 'other'];
const buckets = Array.from({ length: Math.ceil(SECONDS / STEP) }, (_, i) => i);
const per = (keys, make) => Object.fromEntries(keys.map((k) => [k, make(k)]));
const doneMs = per(steps, (s) => new Trend(`done_${s}`, true)); // gồm cả những lần gửi lại
const httpMs = per(steps, (s) => new Trend(`http_${s}`, true)); // chỉ lượt thành công
const failed = per(steps, (s) => per(statuses, (c) => new Counter(`failed_${s}_${c}`)));
const okAt = buckets.map((i) => new Counter(`ok_${i}`));
const failedAt = buckets.map((i) => new Counter(`failed_${i}`));
const started = new Counter('buyers');
const paid = new Counter('paid');
const buyMs = new Trend('buy_ms', true);

export const options = {
  scenarios: {
    crowd: { executor: 'constant-vus', exec: 'crowd', vus: CROWD, duration: `${SECONDS}s`, gracefulStop: '1s' },
    buy: { executor: 'constant-arrival-rate', exec: 'buy', rate: BUYS, timeUnit: '1s', duration: `${SECONDS}s`, preAllocatedVUs: 300, maxVUs: 1500, gracefulStop: '30s' },
  },
  summaryTrendStats: ['count', 'med', 'p(95)', 'p(99)', 'max'],
  discardResponseBodies: true,
};

const elapsed = () => exec.instance.currentTestRunDuration;
function call(step, send, doneIf409) {
  const t0 = Date.now();
  for (let i = 0; i < 25; i++) {
    const res = send();
    const at = okAt[Math.floor(elapsed() / 1000 / STEP)] ? Math.floor(elapsed() / 1000 / STEP) : null;
    if ((res.status >= 200 && res.status < 300) || (doneIf409 && i > 0 && res.status === 409)) {
      doneMs[step].add(Date.now() - t0);
      httpMs[step].add(res.timings.duration);
      if (step === 'crowd' && at !== null) okAt[at].add(1);
      return res;
    }
    failed[step][statuses.includes(`${res.status}`) ? `${res.status}` : 'other'].add(1);
    if (step === 'crowd' && at !== null) failedAt[at].add(1);
    sleep(1.8 + Math.random() * 0.4);
  }
  return null;
}
const post = (path, user, body, keep) => http.post(`${BASE_URL}${path}`, body && JSON.stringify(body), {
  headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${LABEL}-${user}` }, timeout: '15s', responseType: keep ? 'text' : 'none',
});
const hold = (step, user) => call(step, () => post(`/api/performances/${PERF}/holds`, user, { gaInventoryId: GA, quantity: 1 }, step !== 'crowd'));
const pages = ['/api/events?limit=20', `/api/performances/${PERF}/prices`];

export function crowd() {
  if (__ITER === 0) sleep(Math.random() * 2); // mở hàng nghìn kết nối trong cùng một mili giây thì chỉ đo được hàng chờ của TCP
  const n = exec.scenario.iterationInTest;
  if (TARGET === 'browse') call('crowd', () => http.get(`${BASE_URL}${pages[n % 2]}`, { timeout: '15s' }));
  else hold('crowd', 1000000 + n);
}
export function buy() {
  const [user, t0] = [1 + exec.scenario.iterationInTest, Date.now()];
  started.add(1);
  const held = hold('hold', user);
  const order = held && call('checkout', () => post(`/api/holds/${held.json('holdId')}/checkout`, user, null, true));
  const payment = order && call('pay', () => post(`/api/orders/${order.json('orderId')}/payments`, user, null, true));
  if (payment && call('pay', () => http.post(`${BANK}${payment.json('redirectUrl')}?outcome=SUCCESS`, null, { timeout: '15s' }), true)) {
    paid.add(1);
    buyMs.add(Date.now() - t0);
  }
}

export function handleSummary(data) {
  const v = (n) => (data.metrics[n] ? data.metrics[n].values : null);
  const n = (name) => (v(name) ? v(name).count : 0);
  const result = {
    target: TARGET, crowd: CROWD, buysPerSecond: BUYS, seconds: SECONDS, step: STEP, buyers: n('buyers'), paid: n('paid'), dropped: n('dropped_iterations'), buyMs: v('buy_ms'),
    doneMs: per(steps, (s) => v(`done_${s}`)), httpMs: per(steps, (s) => v(`http_${s}`)),
    failed: per(steps, (s) => Object.fromEntries(statuses.map((c) => [c, n(`failed_${s}_${c}`)]).filter(([, x]) => x))),
    timeline: buckets.map((i) => ({ from: i * STEP, ok: n(`ok_${i}`), failed: n(`failed_${i}`) })),
  };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(result, null, 1) };
}
