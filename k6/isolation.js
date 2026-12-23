// Bão giữ vé đứng, trong khi người khác vẫn xem sự kiện. Đo hai thứ cùng lúc: số vé giữ được mỗi giây, và độ trễ của người xem.
// Chạy qua scripts/bench-split.sh.
//   VUS người giữ vé liên tục trong SECONDS giây; BROWSE lượt xem mỗi giây, bắt đầu trước bão QUIET giây để có mốc so sánh
import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { createGaPerformance } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL;
const VUS = parseInt(__ENV.VUS || '200');
const SECONDS = parseInt(__ENV.SECONDS || '25');
const QUIET = parseInt(__ENV.QUIET || '8');
const BROWSE = parseInt(__ENV.BROWSE || '100');

const holds = new Counter('holds');
const holdFailed = new Counter('hold_failed');
const holdMs = new Trend('hold_ms', true);
const quietMs = new Trend('browse_quiet_ms', true);
const stormMs = new Trend('browse_storm_ms', true);
const browseFailed = new Counter('browse_failed');

export const options = {
  scenarios: {
    storm: { executor: 'constant-vus', exec: 'storm', vus: VUS, startTime: `${QUIET}s`, duration: `${SECONDS}s` },
    browse: {
      executor: 'constant-arrival-rate', exec: 'browse', rate: BROWSE, timeUnit: '1s', duration: `${QUIET + SECONDS}s`,
      preAllocatedVUs: 50, maxVUs: 1000,
    },
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const label = `isolation-${Date.now()}`;
  return { ...createGaPerformance(BASE_URL, 1000000, label), label, start: Date.now() };
}

export function storm(data) {
  const user = exec.scenario.iterationInTest + 1;
  const res = http.post(`${BASE_URL}/api/performances/${data.performanceId}/holds`,
    JSON.stringify({ gaInventoryId: data.gaInventoryId, quantity: 1 }),
    { headers: { 'Content-Type': 'application/json', 'X-User-Id': `${user}`, 'Idempotency-Key': `${data.label}-${user}` } });
  holdMs.add(res.timings.duration);
  (res.status === 201 ? holds : holdFailed).add(1);
}

export function browse() {
  const quiet = exec.scenario.progress < (QUIET - 1) / (QUIET + SECONDS);
  const res = http.get(`${BASE_URL}/api/events?limit=20`);
  if (res.status !== 200) browseFailed.add(1);
  // Bỏ 1 giây quanh lúc bão bắt đầu
  else if (quiet) quietMs.add(res.timings.duration);
  else if (exec.scenario.progress > (QUIET + 1) / (QUIET + SECONDS)) stormMs.add(res.timings.duration);
}

export function handleSummary(data) {
  const m = data.metrics;
  const count = (n) => (m[n] ? m[n].values.count : 0);
  const trend = (n) => (m[n] ? m[n].values : null);
  const result = {
    performanceId: data.setup_data.performanceId, vus: VUS, seconds: SECONDS, browsePerSecond: BROWSE,
    holds: count('holds'), holdsPerSecond: Math.round(count('holds') / SECONDS), holdFailed: count('hold_failed'), holdMs: trend('hold_ms'),
    browseQuietMs: trend('browse_quiet_ms'), browseStormMs: trend('browse_storm_ms'), browseFailed: count('browse_failed'),
    browseDropped: count('dropped_iterations'),
  };
  const out = { stdout: JSON.stringify(result) + '\n' };
  if (__ENV.OUT) out[`/results/${__ENV.OUT}`] = JSON.stringify(result, null, 2);
  return out;
}
