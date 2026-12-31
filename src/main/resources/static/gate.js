// Trang soát vé trên điện thoại (ADR-0034). Phần quyết định nằm ở gate-core.js.
import { api, session } from '/api.js';
import { band, button, day, every, field, form, h, hero, main, put, signIn, start, toast, when } from '/ui.js';
import { forgetExcept, Gate, keep, kept, unreachable, unsent } from '/gate-core.js';

const time = (t) => new Date(t).toLocaleTimeString('vi-VN');

// ---------- chọn suất ----------
async function home() {
  const saved = await kept('shows').catch(() => null);
  let shows = saved, offline = false;
  try {
    shows = (await api('GET', '/api/gate/performances', undefined, { tries: 2, timeout: 5000 })).performances;
    await keep('shows', shows).catch(() => {});
    await forgetExcept(shows.map((s) => s.id)).catch(console.error);
  } catch (e) {
    if (!unreachable(e) || !saved) throw e;
    offline = true;
  }
  const waiting = await unsent().catch(() => 0);
  return [hero('Chọn suất diễn', 'Mở suất cần soát lúc còn mạng một lần, sau đó mất mạng vẫn soát được.'),
    band(offline && h('p', { class: 'err' }, 'Đang mất mạng, đây là danh sách đã lưu trong máy.'),
      waiting > 0 && h('p', { class: 'box' }, `Còn ${waiting} lượt cho vào lúc mất mạng chưa báo về. Mở một suất khi có mạng để gửi.`),
      shows.length ? h('ul', { class: 'list' }, shows.map((s) => h('li', {}, h('a', { class: `stub ${s.status === 'CANCELLED' ? 'dead' : ''}`, href: `#/scan/${s.id}` }, day(s.startsAt),
        h('div', { class: 'what' }, h('b', {}, s.event), `${when(s.startsAt)}, ${s.venue}`), h('div', { class: 'side' }, s.status === 'CANCELLED' ? h('span', { class: 'tag' }, 'Đã huỷ') : 'Soát vé')))))
        : h('p', {}, 'Không có suất diễn nào từ hôm qua tới 30 ngày nữa.'))];
}

/** Tên suất, khu và ghế, để người soát chỉ đường. Không có thì vẫn soát được. */
async function names(id) {
  const key = `names:${id}`;
  try {
    const perf = await api('GET', `/api/performances/${id}`, undefined, { tries: 1, timeout: 5000 });
    const [ev, map] = await Promise.all([api('GET', `/api/events/${perf.eventId}`, undefined, { timeout: 5000 }), api('GET', `/api/performances/${id}/seat-map`, undefined, { timeout: 20_000 })]);
    const seats = {};
    for (const s of map.sections) for (const r of s.rows) for (const x of r.seats) seats[x.id] = `${s.name}, hàng ${r.label}, ghế ${x.number}`;
    const all = { event: ev.name, startsAt: perf.startsAt, zones: Object.fromEntries(perf.priceZones.map((z) => [z.id, z.name])), seats };
    await keep(key, all).catch(() => {});
    return all;
  } catch (e) {
    return await kept(key).catch(() => null) || { event: 'Suất diễn', zones: {}, seats: {} };
  }
}

// ---------- tiếng báo ----------
let audio;
function beep(good) {
  navigator.vibrate?.(good ? 60 : [200, 80, 200]);
  if (!audio) return;
  const at = audio.currentTime;
  for (const [from, hz, long] of good ? [[0, 990, 0.12]] : [[0, 200, 0.25], [0.32, 200, 0.25]]) {
    const o = audio.createOscillator(), g = audio.createGain();
    o.type = good ? 'sine' : 'square';
    o.frequency.value = hz;
    g.gain.value = 0.25;
    o.connect(g).connect(audio.destination);
    o.start(at + from);
    o.stop(at + from + long);
  }
}

// ---------- camera ----------
const cameraTrouble = (e) => (!isSecureContext ? 'Trình duyệt chỉ cho dùng camera khi trang mở bằng HTTPS (hoặc localhost).'
  : e?.name === 'NotAllowedError' ? 'Trang chưa được phép dùng camera. Mở cài đặt của trang trên trình duyệt, cho phép camera rồi thử lại.'
  : e?.name === 'NotFoundError' ? 'Máy này không có camera.' : 'Không mở được camera. Ứng dụng khác đang dùng nó thì đóng lại rồi thử lại.');

/** Đọc QR liên tục từ camera. @param busy đang có kết quả trên màn hình thì chưa đọc tiếp */
function camera(video, busy, saw) {
  const canvas = document.createElement('canvas'), pen = canvas.getContext('2d', { willReadFrequently: true });
  let stream, worker, timer, lock, wanted = false;
  const next = (ms) => { clearTimeout(timer); timer = setTimeout(look, ms); };
  function look() {
    if (!stream) return;
    if (busy() || video.readyState < 2) return next(100);
    // Đúng ô vuông người soát nhìn thấy trên màn hình
    const whole = Math.min(video.videoWidth, video.videoHeight), side = Math.min(whole, 640);
    canvas.width = canvas.height = side;
    pen.drawImage(video, (video.videoWidth - whole) / 2, (video.videoHeight - whole) / 2, whole, whole, 0, 0, side, side);
    const { buffer } = pen.getImageData(0, 0, side, side).data;
    worker.postMessage({ pixels: buffer, side }, [buffer]);
  }
  async function on() {
    if (!navigator.mediaDevices) throw new Error('no camera');
    const got = await navigator.mediaDevices.getUserMedia({ audio: false, video: { facingMode: 'environment', width: { ideal: 1280 }, height: { ideal: 720 } } });
    if (!wanted) return got.getTracks().forEach((t) => t.stop());   // người ta đã rời trang trong lúc chờ
    off();
    stream = got;
    video.srcObject = got;
    await video.play();
    worker ??= new Worker('/gate-decode.js');
    worker.onmessage = ({ data }) => { if (data && !busy()) saw(data); next(60); };
    navigator.wakeLock?.request('screen').then((l) => { if (stream) lock = l; else l.release(); }).catch(() => {});   // không có thì màn hình có thể tự tắt
    next(0);
  }
  function off() {
    clearTimeout(timer);
    stream?.getTracks().forEach((t) => t.stop());
    stream = null;
    lock?.release().catch(() => {});
    lock = null;
  }
  // Điện thoại cất trang đi thì ngắt camera; mở lại thì bật lại
  const shown = () => { if (!wanted) return; if (document.hidden) off(); else on().catch((e) => toast(cameraTrouble(e))); };
  document.addEventListener('visibilitychange', shown);
  return {
    start: () => { wanted = true; return on(); },
    close() { wanted = false; off(); worker?.terminate(); document.removeEventListener('visibilitychange', shown); },
    /** Đèn pin; undefined nếu máy không cho trang điều khiển. */
    torch() {
      const track = stream?.getVideoTracks()[0];
      return track?.getCapabilities?.().torch ? (lit) => track.applyConstraints({ advanced: [{ torch: lit }] }) : undefined;
    },
  };
}

// ---------- soát vé ----------
const words = {
  ACCEPTED: ['MỜI VÀO', ''],
  ALREADY_USED: ['VÉ ĐÃ DÙNG', ''],
  REVOKED: ['VÉ KHÔNG CÒN HIỆU LỰC', 'Vé đã bị huỷ, đã trả, hoặc đã sang tay người khác. Chủ mới có mã QR mới.'],
  WRONG_PERFORMANCE: ['SAI SUẤT DIỄN', ''],
  UNKNOWN_TICKET: ['KHÔNG CÓ VÉ NÀY', 'Chữ ký đúng nhưng hệ thống không có vé. Báo ban tổ chức.'],
  INVALID_QR: ['VÉ GIẢ', 'Mã này không do hệ thống phát ra.'],
  NOT_A_TICKET: ['KHÔNG PHẢI VÉ', 'Mã này không phải mã vé. Nhờ khách mở mục Vé của tôi.'],
  CANNOT_CHECK: ['CHƯA KIỂM TRA ĐƯỢC', 'Đang mất mạng và máy này không tự kiểm tra được vé này. Chưa cho vào, thử lại khi có mạng.'],
};

async function scan(raw, p) {
  const id = Number(raw);
  const chip = h('p', { class: 'chip', role: 'status' }), count = h('b', {}), notes = h('div');
  let redraw = () => {};   // chưa có gì để vẽ khi còn đang tải
  const gate = new Gate(id, () => redraw());
  await gate.load();
  const [about] = await Promise.all([names(id), gate.contact()]);
  if (gate.stopped) throw gate.stopped;
  if (!gate.listsAt) throw new Error('Máy này chưa có dữ liệu của suất diễn. Cần có mạng một lần rồi mới soát được khi mất mạng.');
  const place = (r) => about.seats[r.seatId] || (r.seatId ? `Ghế số ${r.seatId}` : `Vé đứng${about.zones[r.priceZoneId] ? `, ${about.zones[r.priceZoneId]}` : ''}`);
  const shows = await kept('shows').catch(() => null) || [];

  const video = h('video', { playsInline: true, muted: true, 'aria-label': 'Hình từ camera' });
  const verdict = h('div', { class: 'verdict', role: 'alert', hidden: true });
  const view = h('div', { class: 'view' }, video, verdict);
  let deciding = false, showing = false, closing;
  const last = { text: null, at: 0 };   // mã vừa đọc vẫn nằm trước ống kính thì không quét lại
  const cam = camera(video, () => deciding || showing || !!gate.stopped, (text) => {
    const again = text === last.text && Date.now() - last.at < 3000;
    last.text = text;
    last.at = Date.now();
    if (!again) decide(text);
  });
  p.close = () => { clearTimeout(closing); cam.close(); };

  async function decide(text) {
    if (deciding || showing) return;
    deciding = true;
    try {
      show(await gate.scan(text));
    } catch (e) {
      if (e.status === undefined) console.error(e);
      if (gate.stopped) toast(e.message);
      else show({ result: 'CANNOT_CHECK', why: e.status === undefined ? 'Máy không ghi được lượt quét này. Chưa cho vào, hãy dùng máy khác.' : e.message });
    } finally {
      deciding = false;
      draw();
    }
  }
  function show(r) {
    const good = r.result === 'ACCEPTED', [title, why] = words[r.result];
    const other = r.result === 'WRONG_PERFORMANCE' && shows.find((s) => s.id === r.performanceId);
    showing = true;
    verdict.className = `verdict ${good ? 'good' : r.result === 'CANNOT_CHECK' ? 'unsure' : 'bad'}`;
    put(verdict, h('div', { class: 'mark', 'aria-hidden': 'true' }, good ? '✓' : r.result === 'CANNOT_CHECK' ? '?' : '✕'), h('h2', {}, title),
      r.ticketId && r.result !== 'WRONG_PERFORMANCE' && h('p', { class: 'place' }, place(r)),
      r.result === 'ALREADY_USED' && h('p', {}, r.mine ? `Đã quét ở chính máy này lúc ${time(r.usedAt)}.` : `Đã vào lúc ${time(r.usedAt)}, quét ở ${r.usedBy}.`),
      r.result === 'WRONG_PERFORMANCE' && h('p', {}, other ? `Vé của ${other.event}, ${when(other.startsAt)}.` : 'Vé của một suất diễn khác.'),
      r.offline && h('p', {}, 'Đang mất mạng: đã lưu vào máy, sẽ báo về sau.'),
      (r.why || why) && h('p', {}, r.why || why), !good && button('Quét tiếp', next, 'after'));
    verdict.hidden = false;
    verdict.onclick = good ? next : null;
    beep(good);
    if (good) closing = setTimeout(next, 1600); else verdict.querySelector('button').focus();
  }
  function next() {
    clearTimeout(closing);
    last.at = Date.now();
    showing = false;
    verdict.hidden = true;
  }

  const state = () => (gate.stopped ? ['stop', 'Đã ngừng soát'] : gate.online ? ['on', 'Có mạng'] : gate.ready ? ['off', 'Mất mạng, vẫn soát được'] : ['stop', 'Mất mạng, máy này không tự kiểm tra được vé']);
  function draw() {
    if (!p.alive) return;
    const [cls, text] = state();
    chip.className = `chip ${cls}`;
    put(chip, text, gate.pending > 0 && `. Còn ${gate.pending} lượt chờ báo về`);
    put(count, String(gate.admitted));
    put(notes,
      gate.stopped && h('div', { class: 'box' }, h('p', { class: 'err' }, gate.stopped.status === 401 ? 'Phiên đăng nhập đã hết. Đăng nhập lại để soát tiếp; các lượt đã quét vẫn nằm trong máy.' : `Đã ngừng soát: ${gate.stopped.message}`),
        gate.stopped.status === 401 ? button('Đăng nhập lại', signIn, 'main') : h('a', { class: 'button', href: '#/' }, 'Chọn suất khác')),
      gate.online === false && gate.ready && !gate.stopped && h('p', { class: 'muted' }, `Vé vào ở cổng khác sau ${time(gate.listsAt)} thì máy này chưa biết.`),
      gate.online && !gate.ready && h('p', { class: 'err' }, gate.saved ? 'Trình duyệt này không tự kiểm tra được chữ ký vé, nên mất mạng là phải dừng soát. Cập nhật trình duyệt, hoặc mở trang bằng HTTPS.'
        : 'Trình duyệt không cho cất dữ liệu (đang ở chế độ ẩn danh?), nên mất mạng là phải dừng soát.'),
      gate.late.length > 0 && h('details', { class: 'late' }, h('summary', {}, `${gate.late.length} vé đã cho vào lúc mất mạng nhưng không hợp lệ`), h('p', {}, 'Người đã vào rồi. Ban tổ chức cũng thấy danh sách này.'),
        h('ul', {}, gate.late.map((r) => h('li', {}, `${time(r.at)}: ${r.ticketId ? place(r) : 'vé không rõ'}. `, r.result === 'ALREADY_USED' ? `Vé này đã vào lúc ${time(r.usedAt)} ở ${r.usedBy}.` : `${words[r.result][0]}.`)))));
  }

  const light = button('Bật đèn', async () => { const on = light.textContent === 'Bật đèn'; await cam.torch()?.(on); put(light, on ? 'Tắt đèn' : 'Bật đèn'); });
  light.hidden = true;
  const retry = button('Mở camera', openCamera, 'main');
  async function openCamera() {
    try { await cam.start(); retry.hidden = true; light.hidden = !cam.torch(); } catch (e) { retry.hidden = false; toast(cameraTrouble(e)); }
  }
  const box = h('div', { class: 'gate' });
  put(box, h('div', { class: 'band narrow' }, h('h1', {}, about.event), h('p', {}, about.startsAt ? when(about.startsAt) : ''), notes,
    form(field('Cổng hoặc máy này tên gì', 'device', { maxLength: 100, value: gate.device || '', placeholder: 'Cổng A' }), 'Bắt đầu soát vé', async ({ device }) => {
      audio ??= new (window.AudioContext || window.webkitAudioContext)();   // trình duyệt chỉ cho phát tiếng sau một lần chạm
      audio.resume();
      await gate.name(device.trim() || 'Cổng');
      navigator.storage?.persist?.();   // xin trình duyệt đừng tự dọn dữ liệu
      put(box, h('div', { class: 'top' }, h('div', {}, h('b', {}, about.event), h('span', {}, gate.device)), chip), notes, view,
        h('div', { class: 'foot' }, h('p', {}, 'Máy này đã cho vào: ', count), h('div', { class: 'row' }, light, retry),
          h('details', {}, h('summary', {}, 'Đầu đọc cầm tay, hoặc dán mã'), form(field('Mã vé', 'code', { autocomplete: 'off', autocapitalize: 'off', spellcheck: 'false' }), 'Kiểm tra', async ({ code }) => {
            const input = document.getElementById('f-code');
            input.value = '';
            await decide(code);
          }))));
      draw();
      await openCamera();
    }),
    h('p', { class: 'after muted' }, 'Tên này hiện ở máy khác khi họ gặp lại vé đã quét ở đây.')));
  redraw = draw;
  every(p, 5000, async () => { if (gate.stopped?.status !== 401 || session.get()) await gate.contact(); });
  draw();
  return box;
}

// ---------- mở được trang khi mất mạng ----------
if ('serviceWorker' in navigator) {
  navigator.serviceWorker.addEventListener('message', (e) => { if (e.data === 'changed') toast('Trang có bản mới, sẽ dùng từ lần mở sau'); });
  navigator.serviceWorker.register('/gate-sw.js', { scope: '/gate', updateViaCache: 'none' }).then(() => navigator.serviceWorker.ready).then((r) => r.active.postMessage('update')).catch(console.error);
}
start({ '': home, scan }, (s) => [h('a', { href: '#/' }, 'Chọn suất'), s && s.role !== 'GATE' && h('a', { href: '/admin.html' }, 'Quản lý'), h('a', { href: '/#/account' }, 'Tài khoản')]);
