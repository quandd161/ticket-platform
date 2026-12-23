// Kịch bản 4 (HANDOFF §8) — giờ mở cổng: DEVICES máy quét, 10% offline; 2% vé bị đưa ra hai lần (ảnh chụp màn hình gửi cho nhau).
// Máy offline tự cho vào, có mạng lại thì gửi hết lên, mỗi lô gửi hai lần như khi mất câu trả lời. Chạy qua scripts/bench-after-sale.sh.
import http from 'k6/http';
import { sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const PERF = parseInt(__ENV.PERF);
const SECONDS = parseInt(__ENV.SECONDS || '60');
const DEVICES = 40;
const OFFLINE = 4;
const qrs = new SharedArray('qrs', () => open(`/results/${__ENV.QRS}`).trim().split('\n'));

const scanMs = new Trend('scan_ms', true);
const syncMs = new Trend('sync_ms', true);
const results = {};
for (const r of ['ACCEPTED', 'ALREADY_USED', 'other', 'error', 'sync_ACCEPTED', 'sync_ALREADY_USED', 'sync_other', 'sync_error']) results[r] = new Counter(`gate_${r}`);

const isOffline = (device) => device < OFFLINE;
const firstDevice = (t) => t % DEVICES;
const secondDevice = (t) => (t % 50 === 0 ? Math.floor(t / 50) % DEVICES : -1);

/** Các lượt quét của một máy: vé chính, rồi các bản sao chen vào giữa. */
function scansOf(device) {
  const mine = [];
  for (let t = 0; t < qrs.length; t++) {
    if (firstDevice(t) === device) mine.push(t);
    if (secondDevice(t) === device) mine.push(t);
  }
  return mine;
}
// UUID cố định theo (lượt chạy, máy, thứ tự): gửi lại là đúng lượt quét cũ
const scanId = (device, i) => `00000000-0000-4${String(device).padStart(3, '0')}-8000-${String(PERF * 1000000 + i).padStart(12, '0')}`;

export const options = {
  scenarios: {
    online: { executor: 'per-vu-iterations', vus: DEVICES - OFFLINE, iterations: 1, maxDuration: `${SECONDS * 3}s`, exec: 'online' },
    // Chỉ một lượt chạy online kéo dài hơn dự kiến mới chen vào đây; kết quả cuối vẫn vậy vì mọi lượt offline đều bị đối chiếu
    offline: { executor: 'per-vu-iterations', vus: OFFLINE, iterations: 1, startTime: `${SECONDS + 3}s`, exec: 'offline' },
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

function send(device, scans, trend, prefix) {
  const res = http.post(`${BASE_URL}/api/gate/check-ins`, JSON.stringify({ performanceId: PERF, device: `gate-${device}`, scans }), {
    headers: { 'Content-Type': 'application/json' },
  });
  trend.add(res.timings.duration);
  if (res.status !== 200) return results[`${prefix}error`].add(1);
  for (const r of res.json('results')) (results[prefix + r.result] || results[`${prefix}other`]).add(1);
}

export function online() {
  const device = OFFLINE + ((__VU - 1) % (DEVICES - OFFLINE));
  const mine = scansOf(device);
  const start = Date.now();
  mine.forEach((t, i) => {
    const due = start + (i * SECONDS * 1000) / mine.length;
    if (due > Date.now()) sleep((due - Date.now()) / 1000);
    send(device, [{ scanId: scanId(device, i), qr: qrs[t], admitted: false }], scanMs, '');
  });
}

export function offline() {
  const device = (__VU - 1) % OFFLINE;
  const seen = {};
  const doors = Date.now() - 1800e3;
  const admitted = [];
  scansOf(device).forEach((t, i) => {
    if (seen[t]) return; // máy tự nhớ vé nó đã cho vào
    seen[t] = true;
    admitted.push({ scanId: scanId(device, i), qr: qrs[t], admitted: true, scannedAt: new Date(doors + i * 1000).toISOString() });
  });
  for (let i = 0; i < admitted.length; i += 500) {
    const batch = admitted.slice(i, i + 500);
    send(device, batch, syncMs, 'sync_');
    send(device, batch, syncMs, 'sync_');
  }
}

export function handleSummary(data) {
  const count = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  // Tính trước từ cách chia vé: bản sao gặp ít nhất một máy offline khác máy kia thì cả hai người đều vào được.
  let rejectedOnline = 0;
  let incidents = 0;
  for (let t = 0; t < qrs.length; t += 50) {
    const a = firstDevice(t);
    const b = secondDevice(t);
    if (a === b) rejectedOnline += isOffline(a) ? 0 : 1;
    else if (isOffline(a) || isOffline(b)) incidents++;
    else rejectedOnline++;
  }
  const out = {
    performanceId: PERF, tickets: qrs.length, devices: DEVICES, offlineDevices: OFFLINE, seconds: SECONDS,
    scanMs: data.metrics.scan_ms.values, syncBatchMs: data.metrics.sync_ms ? data.metrics.sync_ms.values : null,
    onlineScans: data.metrics.scan_ms.values.count || count('gate_ACCEPTED') + count('gate_ALREADY_USED') + count('gate_other') + count('gate_error'),
    results: Object.fromEntries(Object.keys(results).map((r) => [r, count(`gate_${r}`)])),
    expected: { rejectedOnline, incidents },
  };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(out, null, 2) };
}
