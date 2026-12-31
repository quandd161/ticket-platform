import { api, newKey, now, session } from '/api.js';
import { band, button, clock, countdown, day, every, field, form, go, h, hero, money, open, put, signedIn, start, toast, when } from '/ui.js';

// ---------- tài khoản ----------
function enter(s, email) {
  session.set({ ...s, email });
  if (!s.emailVerified && s.role !== 'GATE') return go('#/verify');   // máy quét không có hộp thư
  goBack();
}
function goBack() {
  const back = sessionStorage.getItem('back') || (session.get()?.role === 'GATE' ? '/gate.html' : '/#/');
  sessionStorage.removeItem('back');
  if (back.startsWith('/#')) go(back.slice(1)); else location.href = back;
}
function login() {
  const fields = () => [field('Email', 'email', { type: 'email', autocomplete: 'email' }), field('Mật khẩu', 'password', { type: 'password', minLength: 8, autocomplete: 'current-password' })];
  const box = h('div', { class: 'band narrow' });
  const submit = (action) => async ({ email, password }) => { const to = email.trim().toLowerCase();
    await orAskCode(box, to, password, async () => enter(await api('POST', `/api/auth/${action}`, { email, password }, { tries: 1 }), to)); };
  const draw = (isNew) => put(box, h('h1', {}, isNew ? 'Tạo tài khoản' : 'Đăng nhập'),
    isNew && h('p', { class: 'muted' }, 'Mật khẩu từ 8 ký tự. Bạn sẽ nhận một mã 6 số qua email.'),
    form(fields(), isNew ? 'Tạo tài khoản' : 'Đăng nhập', submit(isNew ? 'register' : 'login')),
    h('div', { class: 'row after' }, button(isNew ? 'Đã có tài khoản' : 'Tạo tài khoản mới', () => draw(!isNew)), !isNew && h('a', { href: '#/forgot' }, 'Quên mật khẩu')));
  draw(false);
  return box;
}
/** Tài khoản bật hai lớp: mật khẩu đúng rồi thì hỏi tiếp mã, và gửi cả hai một lần nữa. */
async function orAskCode(box, email, password, run) {
  try { await run(); } catch (e) {
    if (e.type !== 'two-factor-code-required') throw e;
    put(box, h('h1', {}, 'Nhập mã đăng nhập'), h('p', {}, 'Mở ứng dụng xác thực trên điện thoại và nhập mã 6 số của Ticketing.'),
      form(secondCode(), 'Đăng nhập', async ({ code }) => enter(await api('POST', '/api/auth/login', { email, password, code }, { tries: 1 }), email)),
      h('p', { class: 'after muted' }, 'Mất điện thoại thì nhập một mã dự phòng. Không còn mã nào thì nhờ một quản trị viên khác gỡ đăng nhập hai lớp.'));
    document.getElementById('f-code').focus();
  }
}
const secondCode = (label = 'Mã 6 số hoặc mã dự phòng') => field(label, 'code', { autocomplete: 'one-time-code', autocapitalize: 'characters', spellcheck: 'false' });
/** Chỉ có ở bản chạy thử: thư không ra ngoài mà nằm trong hộp thư giả lập. */
function trialMail(email) {
  const box = h('div');
  const inbox = () => api('GET', `/mock-mail/inbox?to=${encodeURIComponent(email)}`, undefined, { tries: 1 });
  inbox().then(() => put(box, h('div', { class: 'box' }, h('b', {}, 'Bản chạy thử: '), 'thư không được gửi đi thật. ', button('Xem hộp thư giả lập', async () => {
    const list = await inbox();
    toast(list.length ? `${list.at(-1).subject}. ${list.at(-1).body}` : 'Thư chưa tới, thử lại sau một giây');
  })))).catch(() => {});
  return box;
}
async function verify() {
  const s = session.get();
  if (!s) { go('#/login'); return null; }
  return h('div', { class: 'band narrow' }, h('h1', {}, 'Xác minh email'), h('p', {}, `Nhập mã 6 số vừa gửi tới ${s.email}.`),
    form(field('Mã xác minh', 'code', { inputMode: 'numeric', autocomplete: 'one-time-code', pattern: '\\s*[0-9]{6}\\s*' }), 'Xác minh',
      async ({ code }) => { enter(await api('POST', '/api/auth/verify-email', { code }), s.email); toast('Đã xác minh, bạn có thể mua vé'); }),
    h('div', { class: 'row after' }, button('Gửi lại mã', async () => { await api('POST', '/api/auth/email-code'); toast('Đã gửi mã mới'); }), button('Đăng xuất', signOut)), trialMail(s.email));
}
const newPassword = (name, label) => field(label, name, { type: 'password', minLength: 8, autocomplete: 'new-password' });
function forgot() {
  const box = h('div', { class: 'band narrow' });
  const typeCode = (email) => put(box, h('h1', {}, 'Đặt mật khẩu mới'), h('p', {}, `Nếu ${email} có tài khoản, một mã 10 ký tự vừa được gửi tới đó. Mã dùng được trong 30 phút.`),
    form([field('Mã trong thư', 'code', { autocomplete: 'one-time-code', autocapitalize: 'characters', spellcheck: 'false' }), newPassword('password', 'Mật khẩu mới')], 'Đổi mật khẩu',
      async ({ code, password }) => { await orAskCode(box, email, password, async () => enter(await api('POST', '/api/auth/reset-password', { email, code: code.trim(), password }, { tries: 1 }), email)); toast('Đã đổi mật khẩu. Mọi thiết bị khác đã bị đăng xuất'); }),
    h('div', { class: 'row after' }, button('Gửi lại thư', async () => { await api('POST', '/api/auth/forgot-password', { email }); toast('Đã gửi lại, xem cả hộp thư rác'); })), trialMail(email));
  put(box, h('h1', {}, 'Quên mật khẩu'), h('p', {}, 'Nhập email của tài khoản để nhận mã đặt lại mật khẩu.'),
    form(field('Email', 'email', { type: 'email', autocomplete: 'email' }), 'Gửi mã', async ({ email }) => { const to = email.trim().toLowerCase(); await api('POST', '/api/auth/forgot-password', { email: to }); typeCode(to); }));
  return box;
}
function signOut() { session.set(null); go('#/'); }
function account() {
  const s = signedIn();
  if (!s) return null;
  return h('div', { class: 'band narrow' }, h('h1', {}, 'Tài khoản'), h('p', {}, s.email || '', !s.emailVerified && s.role !== 'GATE' && h('span', {}, ' (chưa xác minh, ', h('a', { href: '#/verify' }, 'nhập mã'), ')')),
    h('div', { class: 'row after' }, button('Đăng xuất', signOut),
      button('Đăng xuất mọi thiết bị', async () => { await api('POST', '/api/auth/logout-everywhere'); signOut(); toast('Đã đăng xuất ở mọi thiết bị'); })),
    invitations(s), h('h2', { class: 'after' }, 'Đổi mật khẩu'),
    form([field('Mật khẩu hiện tại', 'currentPassword', { type: 'password', autocomplete: 'current-password' }), newPassword('newPassword', 'Mật khẩu mới')], 'Đổi mật khẩu',
      async (v) => { session.set({ ...await api('POST', '/api/auth/change-password', v, { tries: 1 }), email: s.email }); toast('Đã đổi mật khẩu. Mọi thiết bị khác đã bị đăng xuất'); open(); }),
    (s.twoFactor || ['ADMIN', 'ORGANIZER'].includes(s.role)) && twoFactorPart(s));
}
/** Ban tổ chức mời người này làm việc cho họ. */
function invitations(s) {
  const box = h('div');
  const draw = async () => {
    const { invites } = await api('GET', '/api/auth/invites');
    put(box, ...invites.map((i) => h('div', { class: 'box after' }, h('p', {}, h('b', {}, i.organizer), i.role === 'GATE' ? ' mời bạn soát vé.' : ' mời bạn cùng quản lý sự kiện của họ.', ' Trả lời trước ', when(i.expiresAt), '.'),
      h('div', { class: 'row' }, button('Nhận lời', async () => { session.set({ ...await api('POST', `/api/auth/invites/${i.id}/accept`, undefined, { tries: 1 }), email: s.email }); toast(`Bạn đã làm việc cho ${i.organizer}`); open(); }, 'main'),
        button('Từ chối', async () => { await api('DELETE', `/api/auth/invites/${i.id}`); await draw(); })))));
  };
  draw().catch(() => {});   // không có thì thôi, trang vẫn dùng được
  return box;
}
function twoFactorPart(s) {
  return h('div', {}, h('h2', { class: 'after' }, 'Đăng nhập hai lớp'),
    h('p', {}, s.twoFactor ? 'Đang bật: mỗi lần đăng nhập cần thêm một mã từ điện thoại của bạn.' : 'Đang tắt. Bật lên thì người biết mật khẩu của bạn vẫn không vào được nếu không có điện thoại của bạn.'),
    h('p', {}, h('a', { class: 'button', href: '#/twofactor' }, s.twoFactor ? 'Đổi điện thoại hoặc lấy mã dự phòng mới' : 'Bật đăng nhập hai lớp')),
    s.twoFactor && s.role !== 'ADMIN' && h('details', {}, h('summary', {}, 'Tắt đăng nhập hai lớp'), form(secondCode(), 'Tắt', async (v) => {
      session.set({ ...await api('POST', '/api/auth/two-factor/turn-off', v, { tries: 1 }), email: s.email }); toast('Đã tắt đăng nhập hai lớp'); open(); })));
}
/** Ba bước: chứng minh là chủ tài khoản, quét mã, cất mã dự phòng. */
function twofactor(_, p) {
  const s = signedIn();
  if (!s) return null;
  const box = h('div', { class: 'band narrow' });
  put(box, h('h1', {}, 'Đăng nhập hai lớp'),
    s.role === 'ADMIN' && !s.twoFactor && h('p', {}, h('b', {}, 'Quản trị viên phải bật trước khi vào trang quản lý. ')),
    h('p', {}, 'Bạn cần một ứng dụng xác thực trên điện thoại, như Google Authenticator, Microsoft Authenticator, Aegis hay 1Password.'),
    s.twoFactor && h('p', {}, 'Điện thoại cũ và các mã dự phòng cũ sẽ thôi dùng được sau khi bạn làm xong.'),
    form([field('Mật khẩu của bạn', 'password', { type: 'password', autocomplete: 'current-password' }), s.twoFactor && secondCode('Mã 6 số ở điện thoại cũ, hoặc mã dự phòng')], 'Tiếp tục',
      async (v) => scan(await api('POST', '/api/auth/two-factor/setup', v, { tries: 1 }))));
  function scan(setup) {
    const url = URL.createObjectURL(new Blob([setup.qr], { type: 'image/svg+xml' }));   // CSP không cho chèn SVG thẳng vào trang
    p.close = () => URL.revokeObjectURL(url);
    put(box, h('h1', {}, 'Quét mã này'), h('p', {}, 'Mở ứng dụng xác thực, thêm tài khoản, rồi quét:'), h('img', { class: 'qr', src: url, alt: 'Mã QR để thêm tài khoản vào ứng dụng xác thực' }),
      h('p', { class: 'after' }, 'Không quét được thì gõ khoá này vào ứng dụng: ', h('b', { class: 'codes' }, setup.secret.match(/.{1,4}/g).join(' '))),
      form(field('Mã 6 số ứng dụng đang hiện', 'code', { inputMode: 'numeric', autocomplete: 'one-time-code', pattern: '\\s*[0-9]{3}\\s*[0-9]{3}\\s*' }), 'Bật đăng nhập hai lớp',
        async (v) => { const done = await api('POST', '/api/auth/two-factor/turn-on', v, { tries: 1 }); session.set({ ...done.session, email: s.email }); keep(done.recoveryCodes); }));
  }
  function keep(codes) {
    put(box, h('h1', {}, 'Cất các mã dự phòng'), h('p', {}, 'Đăng nhập hai lớp đã bật. Mất điện thoại thì mỗi mã dưới đây cho bạn đăng nhập một lần. Trang này là lần duy nhất chúng hiện ra: chép ra giấy, hoặc lưu vào nơi giữ mật khẩu.'),
      h('ul', { class: 'codes box' }, codes.map((c) => h('li', {}, c))), h('p', {}, button('Tôi đã cất các mã này', goBack, 'main')));
  }
  return box;
}

// ---------- sự kiện ----------
async function home() {
  const list = h('ul', { class: 'list' });
  const more = button('Xem thêm', () => load(more.dataset.after));
  async function load(after) {
    const p = await api('GET', `/api/events${after ? `?after=${after}` : ''}`);
    list.append(...p.items.map((e) => h('li', {}, h('a', { class: `stub ${e.status === 'CANCELLED' ? 'dead' : ''}`, href: `#/event/${e.id}` }, day(e.nextPerformanceAt),
      h('div', { class: 'what' }, h('b', {}, e.name), h('span', { class: 'muted' }, e.organizer || '')),
      h('div', { class: 'side' }, e.status === 'CANCELLED' ? h('span', { class: 'tag' }, 'Đã huỷ') : e.nextPerformanceAt ? 'Xem suất diễn' : 'Đã diễn xong')))));
    more.hidden = !p.nextCursor;
    more.dataset.after = p.nextCursor || '';
  }
  await load();
  return [hero('Sắp diễn', 'Chọn một sự kiện để xem suất diễn và ghế còn trống.'),
    band(list.children.length ? list : h('p', {}, 'Chưa có sự kiện nào đang bán.'), h('br'), more)];
}
async function event(id) {
  const e = await api('GET', `/api/events/${id}`);
  return [hero(e.name, e.organizer || ''), band(e.description && h('p', {}, e.description), h('h2', {}, 'Suất diễn'),
    h('ul', { class: 'list' }, e.performances.map((p) => h('li', {}, h('a', { class: `stub ${p.status === 'CANCELLED' ? 'dead' : ''}`, href: `#/show/${p.id}` }, day(p.startsAt),
      h('div', { class: 'what' }, h('b', {}, when(p.startsAt))), h('div', { class: 'side' }, p.status === 'CANCELLED' ? h('span', { class: 'tag' }, 'Đã huỷ') : 'Chọn vé'))))))];
}

const seen = new Map();   // tên, khu, ghế không đổi: hỏi một lần
function about(perfId) {
  if (!seen.has(perfId)) {
    const work = (async () => {
      const perf = await api('GET', `/api/performances/${perfId}`);
      const [ev, map] = await Promise.all([api('GET', `/api/events/${perf.eventId}`), api('GET', `/api/performances/${perfId}/seat-map`)]);
      const seats = new Map();
      for (const s of map.sections) for (const r of s.rows) for (const x of r.seats) seats.set(x.id, { zone: s.priceZoneId, label: `${s.name}, hàng ${r.label}, ghế ${x.number}` });
      const zones = new Map(perf.priceZones.map((z, i) => [z.id, { name: z.name, color: `z${i % 4}` }]));
      const place = (zoneId, seatId) => (seatId ? seats.get(seatId)?.label : null) || `Vé đứng, ${zones.get(zoneId)?.name || ''}`;
      return { perf, ev, map, seats, zones, place };
    })();
    work.catch(() => seen.delete(perfId));
    seen.set(perfId, work);
  }
  return seen.get(perfId);
}

async function show(id, p) {
  const [a, perf] = await Promise.all([about(id), api('GET', `/api/performances/${id}`)]);
  const gate = h('div'), body = h('div'), market = h('div');
  const cancelled = perf.status === 'CANCELLED' || a.ev.status === 'CANCELLED';
  const passKey = `pass-${id}`;
  let pass = JSON.parse(sessionStorage.getItem(passKey) || 'null');
  let prices = new Map(perf.priceZones.map((z) => [z.id, z]));
  const paint = [];   // những chỗ phải vẽ lại khi giá hay chỗ trống đổi
  const redraw = () => paint.forEach((f) => f());

  const phaseNow = () => perf.salePhases.find((s) => new Date(s.startsAt) <= now() && now() < new Date(s.endsAt));
  const phaseNext = () => perf.salePhases.filter((s) => new Date(s.startsAt) > now()).sort((x, y) => new Date(x.startsAt) - new Date(y.startsAt))[0];

  // ----- ai được vào -----
  async function drawGate() {
    if (cancelled) { put(gate, h('div', { class: 'band' }, h('h2', { class: 'err' }, 'Suất diễn đã bị huỷ'), h('p', {}, 'Tiền vé đã mua được hoàn tự động.'))); return; }
    const phase = phaseNow(), next = phaseNext();
    const parts = [];
    if (!phase && next) parts.push(band(h('h2', {}, 'Mở bán sau'), countdown(p, next.startsAt, () => { drawGate(); redraw(); }), h('p', { class: 'muted' }, when(next.startsAt)),
      button('Nhắc tôi qua email', async () => { if (!signedIn()) return; await api('PUT', `/api/sale-phases/${next.id}/reminder`); toast('Sẽ nhắc bạn trước giờ mở bán'); })));
    if (!phase && !next) parts.push(band(h('h2', {}, 'Suất này hiện không mở bán'), h('p', { class: 'muted' }, 'Bạn vẫn mua được vé do người khác bán lại, nếu có.')));
    const special = phase?.kind !== 'GENERAL' ? phase : null;
    if (special?.kind === 'PRESALE') parts.push(h('div', { class: 'band narrow' }, h('h2', {}, 'Đợt bán dành cho người có mã mời'), form(field('Mã mời', 'accessCode'), 'Dùng mã',
      async (v) => { if (!signedIn()) return; await api('POST', `/api/sale-phases/${special.id}/access`, v); toast('Đã nhận mã, bạn mua được vé rồi'); })));
    const fan = [phase, next].find((x) => x?.kind === 'VERIFIED_FAN');
    if (fan) parts.push(h('div', { class: 'band narrow' }, h('h2', {}, 'Đợt bán bốc thăm'), h('p', {}, 'Đăng ký trước, hệ thống bốc thăm, người trúng mới mua được.'),
      button('Đăng ký hoặc xem kết quả', async () => {
        if (!signedIn()) return;
        const r = await api('GET', `/api/sale-phases/${fan.id}/registration`).catch((e) => { if (e.status !== 404) throw e; return api('POST', `/api/sale-phases/${fan.id}/registration`); });
        toast({ PENDING: 'Đã đăng ký, chờ kết quả bốc thăm', WON: 'Bạn đã trúng quyền mua', LOST: 'Rất tiếc, lần này bạn không trúng' }[r.status]);
      })));
    const room = pass && new Date(pass.until) > now() ? null : await api('GET', `/api/performances/${id}/queue/progress`).catch((e) => { if (e.status === 404) return null; throw e; });
    if (room) parts.push(await drawQueue(new Date(room.opensAt) > now()));
    p.queued = Boolean(room);
    if (p.alive) put(gate, ...parts);
    redraw();
  }

  async function drawQueue() {
    const box = band(h('h2', {}, 'Phòng chờ'), h('p', {}, 'Suất này đông người. Vào hàng để tới lượt; vào trước giờ mở thì thứ tự được xếp ngẫu nhiên.'));
    const state = h('div', { 'aria-live': 'polite' });
    async function look(join) {
      const q = await api(join ? 'POST' : 'GET', `/api/performances/${id}/queue`);
      if (q.state === 'ADMITTED') {
        pass = { token: q.pass, until: q.passExpiresAt };
        sessionStorage.setItem(passKey, JSON.stringify(pass));
        toast('Tới lượt bạn rồi, chọn vé đi');
        await drawGate();
        return 0;
      }
      put(state, q.state === 'WAITING_FOR_OPEN' ? h('div', {}, h('p', {}, `Bạn đã ở trong phòng. Mở lúc ${when(q.opensAt)}.`))
        : h('div', {}, h('div', { class: 'clock' }, `${(q.ahead ?? 0).toLocaleString('vi-VN')} người`), h('p', {}, `đang đứng trước bạn, khoảng ${clock((q.etaSeconds || 0) * 1000)}. Cứ để trang này mở.`)));
      return q.pollAfterMs || 3000;
    }
    const start = (first) => every(p, first, () => look(false));
    if (session.get()) {
      const ms = await look(false).catch(() => null);   // đã ở trong hàng từ trước (tải lại trang)
      if (ms) { start(ms); box.append(state); return box; }
    }
    const join = button('Vào hàng', async () => { if (!signedIn()) return; const ms = await look(true); join.remove(); if (ms) start(ms); }, 'main');
    box.append(state, join);
    return box;
  }

  // ----- chọn vé -----
  const picked = new Set(), warned = new Set(), counts = new Map();
  let taken = new Set();
  let ga = new Map(perf.gaInventories.map((g) => [g.gaInventoryId, g]));
  const limit = () => phaseNow()?.perUserLimit || 0;
  const amount = () => picked.size || [...counts.values()].reduce((x, y) => x + y, 0);
  const total = () => [...picked].reduce((s, x) => s + prices.get(a.seats.get(x).zone).price, 0) + [...counts].reduce((s, [g, n]) => s + n * prices.get(ga.get(g).priceZoneId).price, 0);
  const sellable = () => Boolean(phaseNow()) && !cancelled && !p.queued;

  const summary = h('div'), holdButton = button('Giữ vé', takeThem, 'main');
  const bar = h('div', { class: 'bar' }, summary, h('div', { class: 'row' }, button('Bỏ chọn', () => { picked.clear(); counts.clear(); warned.clear(); redraw(); }), holdButton));
  paint.push(() => {
    bar.hidden = !amount();
    bar.style.display = amount() ? '' : 'none';
    put(summary, h('b', {}, money(total())), ` cho ${amount()} vé`);
    holdButton.textContent = sellable() ? 'Giữ vé' : 'Chưa mua được';
    holdButton.classList.toggle('main', sellable());
  });

  let key = newKey();   // một lần chọn, một khoá: mất mạng rồi bấm lại vẫn là yêu cầu cũ
  paint.push(() => { const choice = JSON.stringify([[...picked].sort(), [...counts]]); if (choice !== p.choice) { p.choice = choice; key = newKey(); } });
  async function newPhases() { perf.salePhases = (await api('GET', `/api/performances/${id}`)).salePhases; await drawGate(); }
  async function request(body) {
    if (!sellable() && !cancelled && !p.queued) await newPhases();   // đợt có thể vừa được kéo dài
    if (!sellable()) { toast(p.queued ? 'Vào hàng chờ trước đã' : 'Chưa tới giờ bán'); return; }
    if (!signedIn()) return;
    try {
      const held = await api('POST', `/api/performances/${id}/holds`, body, { key, headers: pass ? { 'X-Queue-Pass': pass.token } : {} });
      sessionStorage.setItem(`hold-${held.holdId}`, id);
      go(`#/hold/${held.holdId}`);
    } catch (e) {
      key = newKey();
      if (e.type === 'sale-not-open') await newPhases();   // đợt bán vừa bị dời hay đóng sớm
      if (e.type === 'queue-required') { pass = null; sessionStorage.removeItem(passKey); drawGate(); }
      if (e.type === 'seat-unavailable') for (const s of e.body.seatIds) { picked.delete(s); taken.add(s); }
      if (e.type === 'orphan-seat') { warned.clear(); e.body.seatIds.forEach((s) => warned.add(s)); }
      redraw();
      throw e;
    }
  }
  async function takeThem() {
    if (picked.size) return request({ seatIds: [...picked] });
    const [gaInventoryId, quantity] = [...counts].find(([, n]) => n > 0);
    return request({ gaInventoryId, quantity });
  }

  function drawChoices() {
    const zones = h('ul', { class: 'zones' });
    paint.push(() => put(zones, ...[...prices.values()].map((z) => h('li', {}, h('span', { class: `dot ${a.zones.get(z.id).color}` }), h('b', {}, z.name), ` ${money(z.price, z.currency)}`))));
    const parts = [h('h2', {}, 'Giá vé'), zones];
    for (const g of ga.values()) {
      const out = h('output', {}, '0'), left = h('span', { class: 'muted' });
      const change = (d) => () => {
        const n = Math.min(Math.max(0, (counts.get(g.gaInventoryId) || 0) + d), limit() || 1, ga.get(g.gaInventoryId).available);
        picked.clear(); counts.clear(); if (n) counts.set(g.gaInventoryId, n);   // mỗi lần giữ chỉ một loại vé
        redraw();
      };
      paint.push(() => { const v = ga.get(g.gaInventoryId); out.textContent = counts.get(g.gaInventoryId) || 0; left.textContent = v.available > 0 ? `còn ${v.available.toLocaleString('vi-VN')}` : 'hết vé'; });
      parts.push(h('div', { class: 'ga' }, h('div', {}, h('b', {}, `Vé đứng, ${a.zones.get(g.priceZoneId).name}`), h('br'), left),
        h('div', { class: 'step' }, h('button', { type: 'button', 'aria-label': 'Bớt một vé', onclick: change(-1) }, '−'), out, h('button', { type: 'button', 'aria-label': 'Thêm một vé', onclick: change(1) }, '+'))));
    }
    if (a.map.sections.length) parts.push(...drawSeats());
    put(body, band(...parts));
  }

  function drawSeats() {
    const sectionBox = h('div');
    let current = a.map.sections[0];
    const buttons = new Map();
    const pick = (seat) => () => {
      counts.clear(); warned.clear();
      if (!picked.delete(seat.id)) {
        if (limit() && picked.size >= limit()) { toast(`Mỗi người tối đa ${limit()} vé`); return; }
        picked.add(seat.id);
      }
      redraw();
    };
    function drawSection() {
      buttons.clear();
      const color = a.zones.get(current.priceZoneId).color;
      put(sectionBox, h('div', { class: 'stage' }, 'Sân khấu'), h('div', { class: 'seats' }, current.rows.map((r) => h('div', { class: 'seatrow' }, h('span', {}, r.label), r.seats.map((s, i) => {
        const b = h('button', { type: 'button', class: `seat ${color} ${i && r.seats[i - 1].number + 1 !== s.number ? 'gap' : ''}`, 'aria-label': `Hàng ${r.label} ghế ${s.number}`, onclick: pick(s) }, String(s.number));
        buttons.set(s.id, b);
        return b;
      }), h('span', {}, r.label)))));
    }
    drawSection();
    paint.push(() => { for (const [sid, b] of buttons) { b.disabled = taken.has(sid) && !picked.has(sid); b.setAttribute('aria-pressed', String(picked.has(sid))); b.classList.toggle('warn', warned.has(sid)); } });
    const tabs = a.map.sections.length > 1 && h('div', { class: 'row tabs' }, a.map.sections.map((s) => h('button', { type: 'button', onclick: () => { current = s; drawSection(); redraw(); } }, s.name)));
    if (tabs) paint.push(() => a.map.sections.forEach((s, i) => tabs.children[i].setAttribute('aria-pressed', String(s === current))));
    const qty = h('input', { type: 'number', id: 'best-qty', class: 'qty', 'aria-label': 'Số ghế liền nhau', min: '1', max: '20', value: '2' });
    const best = [...new Set(a.map.sections.map((s) => s.priceZoneId))].map((z) => button(`${a.zones.get(z).name}`, () => { key = newKey(); return request({ bestAvailable: { priceZoneId: z, quantity: Number(qty.value) } }); }));
    return [h('h2', {}, 'Chọn ghế'), h('div', { class: 'box' }, h('p', {}, h('b', {}, 'Để hệ thống chọn: '), 'nhập số ghế ngồi cạnh nhau rồi bấm khu muốn ngồi.'), h('div', { class: 'row' }, qty, best)), tabs, sectionBox];
  }

  // ----- vé bán lại -----
  async function drawMarket() {
    const rows = (await Promise.all([...prices.keys()].map((z) => api('GET', `/api/performances/${id}/resale?priceZoneId=${z}`)))).flatMap((r) => r.listings).slice(0, 30);
    put(market, ...(rows.length ? [band(h('h2', {}, 'Vé người khác bán lại'), h('p', { class: 'muted' }, 'Giá không bao giờ cao hơn số tiền người bán đã trả.'),
      rows.map((l) => h('div', { class: 'ga' }, h('span', {}, a.place(l.priceZoneId, l.seatId)), h('div', { class: 'row' }, h('b', {}, money(l.price, l.currency)), button('Mua vé này', async () => {
        if (!signedIn()) return;
        const o = await api('POST', `/api/resale/listings/${l.listingId}/orders`);
        sessionStorage.setItem(`hold-${o.orderId}`, id);
        go(`#/resale/${o.orderId}`);
      })))))] : []));
  }

  drawChoices();
  await drawGate();
  if (!cancelled) {
    drawMarket().catch(() => {});
    // Trình duyệt tự nối lại khi đứt, và nhận ảnh mới
    const live = new EventSource(`/api/performances/${id}/availability/stream`);
    p.close = () => live.close();
    const gone = () => { const lost = [...picked].filter((s) => taken.has(s)); lost.forEach((s) => picked.delete(s)); if (lost.length) toast('Ghế bạn đang chọn vừa có người lấy'); redraw(); };
    live.addEventListener('snapshot', (ev) => { const d = JSON.parse(ev.data); taken = new Set(d.unavailableSeatIds); d.ga?.forEach((g) => ga.set(g.gaInventoryId, g)); gone(); });
    live.addEventListener('change', (ev) => { const d = JSON.parse(ev.data); d.taken.forEach((s) => taken.add(s)); d.freed.forEach((s) => taken.delete(s)); d.ga?.forEach((g) => ga.set(g.gaInventoryId, g)); gone(); });
    every(p, 5000, async () => { prices = new Map((await api('GET', `/api/performances/${id}/prices`, undefined, { tries: 1 })).priceZones.map((z) => [z.id, z])); redraw(); });
  }
  redraw();
  return [hero(a.ev.name, when(perf.startsAt)), gate, body, market, bar];
}

// ---------- giữ vé → đơn → tiền ----------
function lines(rows, totalText) {
  return h('table', { class: 'lines' }, h('tbody', {}, rows.map(([l, r]) => h('tr', {}, h('td', {}, l), h('td', {}, r))), h('tr', {}, h('td', {}, 'Tổng'), h('td', {}, totalText))));
}
async function hold(id, p) {
  const held = await api('GET', `/api/holds/${id}`);
  const perfId = held.performanceId || sessionStorage.getItem(`hold-${id}`);
  if (held.status !== 'ACTIVE') return band(h('h1', {}, 'Vé không còn được giữ'), perfId && h('a', { class: 'button', href: `#/show/${perfId}` }, 'Chọn lại vé'));
  const a = perfId ? await about(perfId) : null;
  const key = newKey();
  const checkout = async (voucherCode) => {
    const o = await api('POST', `/api/holds/${id}/checkout`, voucherCode ? { voucherCode } : {}, { key: voucherCode ? newKey() : key });
    if (perfId) sessionStorage.setItem(`hold-${o.orderId}`, perfId);
    go(`#/order/${o.orderId}`);
  };
  return h('div', { class: 'band narrow' }, h('h1', {}, 'Vé đang được giữ cho bạn'), countdown(p, held.expiresAt, open), h('p', { class: 'muted' }, 'Hết giờ này mà chưa trả tiền thì vé được trả lại.'),
    a && h('p', {}, h('b', {}, a.ev.name), h('br'), when(a.perf.startsAt)),
    h('ul', {}, held.items.map((i) => h('li', {}, i.seatId ? a?.seats.get(i.seatId)?.label || `Ghế ${i.seatId}` : `${i.quantity} vé đứng`))),
    form(h('label', {}, 'Mã giảm giá (nếu có)', h('input', { name: 'voucherCode', id: 'f-voucher', autocomplete: 'off' })), 'Tới bước trả tiền', ({ voucherCode }) => checkout(voucherCode.trim())),
    h('p', {}, h('br'), button('Thôi, trả lại vé', async () => { await api('DELETE', `/api/holds/${id}`); go(perfId ? `#/show/${perfId}` : '#/'); })));
}

/** Cổng giả lập nằm trong chính app: hai nút này đóng vai trang của ngân hàng. */
function payBox(path, after, opened = () => {}) {
  const box = h('div');
  const start = button('Thanh toán', async () => {
    const pay = await api('POST', path);
    if (!pay.redirectUrl) return after();
    opened();
    const bank = (outcome) => async () => { await api('POST', `${new URL(pay.redirectUrl, location.href).pathname}?outcome=${outcome}`, undefined, { tries: 1 }); put(box, h('p', {}, 'Đang chờ ngân hàng báo kết quả…')); after(outcome); };
    put(box, h('div', { class: 'box' }, h('h2', {}, 'Cổng thanh toán giả lập'), h('p', {}, `Trả ${money(pay.amount, pay.currency)}? Không có tiền thật nào bị trừ.`),
      h('div', { class: 'row' }, button('Trả tiền', bank('SUCCESS'), 'main'), button('Báo hỏng', bank('FAIL')))));
  }, 'main');
  box.append(start);
  return box;
}

const orderText = { CONFIRMING: 'Đã nhận tiền, đang chốt vé…', PAID: 'Đã trả tiền, đang in vé…', PAYMENT_PROCESSING: 'Đang chờ kết quả thanh toán', EXPIRED: 'Đơn đã hết hạn, vé đã được trả lại',
  CANCELLED: 'Đơn đã huỷ', REFUNDED: 'Đơn đã được hoàn tiền' };
async function order(id, p) {
  const perfId = sessionStorage.getItem(`hold-${id}`);
  const a = perfId ? await about(perfId) : null;
  const box = h('div', { class: 'band narrow' });
  let drawn;
  let paying = null;   // 'BANK' khi đang mở cổng, rồi SUCCESS hoặc FAIL khi chờ kết quả
  async function draw() {
    const o = await api('GET', `/api/orders/${id}`);
    if (o.status === 'TICKET_ISSUED') { toast('Mua vé thành công'); go('#/tickets'); return 0; }
    const payable = ['RESERVED', 'PAYMENT_FAILED', 'PAYMENT_PROCESSING'].includes(o.status);
    const failed = o.status === 'PAYMENT_FAILED';
    if (!payable || (paying === 'FAIL' && failed)) paying = null;
    const look = payable ? `pay ${failed}` : o.status;
    if (!paying && look !== drawn) {   // đang đứng ở cổng thanh toán thì đừng vẽ đè lên
      drawn = look;
      put(box, h('h1', {}, payable ? 'Thanh toán' : orderText[o.status] || o.status), payable && countdown(p, o.expiresAt, () => {}),
        failed && h('p', { class: 'err' }, 'Lần trả vừa rồi không thành công. Vé vẫn được giữ, bạn trả lại được.'),
        a && h('p', {}, h('b', {}, a.ev.name), h('br'), when(a.perf.startsAt)),
        lines([...o.items.map((i) => [i.seatId ? a?.seats.get(i.seatId)?.label || `Ghế ${i.seatId}` : `${i.quantity} vé đứng`, money(i.unitPrice * i.quantity, o.currency)]),
          ...(o.discountAmount ? [['Giảm giá', `−${money(o.discountAmount, o.currency)}`]] : [])], money(o.totalAmount, o.currency)),
        payable ? h('div', {}, payBox(`/api/orders/${id}/payments`, (outcome) => { paying = outcome; drawn = null; }, () => { paying = 'BANK'; }), h('p', {}, h('br'), button('Huỷ đơn', async () => { await api('POST', `/api/orders/${id}/cancel`); await draw(); })))
          : ['EXPIRED', 'CANCELLED', 'REFUNDED'].includes(o.status) && h('a', { class: 'button', href: perfId ? `#/show/${perfId}` : '#/' }, 'Chọn vé khác'));
    }
    return ['EXPIRED', 'CANCELLED', 'REFUNDED'].includes(o.status) ? 0 : 1000;
  }
  if (await draw()) every(p, 1000, draw);
  return box;
}
async function resale(id, p) {
  const box = h('div', { class: 'band narrow' });
  const perfId = sessionStorage.getItem(`hold-${id}`);
  let drawn;
  async function draw() {
    const o = await api('GET', `/api/resale/orders/${id}`);
    if (o.status === 'PAID') { toast('Vé đã là của bạn'); go(`#/ticket/${o.ticketId}`); return 0; }
    const open = ['RESERVED', 'PAYING'].includes(o.status);
    if (open !== drawn) {
      drawn = open;
      put(box, h('h1', {}, open ? 'Mua vé bán lại' : 'Đơn đã đóng'), open && countdown(p, o.expiresAt, () => {}), lines([], money(o.price, o.currency)),
        open ? h('div', {}, payBox(`/api/resale/orders/${id}/payments`, (outcome) => { if (outcome === 'FAIL') { drawn = null; toast('Trả tiền không thành công, thử lại nhé'); } }), h('p', {}, h('br'), button('Thôi không mua', async () => { await api('POST', `/api/resale/orders/${id}/cancel`); await draw(); })))
          : h('a', { class: 'button', href: perfId ? `#/show/${perfId}` : '#/' }, 'Xem vé khác'));
    }
    return open ? 1000 : 0;
  }
  if (await draw()) every(p, 1000, draw);
  return box;
}

// ---------- vé của tôi ----------
const ticketText = { ISSUED: 'Dùng được', CHECKED_IN: 'Đã vào cửa', VOID: 'Không còn hiệu lực' };
async function tickets() {
  if (!signedIn()) return null;
  const [mine, moves, listings] = await Promise.all([api('GET', '/api/tickets/mine'), api('GET', '/api/transfers'), api('GET', '/api/resale/listings/mine')]);
  const waiting = moves.transfers.filter((t) => t.status === 'PENDING');
  const row = async (t) => {
    const a = await about(t.performanceId);
    const extra = listings.listings.some((l) => l.ticketId === t.id && ['ACTIVE', 'RESERVED'].includes(l.status)) ? 'Đang bán' : waiting.some((w) => w.ticketId === t.id) ? 'Đang mời' : ticketText[t.status];
    return h('li', {}, h('a', { class: `stub ${t.status === 'ISSUED' ? '' : 'dead'}`, href: `#/ticket/${t.id}` }, day(a.perf.startsAt), h('div', { class: 'what' }, h('b', {}, a.ev.name), a.place(t.priceZoneId, t.seatId)),
      h('div', { class: 'side' }, h('span', { class: 'tag quiet' }, extra))));
  };
  const invite = async (t) => {
    const a = await about(t.performanceId);
    const answer = (path, text) => async () => { await api('POST', `/api/transfers/${t.id}/${path}`); toast(text); open(); };
    return h('div', { class: 'box' }, h('h2', {}, `${t.other || 'Một người'} tặng bạn một vé`), h('p', {}, `${a.ev.name}, ${when(a.perf.startsAt)}`),
      h('div', { class: 'row' }, button('Nhận vé', answer('accept', 'Vé đã là của bạn'), 'main'), button('Từ chối', answer('decline', 'Đã từ chối'))));
  };
  return [hero('Vé của tôi'), band(await Promise.all(waiting.filter((t) => t.incoming).map(invite)),
    mine.tickets.length ? h('ul', { class: 'list' }, await Promise.all(mine.tickets.map(row))) : h('p', {}, 'Bạn chưa có vé nào. ', h('a', { href: '#/' }, 'Xem sự kiện đang bán')))];
}
async function ticket(id, p) {
  if (!signedIn()) return null;
  const [t, mine, moves, listings] = await Promise.all([api('GET', `/api/tickets/${id}`), api('GET', '/api/tickets/mine'), api('GET', '/api/transfers'), api('GET', '/api/resale/listings/mine')]);
  const a = await about(t.performanceId);
  const own = mine.tickets.find((x) => x.id === id);
  const usable = t.status === 'ISSUED';
  const offer = moves.transfers.find((x) => x.ticketId === id && !x.incoming && x.status === 'PENDING');
  const listing = listings.listings.find((l) => l.ticketId === id && ['ACTIVE', 'RESERVED'].includes(l.status));
  const window = usable && !own?.gifted ? await api('GET', `/api/performances/${t.performanceId}/refund-window`).catch(() => null) : null;
  let image = null;
  if (usable) {   // thẻ img không gửi được token
    const url = URL.createObjectURL(await api('GET', `/api/tickets/${id}/qr.svg`, undefined, { blob: true }));
    p.close = () => URL.revokeObjectURL(url);
    image = h('img', { class: 'qr', src: url, alt: 'Mã QR để vào cửa' });
  }
  const done = (text) => { toast(text); go('#/tickets'); };
  return [hero(a.ev.name, when(a.perf.startsAt)), h('div', { class: 'band narrow' }, h('p', {}, h('b', {}, a.place(t.priceZoneId, t.seatId)), ' ', h('span', { class: 'tag quiet' }, ticketText[t.status] || 'Đã đổi chủ')),
    image && h('div', { class: 'box' }, image, h('p', { class: 'muted' }, 'Đưa mã này ở cổng. Đừng gửi ảnh cho ai: mỗi mã chỉ vào được một lần.')),
    own?.gifted && h('p', { class: 'muted' }, 'Đây là vé bạn được tặng: dùng để vào cửa, hoặc tặng ngược lại cho người đã mua.'),
    usable && (offer ? h('div', { class: 'box' }, h('p', {}, `Đang chờ ${offer.other || 'người nhận'} nhận vé. Tới lúc đó vé vẫn là của bạn.`), button('Rút lại lời mời', async () => { await api('DELETE', `/api/transfers/${offer.id}`); open(); }))
      : h('details', {}, h('summary', {}, own?.gifted ? 'Trả lại cho người tặng' : 'Tặng cho người khác'), h('p', { class: 'muted' }, 'Người nhận cần có tài khoản đã xác minh, và phải đồng ý nhận.'),
        form(field('Email người nhận', 'email', { type: 'email' }), 'Gửi lời mời', async (v) => { await api('POST', `/api/tickets/${id}/transfer`, v); done('Đã gửi lời mời'); }))),
    usable && !own?.gifted && (listing ? h('div', { class: 'box' }, h('p', {}, `Đang bán lại với giá ${money(listing.price, listing.currency)}.`), listing.status === 'ACTIVE' ? button('Ngừng bán', async () => { await api('DELETE', `/api/resale/listings/${listing.listingId}`); open(); }) : h('p', {}, 'Đang có người mua.'))
      : h('details', {}, h('summary', {}, 'Bán lại'), h('p', { class: 'muted' }, 'Giá không được cao hơn số tiền bạn đã trả. Tiền về sau buổi diễn, trừ 5% phí.'),
        form(field('Giá bán (đồng)', 'price', { type: 'number', min: '1' }), 'Đăng bán', async ({ price }) => {
          try { await api('POST', `/api/tickets/${id}/resale`, { price: Number(price) }); done('Đã đăng bán'); } catch (e) { if (e.body?.maxPrice) e.message = `Giá cao nhất được phép là ${money(e.body.maxPrice)}`; throw e; }
        }))),
    window && new Date(window.closesAt) > now() && h('details', {}, h('summary', {}, 'Trả vé lấy lại tiền'), h('p', {}, `Phí ${window.feePercent}%, nhận tới ${when(window.closesAt)}. Không lấy lại vé được.`),
      button('Trả vé này', async () => { const r = await api('POST', `/api/tickets/${id}/refund`); done(`Đã nhận vé, đang hoàn ${money(r.amount, r.currency)}`); })))];
}

start({ '': home, event, show, hold, order, resale, tickets, ticket, login, forgot, verify, account, twofactor }, (s) => [h('a', { href: '#/' }, 'Sự kiện'), h('a', { href: '#/tickets' }, 'Vé của tôi'),
  ['ADMIN', 'ORGANIZER'].includes(s?.role) && h('a', { href: '/admin.html' }, 'Quản lý'), s?.role === 'GATE' && h('a', { href: '/gate.html' }, 'Soát vé'),
  s ? h('a', { href: '#/account' }, 'Tài khoản') : h('a', { href: '#/login' }, 'Đăng nhập')]);
