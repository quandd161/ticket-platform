// Phòng chờ. Dùng qua scripts/bench-waiting-room.sh.
//   MODE=arrive  RATE người/giây vào phòng chờ trong SECONDS giây (kịch bản 1: 500.000 người trong 60 giây)
//   MODE=direct  USERS người cùng lúc giữ ghế, không có phòng chờ
//   MODE=queued  cùng số người đó đi qua phòng chờ, ADMIT người/giây
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { createSeatedPerformance, getInvariants } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const int = (name, fallback) => parseInt(__ENV[name] || fallback);
const MODE = __ENV.MODE || 'queued';
const USERS = int('USERS', '5000');
const ADMIT = int('ADMIT', '500');
const RATE = int('RATE', '8334');
const SECONDS = int('SECONDS', '60');
const OUT = __ENV.OUT || '';

const holdMs = new Trend('hold_ms', true);
const joinMs = new Trend('join_ms', true);
const totalMs = new Trend('total_ms', true); // từ lúc bấm mua tới lúc có kết quả, gồm cả thời gian chờ
const joined = new Counter('joined');
const created = new Counter('created');
const refused = new Counter('refused');
const failed = new Counter('failed');
const progressCalls = new Counter('progress_calls');

export const options = {
  scenarios: {
    main: MODE === 'arrive'
      ? { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${SECONDS}s`, preAllocatedVUs: 500, maxVUs: 3000 }
      : { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '2m' },
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '2m',
};

export function setup() {
  const hall = createSeatedPerformance(BASE_URL, 10, 20, `wr-${MODE}-${Date.now()}`);
  if (MODE !== 'direct') {
    const res = http.put(`${BASE_URL}/api/admin/performances/${hall.performanceId}/waiting-room`, JSON.stringify({
      // arrive: chưa mở, mọi người vào trước giờ
      opensAt: new Date(Date.now() + (MODE === 'arrive' ? 3600e3 : -1000)).toISOString(),
      admitPerSecond: ADMIT, maxActive: 1000000, passTtlSeconds: 300,
    }), { headers: { 'Content-Type': 'application/json' } });
    if (res.status !== 204) throw new Error(`waiting room: ${res.status} ${res.body}`);
  }
  return { ...hall, runId: `${Date.now()}` };
}

function hold(data, user, pass) {
  const row = data.seatIds[Math.floor(Math.random() * 10)];
  const from = Math.floor(Math.random() * 19);
  const headers = { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${data.runId}-${user}` };
  if (pass) headers['X-Queue-Pass'] = pass;
  const res = http.post(`${BASE_URL}/api/performances/${data.performanceId}/holds`, JSON.stringify({ seatIds: row.slice(from, from + 2) }), { headers });
  holdMs.add(res.timings.duration);
  if (res.status === 201) created.add(1);
  else if (res.status === 409) refused.add(1);
  else failed.add(1);
}

export default function (data) {
  const user = exec.scenario.iterationInTest + 1;
  const queueUrl = `${BASE_URL}/api/performances/${data.performanceId}/queue`;
  const asUser = { headers: { 'X-User-Id': `${user}` } };
  const start = Date.now();
  if (MODE === 'direct') {
    hold(data, user);
    totalMs.add(Date.now() - start);
    return;
  }
  const res = http.post(queueUrl, null, asUser);
  joinMs.add(res.timings.duration);
  if (res.status !== 200) {
    failed.add(1);
    return;
  }
  joined.add(1);
  if (MODE === 'arrive') return;

  let me = res.json();
  while (me.state !== 'ADMITTED') {
    // Hỏi con số công khai; chỉ hỏi trạng thái riêng khi đã tới lượt.
    sleep(Math.min(me.pollAfterMs || 1000, 2000) / 1000 + Math.random() / 5);
    const progress = http.get(`${queueUrl}/progress`);
    progressCalls.add(1);
    if (progress.status === 200 && progress.json().admitted >= me.ticket) me = http.get(queueUrl, asUser).json();
  }
  hold(data, user, me.pass);
  totalMs.add(Date.now() - start);
}

export function teardown(data) {
  if (MODE === 'arrive') return;
  const r = getInvariants(BASE_URL, data.performanceId);
  if (!r.ok) throw new Error(`INVARIANT VIOLATED ${JSON.stringify(r)}`);
}

export function handleSummary(data) {
  const m = data.metrics;
  const count = (n) => (m[n] ? m[n].values.count : 0);
  const trend = (n) => (m[n] && m[n].values.max > 0 ? m[n].values : null);
  const result = {
    mode: MODE, users: USERS, admit: ADMIT, rate: RATE, seconds: SECONDS, performanceId: data.setup_data && data.setup_data.performanceId,
    joined: count('joined'), dropped: count('dropped_iterations'), created: count('created'), refused: count('refused'),
    failed: count('failed'), progressCalls: count('progress_calls'),
    join_ms: trend('join_ms'), hold_ms: trend('hold_ms'), total_ms: trend('total_ms'),
  };
  const out = { stdout: JSON.stringify(result) + '\n' };
  if (OUT) out[`/results/${OUT}`] = JSON.stringify(result, null, 2);
  return out;
}
