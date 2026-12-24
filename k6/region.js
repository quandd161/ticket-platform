// Nhiều vùng (ADR-0024), chạy trong stack của scripts/region.sh. MODE:
//   latency  khách thong thả mua từng vé, đo từng bước. GROUPS="tên=địa chỉ cửa vào,...": mỗi nhóm khách vào từ một nơi
//   hot      VUS khách tranh nhau một dòng kho, đếm lượt giữ vé thành công mỗi giây
//   pay      VUS khách mua liên tục, đếm số lần bắt đầu thanh toán mỗi giây (mỗi lần đều phải chờ vùng kia có đơn)
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { createGaPerformance } from './lib/setup.js';

const MODE = __ENV.MODE || 'latency';
const SECONDS = parseInt(__ENV.SECONDS || '20');
const VUS = parseInt(__ENV.VUS || '5');
const GROUPS = Object.fromEntries((__ENV.GROUPS || 'vn=http://edge-vn:8080').split(',').map((g) => g.split('=')));
const OPS = MODE === 'latency' ? ['page', 'hold', 'checkout', 'pay', 'ticket'] : ['hold', 'pay'];
const ms = {}, done = {};
for (const g of Object.keys(GROUPS)) for (const op of OPS) {
  ms[`${g}_${op}`] = new Trend(`ms_${g}_${op}`, true);
  done[`${g}_${op}`] = new Counter(`n_${g}_${op}`);
}
const failed = new Counter('failed');

export const options = {
  scenarios: Object.fromEntries(Object.keys(GROUPS).map((g) => [g, { executor: 'constant-vus', vus: VUS, duration: `${SECONDS}s`, gracefulStop: '5s', env: { GROUP: g } }])),
  summaryTrendStats: ['med', 'p(95)', 'max'],
};

export function setup() {
  const label = `region-${Date.now()}`;
  http.put('http://gateway:8080/mock-gateway/config', JSON.stringify({ latencyMs: 20, failureRate: 0, duplicateWebhookRate: 0, webhookDelayMs: 0, dropWebhookRate: 0 }),
    { headers: { 'Content-Type': 'application/json' } });
  const ids = createGaPerformance('http://edge-vn:8080', 5000000, label);
  sleep(2); // để bản sao ở vùng kia kịp có suất diễn
  return { ...ids, label, endsAt: Date.now() + SECONDS * 1000 };
}

function timed(data, op, call) {
  const start = Date.now();
  const res = call();
  if (res === null || res.status > 201 || res.status === 0) { failed.add(1); return null; }
  ms[`${__ENV.GROUP}_${op}`].add(Date.now() - start);
  if (Date.now() <= data.endsAt) done[`${__ENV.GROUP}_${op}`].add(1);
  return res;
}

export default function (data) {
  const user = exec.vu.idInTest * 1000000 + exec.vu.iterationInScenario;
  const url = GROUPS[__ENV.GROUP], perf = `${url}/api/performances/${data.performanceId}`;
  const params = { headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${data.label}-${user}` }, timeout: '10s' };
  if (MODE === 'latency') {
    // Trang mua vé: trình duyệt gọi song song, khách thấy trang khi cái chậm nhất về
    timed(data, 'page', () => http.batch([['GET', perf, null, params], ['GET', `${perf}/availability`, null, params], ['GET', `${perf}/prices`, null, params]])
      .reduce((a, b) => (a.status === 200 ? b : a)));
  }
  const hold = timed(data, 'hold', () => http.post(`${perf}/holds`, JSON.stringify({ gaInventoryId: data.gaInventoryId, quantity: 1 }), params));
  if (!hold || MODE === 'hot') return;
  const order = (MODE === 'latency' ? timed : (_, __, call) => call())(data, 'checkout', () => http.post(`${url}/api/holds/${hold.json('holdId')}/checkout`, null, params));
  if (!order || order.status > 201) return;
  const payment = timed(data, 'pay', () => http.post(`${url}/api/orders/${order.json('orderId')}/payments`, null, params));
  if (!payment || MODE === 'pay') return;
  http.post(`http://gateway:8080${payment.json('redirectUrl')}?outcome=SUCCESS`, null, params);
  timed(data, 'ticket', () => {
    for (let i = 0; i < 200; i++) {
      const res = http.get(`${url}/api/orders/${order.json('orderId')}`, params);
      if (res.status === 200 && res.json('status') === 'TICKET_ISSUED') return res;
      sleep(0.05);
    }
    return null;
  });
}

export function handleSummary(data) {
  const out = { mode: MODE, seconds: SECONDS, vusPerGroup: VUS, performanceId: data.setup_data.performanceId, failed: data.metrics.failed ? data.metrics.failed.values.count : 0, groups: {} };
  for (const g of Object.keys(GROUPS)) {
    out.groups[g] = {};
    for (const op of OPS) {
      const m = data.metrics[`ms_${g}_${op}`];
      if (m) out.groups[g][op] = { count: data.metrics[`n_${g}_${op}`].values.count, perSecond: +(data.metrics[`n_${g}_${op}`].values.count / SECONDS).toFixed(1), ...m.values };
    }
  }
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(out, null, 2) };
}
