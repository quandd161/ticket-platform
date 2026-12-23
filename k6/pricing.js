// Giá động (ADR-0023).
//   MODE=buy     64 người mua liên tục: giữ một vé rồi checkout ngay. CHANGES=1: cùng lúc đổi giá mỗi giây một lần
//   MODE=prices  64 người liên tục xem giá. CHANGES=1: như trên
//   MODE=market  ba mức cầu × giá cố định / giá động, bán song song trong DURATION giây. Người mua là mô hình, xem buyer()
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { createGaPerformance } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const MODE = __ENV.MODE;
const RUN = __ENV.RUN;
const DURATION = parseInt(__ENV.DURATION || '1800');
const CAPACITY = parseInt(__ENV.CAPACITY || '2000');
const BASE_PRICE = 1500000;
// Người ghé mua mỗi giây. Ở giá gốc, 56% trong số họ chịu mua, nên cần khoảng 2/giây để vừa hết vé.
const DEMAND = { hot: 4, medium: 2, cold: 0.8 };
const JSON_HEADERS = { 'Content-Type': 'application/json' };

const done = new Counter('done');
const failed = new Counter('failed');
const changed = new Counter('changed');
const holdMs = new Trend('hold_ms', true);
const checkoutMs = new Trend('checkout_ms', true);
const pricesMs = new Trend('prices_ms', true);
// Số đơn trả nhiều hơn giá đã thấy lúc quyết định mua, theo ba cách tính giá
const paidMore = new Counter('paid_more');
const moreAtHold = new Counter('more_at_hold');
const moreAtCheckout = new Counter('more_at_checkout');
const paidLess = new Counter('paid_less');

function scenarios() {
  if (MODE !== 'market') {
    const seconds = parseInt(__ENV.SECONDS || '20');
    const s = { main: { executor: 'constant-vus', vus: 64, duration: `${seconds}s`, exec: MODE, gracefulStop: '5s' } };
    if (__ENV.CHANGES === '1') s.change = { executor: 'constant-arrival-rate', rate: 1, timeUnit: '1s', duration: `${seconds}s`, preAllocatedVUs: 2, exec: 'change' };
    return s;
  }
  const s = {};
  for (const demand of Object.keys(DEMAND)) {
    for (const pricing of ['fixed', 'dynamic']) {
      s[`${demand}_${pricing}`] = { executor: 'constant-arrival-rate', rate: DEMAND[demand] * 10, timeUnit: '10s', duration: `${DURATION}s`,
        preAllocatedVUs: DEMAND[demand] * 90, maxVUs: DEMAND[demand] * 150, exec: 'buyer', gracefulStop: '3m' };
    }
  }
  return s;
}

// k6 thay options.scenarios bằng object khác sau khi khởi động, nên giữ tên riêng
const MARKETS = Object.keys(DEMAND).flatMap((d) => [`${d}_fixed`, `${d}_dynamic`]);

export const options = { scenarios: scenarios(), summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'], setupTimeout: '60s' };

export function setup() {
  if (MODE !== 'market') return { market: { performanceId: __ENV.PERF, gaInventoryId: parseInt(__ENV.GA), zone: __ENV.ZONE } };
  const all = {};
  for (const name of MARKETS) {
    const perf = createGaPerformance(BASE_URL, CAPACITY, `${RUN} ${name}`);
    perf.zone = zones(perf.performanceId).json('priceZones.0.id');
    if (name.endsWith('dynamic')) {
      const rule = { minPrice: 750000, maxPrice: 3000000, maxStepPercent: 10, intervalSeconds: parseInt(__ENV.INTERVAL || '60'),
        sellOutBy: new Date(Date.now() + DURATION * 1000).toISOString() };
      const res = http.put(`${BASE_URL}/api/admin/price-zones/${perf.zone}/pricing-rule`, JSON.stringify(rule), { headers: JSON_HEADERS });
      if (res.status !== 200) throw new Error(`${res.status} ${res.body}`);
    }
    all[name] = perf;
  }
  return all;
}

const zones = (perf) => http.get(`${BASE_URL}/api/performances/${perf}/prices`);

function post(path, user, body) {
  return http.post(`${BASE_URL}${path}`, body && JSON.stringify(body),
    { headers: { ...JSON_HEADERS, 'X-User-Id': `${user}`, 'Idempotency-Key': `${RUN}-${user}` }, tags: { name: path.replace(/[0-9a-f-]{8,}|\d+/g, '_') } });
}

const hold = (p, user) => post(`/api/performances/${p.performanceId}/holds`, user, { gaInventoryId: p.gaInventoryId, quantity: 1 });

export function buy(data) {
  const user = 800000000 + exec.scenario.iterationInTest;
  const held = hold(data.market, user);
  if (held.status !== 201) { failed.add(1); return console.error(`${held.status} ${held.body}`); }
  holdMs.add(held.timings.duration);
  const order = post(`/api/holds/${held.json('holdId')}/checkout`, user, null);
  if (order.status !== 201) { failed.add(1); return console.error(`${order.status} ${order.body}`); }
  checkoutMs.add(order.timings.duration);
  done.add(1);
}

export function prices(data) {
  const res = zones(data.market.performanceId);
  if (res.status !== 200) return failed.add(1);
  pricesMs.add(res.timings.duration);
  done.add(1);
}

export function change(data) {
  const price = 1000000 + (exec.scenario.iterationInTest % 100) * 10000;
  const res = http.put(`${BASE_URL}/api/admin/price-zones/${data.market.zone}/price`, JSON.stringify({ price }), { headers: JSON_HEADERS });
  if (res.status !== 200) { failed.add(1); return console.error(`${res.status} ${res.body}`); }
  changed.add(1);
}

/** Số giả ngẫu nhiên trong [0, 1), giống nhau giữa giá cố định và giá động: hai bên có cùng dãy người mua. */
function random(n, salt) {
  let x = (n * 2654435761 + salt * 40503) >>> 0;
  x = Math.imul(x ^ (x >>> 15), 2246822519) >>> 0;
  x = Math.imul(x ^ (x >>> 13), 3266489917) >>> 0;
  return ((x ^ (x >>> 16)) >>> 0) / 4294967296;
}

/**
 * Giả định, không phải dữ liệu thật: mức giá cao nhất chấp nhận được phân bố đều 0,3–3 triệu; xem trang 0–30 giây rồi mới giữ vé; điền thông tin
 * 10–110 giây rồi mới checkout. Không ai quay lại lần hai.
 */
export function buyer(data) {
  const name = exec.scenario.name;
  const p = data[name];
  const n = exec.scenario.iterationInTest;
  const seen = zones(p.performanceId).json('priceZones.0.price');
  if (seen > 300000 + 2700000 * random(n, 1)) return;
  sleep(30 * random(n, 2));
  const user = 800000000 + 10000000 * MARKETS.indexOf(name) + n;
  const atHold = zones(p.performanceId).json('priceZones.0.price');
  const held = hold(p, user);
  if (held.status === 409) return; // hết vé
  if (held.status !== 201) { failed.add(1); return console.error(`${held.status} ${held.body}`); }
  sleep(10 + 100 * random(n, 3));
  const atCheckout = zones(p.performanceId).json('priceZones.0.price');
  const order = post(`/api/holds/${held.json('holdId')}/checkout`, user, null);
  if (order.status !== 201) { failed.add(1); return console.error(`${order.status} ${order.body}`); }
  done.add(1);
  if (name.endsWith('dynamic')) {
    if (order.json('totalAmount') > seen) paidMore.add(1);
    if (order.json('totalAmount') < seen) paidLess.add(1);
    if (atHold > seen) moreAtHold.add(1);
    if (atCheckout > seen) moreAtCheckout.add(1);
  }
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  const trend = (m) => (data.metrics[m] ? data.metrics[m].values : undefined);
  const out = { mode: MODE, changes: __ENV.CHANGES === '1', done: count('done'), failed: count('failed'), dropped: count('dropped_iterations'),
    priceChanges: count('changed'), holdMs: trend('hold_ms'), checkoutMs: trend('checkout_ms'), pricesMs: trend('prices_ms') };
  if (MODE === 'market') Object.assign(out, { paidMore: count('paid_more'), paidLess: count('paid_less'), moreAtHold: count('more_at_hold'),
    moreAtCheckout: count('more_at_checkout'), markets: data.setup_data });
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(out, null, 2) };
}
