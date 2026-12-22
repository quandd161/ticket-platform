// Kịch bản 2: USERS người cùng giữ ghế trong một phòng nhỏ, mỗi người QTY ghế liền nhau, một lần thử, không xem trước ghế trống.
// Lặp trên HALLS phòng nối tiếp nhau để lần đo đủ dài. Dùng qua scripts/bench-seats.sh.
//   MODE=pick  user tự chọn ghế ngẫu nhiên (seatIds)
//   MODE=best  hệ thống chọn (bestAvailable)
import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { createSeatedPerformance, getInvariants } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const int = (name, fallback) => parseInt(__ENV[name] || fallback);
const HALLS = int('HALLS', '3');
const USERS = int('USERS', '10000');
const ROWS = int('ROWS', '10');
const PER_ROW = int('PER_ROW', '20');
const QTY = int('QTY', '2');
const VUS = int('VUS', '500');
const MODE = __ENV.MODE || 'pick';
const LABEL = __ENV.LABEL || 'dev';
const OUT = __ENV.OUT || '';

const created = new Counter('created');
const refused = new Counter('refused'); // 409: ghế đã mất / hết ghế
const failed = new Counter('failed'); // mọi thứ khác
const createdMs = new Trend('created_ms', true);
const refusedMs = new Trend('refused_ms', true);
const clock = new Trend('clock'); // mốc bắt đầu/kết thúc các request, để tính req/s không gồm setup

export const options = {
  scenarios: { seats: { executor: 'shared-iterations', vus: VUS, iterations: HALLS * USERS, maxDuration: '3m' } },
  summaryTrendStats: ['min', 'med', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '2m',
};

export function setup() {
  const runId = `${LABEL}-${Date.now()}`;
  const halls = [];
  for (let i = 0; i < HALLS; i++) halls.push(createSeatedPerformance(BASE_URL, ROWS, PER_ROW, `${runId}-${i}`));
  return { runId, halls };
}

export default function (data) {
  const i = exec.scenario.iterationInTest;
  const hall = data.halls[Math.floor(i / USERS)];
  let body;
  if (MODE === 'best') {
    body = { bestAvailable: { priceZoneId: hall.priceZoneId, quantity: QTY } };
  } else {
    const row = hall.seatIds[Math.floor(Math.random() * ROWS)];
    const from = Math.floor(Math.random() * (PER_ROW - QTY + 1));
    body = { seatIds: row.slice(from, from + QTY) };
  }
  clock.add(Date.now());
  const res = http.post(`${BASE_URL}/api/performances/${hall.performanceId}/holds`, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', 'X-User-Id': `${i + 1}`, 'Idempotency-Key': `${data.runId}-${i}` },
    tags: { name: 'POST /holds' },
  });
  clock.add(Date.now());
  if (res.status === 201) {
    created.add(1);
    createdMs.add(res.timings.duration);
  } else if (res.status === 409) {
    refused.add(1);
    refusedMs.add(res.timings.duration);
  } else {
    failed.add(1);
    if (__ITER < 1) console.log(`${res.status} ${res.body}`);
  }
}

export function teardown(data) {
  for (const h of data.halls) {
    const r = getInvariants(BASE_URL, h.performanceId);
    if (!r.ok) throw new Error(`INVARIANT VIOLATED ${JSON.stringify(r)}`);
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  const count = (n) => (m[n] ? m[n].values.count : 0);
  const trend = (n) => (m[n] ? m[n].values : null);
  const result = {
    label: LABEL, mode: MODE, halls: HALLS, users: USERS, seats: ROWS * PER_ROW, qty: QTY, vus: VUS,
    performanceIds: data.setup_data ? data.setup_data.halls.map((h) => h.performanceId) : [],
    created: count('created'), refused: count('refused'), failed: count('failed'),
    // thời gian của riêng phần đo, không gồm setup/teardown
    http: trend('http_req_duration{expected_response:true}'), created_ms: trend('created_ms'), refused_ms: trend('refused_ms'),
    seconds: (m.clock.values.max - m.clock.values.min) / 1000, iterations: m.iterations.values.count,
    iteration_rate: (m.iterations.values.count * 1000) / (m.clock.values.max - m.clock.values.min),
  };
  return OUT ? { [`/results/${OUT}`]: JSON.stringify(result, null, 2) } : { stdout: JSON.stringify(result) + '\n' };
}
