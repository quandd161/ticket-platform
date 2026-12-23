// Voucher là kho nóng thứ hai: nhiều người checkout cùng lúc bằng một mã. MODE=none | hot (mã còn nhiều lượt) | exhausted (mã đã hết).
import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import { createGaPerformance } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const MODE = __ENV.MODE || 'hot';
const VUS = parseInt(__ENV.VUS || '64');
const SECONDS = parseInt(__ENV.SECONDS || '10');

const checkoutMs = new Trend('checkout_ms', true);
const ok = new Counter('checkout_ok');
const exhausted = new Counter('checkout_exhausted');
const failed = new Counter('checkout_failed');

export const options = {
  scenarios: { buy: { executor: 'constant-vus', vus: VUS, duration: `${SECONDS}s`, gracefulStop: '5s' } },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

const json = { 'Content-Type': 'application/json' };

export function setup() {
  const label = `voucher-${Date.now()}`;
  const ids = createGaPerformance(BASE_URL, 200000, label);
  const code = `HOT-${Date.now()}`;
  if (MODE !== 'none') {
    http.post(`${BASE_URL}/api/admin/vouchers`, JSON.stringify({ code, percentOff: 10, total: MODE === 'hot' ? 1000000 : 1,
      startsAt: new Date(Date.now() - 60e3).toISOString(), endsAt: new Date(Date.now() + 3600e3).toISOString() }), { headers: json });
    if (MODE === 'exhausted') buy(ids, label, code, 999999999);
  }
  return { ...ids, label, code };
}

function buy(ids, label, code, user) {
  const headers = { ...json, 'X-User-Id': `${user}`, 'Idempotency-Key': `${label}-${user}` };
  const hold = http.post(`${BASE_URL}/api/performances/${ids.performanceId}/holds`, JSON.stringify({ gaInventoryId: ids.gaInventoryId, quantity: 1 }), { headers });
  if (hold.status !== 201) return null;
  return http.post(`${BASE_URL}/api/holds/${hold.json('holdId')}/checkout`, JSON.stringify({ voucherCode: MODE === 'none' ? null : code }), { headers });
}

export default function (d) {
  const res = buy(d, d.label, d.code, __VU * 1000000 + __ITER);
  if (res === null) return failed.add(1);
  checkoutMs.add(res.timings.duration);
  if (res.status === 201) ok.add(1);
  else if (res.status === 409 && res.json('title') === 'voucher-exhausted') exhausted.add(1);
  else failed.add(1);
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  const out = { mode: MODE, performanceId: data.setup_data.performanceId, code: data.setup_data.code, vus: VUS, seconds: SECONDS,
    ordersPerSecond: Math.round(count('checkout_ok') / SECONDS), ok: count('checkout_ok'), exhausted: count('checkout_exhausted'),
    failed: count('checkout_failed'), checkoutMs: data.metrics.checkout_ms.values };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(out, null, 2) };
}
