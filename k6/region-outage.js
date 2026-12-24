// Khách mua vé trong lúc một vùng chết hoặc mạng giữa hai vùng đứt (scripts/bench-regions.sh PART=outage). Nửa số khách ở vn, nửa ở eu.
// Bước nào lỗi thì gửi lại đúng request đó. Mỗi điều đã hứa với khách in ra một dòng kèm thời điểm (ms từ lúc bắt đầu), để đối chiếu với DB của vùng còn lại:
//   H <hold> đã giữ vé   O <đơn> đã có đơn   S <đơn> được phép trả tiền   P <đơn> <giao dịch> cổng thanh toán đã thu   T <đơn> <vé> đã thấy mã QR   V giữ vé (nhóm chỉ giữ vé)   E lỗi   X thứ đã hứa nay bị báo là không có
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { createGaPerformance } from './lib/setup.js';

const EDGES = { vn: 'http://edge-vn:8080', eu: 'http://edge-eu:8080' };
const SECONDS = parseInt(__ENV.SECONDS || '30');
const GIVE_UP_AFTER_MS = 30000;

export const options = {
  scenarios: { buyers: { executor: 'constant-vus', vus: parseInt(__ENV.VUS || '40'), duration: `${SECONDS}s`, gracefulStop: '35s' },
    // Chỉ giữ vé rồi thôi: khách mua kẹt ở bước trả tiền thì không ai đi giữ vé tiếp, nên phải có nhóm riêng mới biết giữ vé còn chạy không
    holders: { executor: 'constant-vus', vus: 4, duration: `${SECONDS}s`, gracefulStop: '15s', exec: 'holdOnly' } },
};

export function setup() {
  const label = `outage-${Date.now()}`;
  const ids = createGaPerformance(EDGES.vn, 50000, label);
  http.put('http://gateway:8080/mock-gateway/config', JSON.stringify({ latencyMs: 5, failureRate: 0, duplicateWebhookRate: 0.3, webhookDelayMs: 500, dropWebhookRate: 0.05 }),
    { headers: { 'Content-Type': 'application/json' } });
  sleep(2);
  return { ...ids, label, startedAt: Date.now() };
}

let edge; // cửa vào khách đang dùng, nhớ qua các lượt mua: cửa vào của họ chết thì DNS đưa họ sang cửa kia và họ ở lại đó

export function holdOnly(data) {
  buy(data, true);
  sleep(0.2);
}

export default function (data) {
  buy(data, false);
}

function buy(data, holdOnly) {
  const user = exec.scenario.iterationInTest + (holdOnly ? 1000001 : 1);
  const home = exec.vu.idInTest % 2 ? 'vn' : 'eu';
  const at = () => Date.now() - data.startedAt;
  const say = (kind, ...rest) => console.log(['@', kind, at(), home, ...rest].join(' '));
  const headers = { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${data.label}-${user}` };

  function step(method, path, body, accept) {
    edge = edge || home;
    const start = Date.now();
    while (Date.now() - start < GIVE_UP_AFTER_MS) {
      const res = http.request(method, path.startsWith('http') ? path : EDGES[edge] + path, body ? JSON.stringify(body) : null, { headers, timeout: '12s' });
      if (res.status > 0 && res.status < 500) {
        if (res.status > 201) { say('X', res.status, path.replace(/^http:..[^/]*/, '')); return null; }
        if (!accept || accept(res)) return res;
        sleep(0.2);
        continue;
      }
      let title = '-';
      try { title = res.json('title') || '-'; } catch (_) { /* không phải JSON */ }
      say('E', res.status, title);
      if (res.status === 0 && !__ENV.STICKY) edge = edge === 'vn' ? 'eu' : 'vn'; // không nối được, khác với bị trả 503. STICKY=1: họ không sang được
      sleep(0.3);
    }
    say('G', path);
    return null;
  }

  const hold = step('POST', `/api/performances/${data.performanceId}/holds`, { gaInventoryId: data.gaInventoryId, quantity: 1 });
  if (!hold) return;
  say(holdOnly ? 'V' : 'H', hold.json('holdId'));
  if (holdOnly) return;
  if (user % 10 === 0) return;
  sleep(Math.random());
  const order = step('POST', `/api/holds/${hold.json('holdId')}/checkout`);
  if (!order) return;
  const id = order.json('orderId');
  say('O', id);
  const payment = step('POST', `/api/orders/${id}/payments`);
  if (!payment) return;
  say('S', id);
  sleep(Math.random());
  if (!step('POST', `http://gateway:8080${payment.json('redirectUrl')}?outcome=SUCCESS`)) return;
  say('P', id, payment.json('paymentId'));
  if (!step('GET', `/api/orders/${id}`, null, (r) => r.json('status') === 'TICKET_ISSUED')) return;
  const tickets = step('GET', `/api/orders/${id}/tickets`);
  if (tickets) for (const t of tickets.json('tickets')) say('T', id, t.id);
}

export function handleSummary(data) {
  return { [`/results/${__ENV.OUT}`]: JSON.stringify({ performanceId: data.setup_data.performanceId }) };
}
