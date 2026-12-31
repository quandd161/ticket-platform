// Kịch bản "flash sale vé đứng": REQUESTS user khác nhau, mỗi người giữ 1 vé, tranh TICKETS vé.
// Mục tiêu P1/v0: tái hiện oversell (số hold tạo được > số vé).
//
//   docker compose --profile loadtest run --rm k6 run /scripts/oversell-ga.js
//   docker compose --profile loadtest run --rm -e TICKETS=1000 -e REQUESTS=5000 -e VUS=200 k6 run /scripts/oversell-ga.js
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';
import { textSummary } from 'https://jslib.k6.io/k6-summary/0.1.0/index.js';
import { createGaPerformance, getInvariants } from './lib/setup.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const TICKETS = parseInt(__ENV.TICKETS || '1000');
const REQUESTS = parseInt(__ENV.REQUESTS || '5000');
const VUS = parseInt(__ENV.VUS || '200');
const STRATEGY = __ENV.STRATEGY || 'unknown'; // chỉ để ghi nhãn kết quả; chiến lược thật cấu hình ở app
const OUT = __ENV.OUT || `oversell-ga-${STRATEGY}-${Date.now()}.json`; // tên file trong /results
const SAVE = (__ENV.SAVE || '1') !== '0'; // SAVE=0 cho lượt warm-up

// JWT_SECRET: người mua gửi token thật thay cho X-User-Id, để đo cả phần kiểm tra token (cần cùng khoá với app)
const JWT_SECRET = __ENV.JWT_SECRET || '';
const b64 = (o) => encoding.b64encode(JSON.stringify(o), 'rawurl');
function identity(userId) {
  if (!JWT_SECRET) return { 'X-User-Id': `${userId}` };
  const now = Math.floor(Date.now() / 1000);
  const body = `${b64({ alg: 'HS256' })}.${b64({ sub: `${userId}`, role: 'USER', verified: true, gen: 0, iat: now, exp: now + 3600 })}`;
  return { Authorization: `Bearer ${body}.${crypto.hmac('sha256', JWT_SECRET, body, 'base64rawurl')}` };
}

const holdsCreated = new Counter('holds_created');
const holdsSoldOut = new Counter('holds_sold_out');
const holdsReplayed = new Counter('holds_replayed'); // 200: cùng Idempotency-Key → trả hold cũ
const holdsOverloaded = new Counter('holds_overloaded'); // 503: hết connection DB
const holdsError = new Counter('holds_error');

export const options = {
  scenarios: {
    flash_sale: { executor: 'shared-iterations', vus: VUS, iterations: REQUESTS, maxDuration: '5m' },
  },
  thresholds: {
    // Không đặt ngưỡng oversell ở đây: v0 được kỳ vọng là oversell. Xem summary.
    holds_error: ['count==0'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  tags: { strategy: STRATEGY, testid: `oversell-ga-${STRATEGY}` },
};

export function setup() {
  const label = `${STRATEGY}-${Date.now()}`;
  const ids = createGaPerformance(BASE_URL, TICKETS, label);
  console.log(`performanceId=${ids.performanceId} gaInventoryId=${ids.gaInventoryId} tickets=${TICKETS}`);
  return { ...ids, runId: label };
}

export default function (data) {
  const userId = exec.scenario.iterationInTest + 1;
  const res = http.post(
    `${BASE_URL}/api/performances/${data.performanceId}/holds`,
    JSON.stringify({ gaInventoryId: data.gaInventoryId, quantity: 1 }),
    {
      headers: { 'Content-Type': 'application/json', ...identity(userId), 'Idempotency-Key': `${data.runId}-${userId}` },
      tags: { name: 'POST /holds' },
    },
  );
  if (res.status === 201) holdsCreated.add(1);
  else if (res.status === 200) holdsReplayed.add(1);
  else if (res.status === 409) holdsSoldOut.add(1);
  else if (res.status === 503) holdsOverloaded.add(1);
  else holdsError.add(1);
  check(res, { 'status is 201/409/503': (r) => [201, 409, 503].includes(r.status) });
}

export function teardown(data) {
  const report = getInvariants(BASE_URL, data.performanceId);
  console.log(`INVARIANTS ${JSON.stringify(report)}`);
}

export function handleSummary(data) {
  const created = data.metrics.holds_created ? data.metrics.holds_created.values.count : 0;
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  const oversold = Math.max(0, created - TICKETS);
  const soldOut = count('holds_sold_out');
  const overloaded = count('holds_overloaded');
  const errors = count('holds_error');
  const verdict = `\n=== ${STRATEGY}: tickets=${TICKETS} requests=${REQUESTS} vus=${VUS} → created=${created} sold_out=${soldOut} overloaded=${overloaded} errors=${errors} | OVERSOLD=${oversold} ===\n`;
  const result = {
    strategy: STRATEGY, tickets: TICKETS, requests: REQUESTS, vus: VUS,
    performanceId: data.setup_data ? data.setup_data.performanceId : null,
    holdsCreated: created, soldOut, overloaded, errors, oversold,
    finishedAt: new Date().toISOString(), metrics: data.metrics,
  };
  const out = { stdout: textSummary(data, { indent: ' ', enableColors: true }) + verdict };
  if (SAVE) out[`/results/${OUT}`] = JSON.stringify(result, null, 2);
  return out;
}
