// Vừa dời suất diễn xong: mỗi người trong TICKETS (mỗi dòng "id vé,user") trả một vé, tất cả cùng lúc, tất cả về cùng một dòng kho. Chạy qua scripts/bench-cancel.sh.
import http from 'k6/http';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter, Trend } from 'k6/metrics';

const tickets = new SharedArray('tickets', () => open(`/results/${__ENV.TICKETS}`).trim().split('\n'));
const returnMs = new Trend('return_ms', true);
const codes = ['0', '409', '500', '503', 'other'];
const failed = {};
for (const c of codes) failed[c] = new Counter(`return_failed_${c}`);

export const options = {
  scenarios: { rush: { executor: 'shared-iterations', vus: parseInt(__ENV.VUS || '200'), iterations: tickets.length, maxDuration: '3m' } },
  summaryTrendStats: ['med', 'p(99)', 'max'],
};

export default function () {
  const [id, user] = tickets[exec.scenario.iterationInTest].split(',');
  const res = http.post(`${__ENV.BASE_URL}/api/tickets/${id}/refund`, null, { headers: { 'X-User-Id': user } });
  if (res.status === 200) returnMs.add(res.timings.duration);
  else (failed[res.status] || failed.other).add(1);
}

export function handleSummary(data) {
  const returned = data.metrics.return_ms.values;
  const seconds = data.state.testRunDurationMs / 1000;
  return { [`/results/${__ENV.OUT}`]: JSON.stringify({ tickets: tickets.length, seconds, perSecond: Math.round(tickets.length / seconds),
    failed: Object.fromEntries(codes.map((c) => [c, data.metrics[`return_failed_${c}`]?.values.count || 0]).filter(([, n]) => n)), returnMs: returned }) };
}
