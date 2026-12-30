// USERS người trong phòng chờ, theo đúng cách client phải hỏi. Dùng qua scripts/bench-queue-crowd.sh. Mặc định mọi người đã được nạp sẵn vào Redis;
// có ARRIVE_FROM và ARRIVE_TO (giây so với giờ mở) thì họ tự vào hàng, rải đều trong khoảng đó.
// Mỗi VU đóng vai USERS / VUS người: tới giờ ai phải hỏi thì hỏi hộ người đó. Server chậm thì lượt hỏi trễ dần, và độ trễ đó
// (delay_*: từ lúc phải hỏi tới lúc có câu trả lời) chính là thứ người dùng phải chịu.
// VU đang trễ thì hỏi hộ người đã ở trong hàng trước: ngoài đời họ không phải chờ kết nối của người đang xin vào.
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL;
const int = (name, fallback) => parseInt(__ENV[name] || fallback);
const USERS = int('USERS', '500000');
const VUS = int('VUS', '500');
const PERF = int('PERF', '1');
const OPENS_AT = int('OPENS_AT', '0'); // epoch ms
const SECONDS = int('SECONDS', '120'); // chạy tiếp chừng này sau giờ mở
const PASS_TTL = int('PASS_TTL', '300');
const LEAD = int('LEAD', '45'); // giây trước giờ mở tính vào biểu đồ
const ARRIVE = __ENV.ARRIVE_FROM ? [int('ARRIVE_FROM'), int('ARRIVE_TO')].map((s) => OPENS_AT + s * 1000) : null;
const STEP = 5;
const TICK = 100;

const phases = ['before', 'opening', 'later']; // trước giờ mở; 60 giây đầu; sau đó
const perPhase = (name) => Object.fromEntries(phases.map((p) => [p, new Trend(`${name}_${p}`, true)]));
const delayMs = perPhase('delay');
const httpMs = perPhase('http');
const ticketAfter = new Trend('ticket_after_s'); // biết số thứ tự sau giờ mở bao lâu
const passLost = new Trend('pass_lost_s'); // tới lượt rồi mà bao lâu sau mới cầm được pass
const admitted = new Counter('admitted');
const joinDelay = new Trend('delay_join', true);
const buckets = Array.from({ length: Math.ceil((LEAD + SECONDS) / STEP) }, (_, i) => i);
const perBucket = (name) => buckets.map((i) => new Counter(`${name}_${i}`));
const join = perBucket('join');
const personal = perBucket('personal');
const progress = perBucket('progress');
const failed = perBucket('failed');
const refused = perBucket('refused'); // phần của failed thuộc về người đã ở trong hàng
const delayAt = buckets.map((i) => new Trend(`delay_at_${i}`, true));

export const options = {
  scenarios: { main: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: `${LEAD + SECONDS + 60}s` } },
  summaryTrendStats: ['count', 'med', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const url = `${BASE_URL}/api/performances/${PERF}/queue`;
  const size = Math.floor(USERS / VUS);
  const first = exec.scenario.iterationInTest * size + 1;
  const end = OPENS_AT + SECONDS * 1000;
  const ticket = new Array(size).fill(0);
  const due = new Array(size);
  const outside = new Array(size).fill(!!ARRIVE); // chưa vào hàng
  const wheels = [new Map(), new Map()]; // người đã ở trong hàng, người còn ở ngoài
  let slot = Math.floor(Date.now() / TICK);
  const at = (i, when) => {
    const s = Math.max(slot, Math.floor(when / TICK));
    due[i] = s * TICK; // lúc thật sự định gửi: tính từ `when` thì ra số âm, vì gửi sớm hơn tới một nhịp
    const wheel = wheels[outside[i] ? 1 : 0];
    if (wheel.has(s)) wheel.get(s).push(i);
    else wheel.set(s, [i]);
  };
  const later = (ms) => Date.now() + ms * (1 + Math.random() / 10);
  const ask = (i, path, params, counters) => {
    const res = counters === join ? http.post(url, null, params) : http.get(url + path, params);
    const now = Date.now();
    const phase = now < OPENS_AT ? 'before' : now < OPENS_AT + 60000 ? 'opening' : 'later';
    (counters === join ? joinDelay : delayMs[phase]).add(now - due[i]);
    httpMs[phase].add(res.timings.duration);
    const b = Math.min(buckets.length - 1, Math.max(0, Math.floor(((now - OPENS_AT) / 1000 + LEAD) / STEP)));
    (res.status === 200 ? counters : failed)[b].add(1);
    if (res.status !== 200 && counters !== join) refused[b].add(1);
    delayAt[b].add(now - due[i]);
    return res.status === 200 ? res.json() : null;
  };
  const askPersonal = (i) => {
    const me = ask(i, '', { headers: { 'X-User-Id': `${first + i}` } }, outside[i] ? join : personal);
    if (me) outside[i] = false;
    if (!me) at(i, later(2000));
    else if (me.state === 'ADMITTED') {
      admitted.add(1);
      const lost = PASS_TTL - (Date.parse(me.passExpiresAt) - Date.parse(me.serverTime)) / 1000;
      passLost.add(lost);
      if (lost > 15) console.log(`mất ${lost.toFixed(0)}s: số ${ticket[i]}, hỏi trễ ${Date.now() - due[i]} ms, ${((Date.now() - OPENS_AT) / 1000).toFixed(0)}s sau giờ mở`);
    } else {
      if (me.ticket && !ticket[i]) {
        ticket[i] = me.ticket;
        ticketAfter.add((Date.now() - OPENS_AT) / 1000);
      }
      at(i, Date.now() + me.pollAfterMs);
    }
  };
  const askProgress = (i) => {
    const p = ask(i, '/progress', undefined, progress);
    if (!p) at(i, later(2000));
    else if (p.admitted >= ticket[i]) askPersonal(i);
    else at(i, later(Math.min(30000, Math.max(1000, (ticket[i] - p.admitted - 1) / p.admitPerSecond * 250))));
  };

  // Mỗi người đã vào hàng trong 30 giây vừa rồi, nên lượt hỏi đầu tiên rải đều trong 30 giây tới.
  if (ARRIVE) for (let i = 0; i < size; i++) at(i, ARRIVE[0] + Math.random() * (ARRIVE[1] - ARRIVE[0]));
  else for (let i = 0; i < size; i++) at(i, Math.min(Date.now() + Math.random() * 30000, OPENS_AT + Math.random() * 5000));
  const ready = [[], []], next = [0, 0]; // đã tới giờ hỏi, và đã hỏi tới đâu
  while (Date.now() < end) {
    for (; slot * TICK <= Date.now(); slot++) {
      wheels.forEach((wheel, lane) => {
        for (const i of wheel.get(slot) || []) ready[lane].push(i);
        wheel.delete(slot);
      });
    }
    const lane = next[0] < ready[0].length ? 0 : 1;
    if (next[lane] === ready[lane].length) {
      sleep(Math.max(1, slot * TICK - Date.now()) / 1000);
      continue;
    }
    const i = ready[lane][next[lane]++];
    if (ticket[i]) askProgress(i);
    else askPersonal(i);
  }
}

export function handleSummary(data) {
  const v = (n) => (data.metrics[n] ? data.metrics[n].values : null);
  const n = (name) => (v(name) ? v(name).count : 0);
  const result = {
    users: USERS, seconds: SECONDS, lead: LEAD, step: STEP, admitted: n('admitted'),
    delay_ms: Object.fromEntries(phases.map((p) => [p, v(`delay_${p}`)])),
    http_ms: Object.fromEntries(phases.map((p) => [p, v(`http_${p}`)])),
    arrive: ARRIVE && ARRIVE.map((t) => (t - OPENS_AT) / 1000), join_delay_ms: v('delay_join'),
    ticket_after_s: v('ticket_after_s'), pass_lost_s: v('pass_lost_s'),
    timeline: buckets.map((i) => ({ from: i * STEP - LEAD, join: n(`join_${i}`), personal: n(`personal_${i}`), progress: n(`progress_${i}`), failed: n(`failed_${i}`), refused: n(`refused_${i}`), delay_ms: v(`delay_at_${i}`) })),
  };
  return { [`/results/${__ENV.OUT}`]: JSON.stringify(result, null, 1) };
}
