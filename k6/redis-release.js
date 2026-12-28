// Khách giữ vé rồi trả lại ngay, liên tục, mỗi lần một người mới: Redis chứa hold đã xong nhiều hơn hẳn hold đang giữ. Bị 503 (Redis đầy) thì chờ nửa giây
// rồi thử lại bằng người khác. Dùng bởi scripts/bench-redis-release.sh. Có PERF và GA thì dùng suất diễn có sẵn.
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import { createGaPerformance } from './lib/setup.js';

const APP = __ENV.BASE_URL;
const accepted = new Counter('accepted');
const released = new Counter('released');
const full = new Counter('full');
const other = new Counter('other');
const firstUser = parseInt(__ENV.FIRST_USER || '1');

export const options = { scenarios: { buyers: { executor: 'constant-vus', vus: parseInt(__ENV.VUS || '60'), duration: `${__ENV.SECONDS || 60}s`, gracefulStop: '5s' } } };

export function setup() {
  return __ENV.PERF ? { performanceId: __ENV.PERF, gaInventoryId: parseInt(__ENV.GA) } : createGaPerformance(APP, 1000000, `release-${Date.now()}`);
}

export default function (data) {
  const user = firstUser + exec.scenario.iterationInTest;
  const headers = { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `rel-${data.performanceId}-${user}` };
  const res = http.post(`${APP}/api/performances/${data.performanceId}/holds`, JSON.stringify({ gaInventoryId: data.gaInventoryId, quantity: 1 }), { headers });
  if (res.status === 503) { full.add(1); sleep(0.5); return; }
  if (res.status !== 201) { other.add(1); return; }
  accepted.add(1);
  if (http.del(`${APP}/api/holds/${res.json('holdId')}`, null, { headers }).status < 300) released.add(1);
}

export function handleSummary(d) {
  const count = (m) => (d.metrics[m] ? d.metrics[m].values.count : 0);
  return { [`/results/${__ENV.OUT}`]: JSON.stringify({ ...d.setup_data, accepted: count('accepted'), released: count('released'), full: count('full'), other: count('other') }) };
}
