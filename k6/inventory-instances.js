// Nhiều instance inventory, core hoặc cả ba service: HOLDS lượt giữ vé và BUYS lượt mua trọn vẹn mỗi giây trong SECONDS giây. Chạy qua scripts/bench-inventory-instances.sh.
// BROWSE: thêm lượt xem sự kiện mỗi giây. BUYERS: bấy nhiêu người mua liên tục, thay cho BUYS. TRACK=buy: biểu đồ đếm lượt mua xong (tới lúc trả tiền) thay vì lượt giữ vé.
// ROOM=1: mọi người phải qua phòng chờ trước khi giữ vé (vào hàng, hỏi tiến độ, lấy pass), để có tải lên service queue.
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
const BROWSE = int('BROWSE', '0');
const BUYERS = int('BUYERS', '0');
const ROOM = __ENV.ROOM === '1';
const TRACK = __ENV.TRACK || 'hold';
const STEP = 5;
const steps = ['hold', 'checkout', 'pay', ...(BROWSE ? ['browse'] : []), ...(ROOM ? ['queue'] : [])];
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
const roomMs = new Trend('room_ms', true); // từ lúc vào phòng chờ tới lúc có pass

const rate = (exec, r, vus) => ({ executor: 'constant-arrival-rate', exec, rate: r, timeUnit: '1s', duration: `${SECONDS}s`, preAllocatedVUs: vus, maxVUs: vus * 10, gracefulStop: '40s' });
export const options = {
  scenarios: { hold: rate('holdOnly', HOLDS, 300), buy: BUYERS ? { executor: 'constant-vus', exec: 'buy', vus: BUYERS, duration: `${SECONDS}s`, gracefulStop: '20s' } : rate('buy', BUYS, 50), ...(BROWSE ? { browse: rate('browse', BROWSE, 50) } : {}) },
  summaryTrendStats: ['count', 'med', 'p(99)', 'max'],
};

const bucket = () => Math.min(buckets.length - 1, Math.max(0, Math.floor((Date.now() - START) / 1000 / STEP)));
function track(t0) { const b = bucket(); doneAt[b].add(Date.now() - t0); okAt[b].add(1); }
// doneIf409: lần trước đã xong mà mất câu trả lời
function call(step, send, doneIf409) {
  const t0 = Date.now();
  for (let i = 0; i < 25; i++) {
    const res = send();
    const b = bucket();
    if ((res.status >= 200 && res.status < 300) || (doneIf409 && i > 0 && res.status === 409)) {
      doneMs[step].add(Date.now() - t0);
      if (step === TRACK) track(t0);
      return res;
    }
    failedAt[step][b].add(1);
    if (i === 0 && Math.random() < 0.02) console.log(`${step} ${res.status} ${res.error || (res.body || '').slice(0, 160)}`);
    sleep(1);
  }
  gaveUp[step].add(1);
  return null;
}
const post = (path, user, body, pass) => http.post(`${BASE_URL}${path}`, body && JSON.stringify(body),
  { headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${LABEL}-${user}`, ...(pass ? { 'X-Queue-Pass': pass } : {}) }, timeout: '10s' });
function queue(user) { // như client thật: vào hàng một lần, hỏi con số công khai, tới lượt mới hỏi chỗ của mình để lấy pass
  const [url, t0, params] = [`${BASE_URL}/api/performances/${PERF}/queue`, Date.now(), { headers: { 'X-User-Id': `${user}` }, timeout: '10s' }];
  let res = call('queue', () => http.post(url, null, params));
  while (res) {
    const me = res.json();
    if (me.state === 'ADMITTED') { roomMs.add(Date.now() - t0); return me.pass; }
    sleep((me.pollAfterMs || 1000) / 1000);
    const progress = call('queue', () => http.get(`${url}/progress`, { timeout: '10s' }));
    if (!progress) return null;
    if (progress.json('admitted') >= me.ticket) res = call('queue', () => http.get(url, params));
  }
  return null;
}
function hold(user) {
  const pass = ROOM ? queue(user) : null;
  if (ROOM && !pass) return null;
  const res = call('hold', () => post(`/api/performances/${PERF}/holds`, user, { gaInventoryId: GA, quantity: 1 }, pass));
  if (!res) return null;
  acknowledged.add(1);
  if (res.status === 200) replayed.add(1);
  return res.json('holdId');
}
export function holdOnly() { hold(1000000 + exec.scenario.iterationInTest); }
export function buy() {
  const [user, t0] = [1 + exec.scenario.iterationInTest, Date.now()];
  const holdId = hold(user);
  const order = holdId && call('checkout', () => post(`/api/holds/${holdId}/checkout`, user, null));
  const payment = order && call('pay', () => post(`/api/orders/${order.json('orderId')}/payments`, user, null));
  if (payment && call('pay', () => http.post(`${BASE_URL}${payment.json('redirectUrl')}?outcome=SUCCESS`, null, { timeout: '10s' }), true)) {
    paid.add(1);
    if (TRACK === 'buy') track(t0);
  }
}
export function browse() {
  const paths = ['/api/events?limit=20', `/api/performances/${PERF}/prices`];
  call('browse', () => http.get(`${BASE_URL}${paths[exec.scenario.iterationInTest % paths.length]}`, { timeout: '10s' }));
}

export function handleSummary(data) {
  const v = (n) => (data.metrics[n] ? data.metrics[n].values : null);
  const n = (name) => (v(name) ? v(name).count : 0);
  const result = {
    holdsPerSecond: HOLDS, buysPerSecond: BUYS, seconds: SECONDS, step: STEP, acknowledged: n('acknowledged'), replayed: n('replayed'), paid: n('paid'),
    dropped: n('dropped_iterations'), gaveUp: Object.fromEntries(steps.map((s) => [s, n(`gave_up_${s}`)])),
    roomMs: v('room_ms'),
    doneMs: Object.fromEntries(steps.map((s) => [s, v(`done_${s}`)])),
    timeline: buckets.map((i) => ({ from: i * STEP, ok: n(`ok_${i}`), done_ms: v(`done_at_${i}`), failed: Object.fromEntries(steps.map((s) => [s, n(`failed_${s}_${i}`)])) })),
  };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(result, null, 1) };
}
