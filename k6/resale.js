// Chợ bán lại: BUYERS người mua, mỗi người cần một vé. Mỗi lượt dùng một user riêng.
//   MODE=first     xem chợ, bấm vào tin rẻ nhất; bị người khác lấy mất thì xem lại
//   MODE=random    xem chợ, bấm vào một tin bất kỳ trong 100 tin rẻ nhất
//   MODE=cheapest  để server chọn vé rẻ nhất
//   MODE=one       mọi người cùng bấm vào một tin
//   MODE=buy       như cheapest, rồi trả tiền và chờ có vé
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const MODE = __ENV.MODE;
const PERF = __ENV.PERF;
const ZONE = parseInt(__ENV.ZONE);
const RUN = __ENV.RUN;
const BUYERS = parseInt(__ENV.BUYERS);

const doneMs = new Trend('done_ms', true);       // từ lúc muốn mua tới lúc có câu trả lời cuối
const reserveMs = new Trend('reserve_ms', true); // riêng lời gọi giữ vé
const attempts = new Trend('attempts');
const got = new Counter('got');
const lost = new Counter('lost');
const gaveUp = new Counter('gave_up');
const failed = new Counter('failed');

export const options = {
  scenarios: { buy: { executor: 'shared-iterations', vus: parseInt(__ENV.VUS || '64'), iterations: BUYERS, maxDuration: '3m' } },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

function reserve(headers) {
  if (MODE === 'cheapest' || MODE === 'buy') {
    return http.post(`${BASE_URL}/api/performances/${PERF}/resale/orders`, JSON.stringify({ priceZoneId: ZONE, maxPrice: 1500000 }), { headers });
  }
  let listing = __ENV.LISTING;
  if (MODE !== 'one') {
    const offers = http.get(`${BASE_URL}/api/performances/${PERF}/resale?priceZoneId=${ZONE}`).json('listings');
    if (!offers || offers.length === 0) return null;
    listing = offers[MODE === 'first' ? 0 : Math.floor(Math.random() * offers.length)].listingId;
  }
  return http.post(`${BASE_URL}/api/resale/listings/${listing}/orders`, null, { headers });
}

export default function () {
  const user = 700000000 + __VU * 1000000 + __ITER;
  const start = Date.now();
  for (let n = 1; ; n++) {
    const headers = { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${RUN}-${user}-${n}` };
    const res = reserve(headers);
    if (res === null) return gaveUp.add(1); // chợ trống
    reserveMs.add(res.timings.duration);
    if (res.status === 409 && MODE !== 'one' && res.json('title') === 'listing-unavailable') { lost.add(1); continue; }
    if (res.status === 409) { doneMs.add(Date.now() - start); return lost.add(1); }
    if (res.status !== 201) { failed.add(1); return console.error(`${res.status} ${res.body}`); }
    if (MODE === 'buy' && !pay(res.json('orderId'), headers)) return failed.add(1);
    doneMs.add(Date.now() - start);
    attempts.add(n);
    return got.add(1);
  }
}

function pay(order, headers) {
  const payment = http.post(`${BASE_URL}/api/resale/orders/${order}/payments`, null, { headers });
  if (payment.status !== 200) return false;
  if (http.post(`${BASE_URL}${payment.json('redirectUrl')}?outcome=SUCCESS`).status !== 200) return false;
  for (let i = 0; i < 200; i++) {
    if (http.get(`${BASE_URL}/api/resale/orders/${order}`, { headers }).json('status') === 'PAID') return true;
    sleep(0.05);
  }
  return false;
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  const trend = (m) => (data.metrics[m] ? data.metrics[m].values : null);
  const seconds = data.state.testRunDurationMs / 1000;
  const out = { mode: MODE, buyers: BUYERS, vus: parseInt(__ENV.VUS || '64'), seconds, got: count('got'), lost: count('lost'), gaveUp: count('gave_up'),
    failed: count('failed'), perSecond: Math.round(count('got') / seconds), requests: count('http_reqs'), attempts: trend('attempts'),
    doneMs: trend('done_ms'), reserveMs: trend('reserve_ms') };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(out, null, 2) };
}
