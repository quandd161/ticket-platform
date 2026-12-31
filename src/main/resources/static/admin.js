// Trang quản lý, cho admin và ban tổ chức. Ai được làm gì do server quyết định (403 admin-only, not-your-event); trang này chỉ giấu bớt thứ không dùng được.
import { api, now, session } from '/api.js';
import { band, button, day, detour, every, field, form, go, h, hero, money, put, signedIn, start, toast, when } from '/ui.js';

// ---------- ô nhập ----------
/** Nhiều form trên một trang: id của ô có tên form đứng trước để không trùng nhau. */
const fields = (of) => ({
  text: (label, name, props) => field(label, name, { id: `${of}-${name}`, autocomplete: 'off', ...props }),
  number: (label, name, props) => field(label, name, { id: `${of}-${name}`, type: 'number', min: '1', ...props }),
  time: (label, name, at, props) => field(label, name, { id: `${of}-${name}`, type: 'datetime-local', value: at ? local(at) : '', ...props }),
  choice: (label, name, options, props = {}) => h('label', {}, label, h('select', { name, id: `${of}-${name}`, ...props }, options.map(([value, text]) => h('option', { value }, text)))),
});
const local = (t) => { const d = new Date(t); return new Date(d - d.getTimezoneOffset() * 60e3).toISOString().slice(0, 16); };
const instant = (v) => (v ? new Date(v).toISOString() : null);
const same = (typed, was) => (typed === local(was) ? was : instant(typed));   // ô nhập chỉ có tới phút: không đụng vào thì giữ nguyên cả giây
const number = (v) => (v === '' || v == null ? null : Number(v));
/** Người của một ban tổ chức: chỉ quản lý sự kiện của ban mình. Ở chế độ dev server không kiểm tra quyền, nên hỏi "có bị giới hạn không" chứ không hỏi "có phải admin không". */
const limited = () => session.get()?.role === 'ORGANIZER';
const organizerChoice = (f, label, organizers, none, props) => f.choice(label, 'organizerId', [['', none], ...organizers.map((o) => [String(o.id), o.name])], props);
const count = (n) => n.toLocaleString('vi-VN');
const later = (days) => { const d = new Date(now() + days * 864e5); d.setMinutes(0, 0, 0); return d; };
const grid = (...c) => h('div', { class: 'grid' }, ...c);
const adding = (label, ...c) => h('details', {}, h('summary', {}, label), ...c);
const table = (heads, rows) => h('div', { class: 'scroll' }, h('table', { class: 'data' }, h('thead', {}, h('tr', {}, heads.map((x) => h('th', {}, x)))),
  h('tbody', {}, rows.map((r) => h('tr', {}, r.map((x) => h('td', {}, x)))))));

/** Một phần của trang tự nạp và tự báo lỗi: một service chết thì các phần khác vẫn dùng được. */
function part(title, draw) {
  const box = h('div');
  const load = async () => {
    try { put(box, ...[await draw(load)].flat()); } catch (e) { if (e.status === undefined) console.error(e); put(box, h('p', { class: 'err' }, e.message), button('Thử lại', load)); detour(e); }
  };
  load();
  return Object.assign(band(h('h2', {}, title), box), { reload: load });
}

// ---------- sự kiện ----------
async function home() {
  const f = fields('event');
  const list = h('ul', { class: 'list' });
  const more = button('Xem thêm', () => load(more.dataset.after));
  let status = 'PUBLISHED';
  async function load(after) {
    const p = await api('GET', `/api/admin/events?status=${status}${after ? `&after=${after}` : ''}`);
    if (!after) put(list);
    list.append(...p.items.map((e) => h('li', {}, h('a', { class: 'stub', href: `#/event/${e.id}` }, day(e.nextPerformanceAt), h('div', { class: 'what' }, h('b', {}, e.name), h('span', { class: 'muted' }, e.organizer || '')), h('div', { class: 'side' }, 'Quản lý')))));
    if (!list.children.length) put(list, h('li', { class: 'muted' }, 'Chưa có sự kiện nào ở đây.'));
    more.hidden = !p.nextCursor;
    more.dataset.after = p.nextCursor || '';
  }
  const tabs = h('div', { class: 'row tabs' }, [['PUBLISHED', 'Đang bán'], ['CANCELLED', 'Đã huỷ']].map(([s, label]) => {
    const b = button(label, async () => { status = s; [...tabs.children].forEach((x) => x.setAttribute('aria-pressed', String(x === b))); await load(); });
    b.setAttribute('aria-pressed', String(s === status));
    return b;
  }));
  const [{ venues }, { organizers }] = await Promise.all([api('GET', '/api/admin/venues'), limited() ? { organizers: [] } : api('GET', '/api/admin/organizers'), load()]);
  const byName = h('div'), drawName = (id) => put(byName, !id && f.text('Tên đơn vị tổ chức (người mua sẽ đọc)', 'organizer'));
  drawName('');
  return [hero('Sự kiện', ...(limited() ? [`Của ${session.get().organizer}.`] : []), 'Tạo sự kiện, thêm suất diễn, rồi mở đợt bán.'),
    band(!venues.length && h('div', { class: 'box' }, 'Bước đầu tiên: ', h('a', { href: '#/venues' }, 'tạo một địa điểm'), ', suất diễn nào cũng cần có.'),
      adding('Tạo sự kiện mới', form([grid(f.text('Tên', 'name'), f.text('Giới thiệu', 'description', { required: false })),
        !limited() && organizers.length > 0 && organizerChoice(f, 'Ban tổ chức quản lý', organizers, 'Chưa giao cho ai', { onchange: (e) => drawName(e.target.value) }), !limited() && byName], 'Tạo sự kiện',
        async (v) => { const e = await api('POST', '/api/admin/events', { ...v, organizerId: number(v.organizerId) }, { tries: 1 }); go(`#/event/${e.id}`); }))),
    band(tabs, list, h('br'), more)];
}

async function event(id) {
  const [e, { venues }, { organizers }] = await Promise.all([api('GET', `/api/events/${id}`), api('GET', '/api/admin/venues'), limited() ? { organizers: [] } : api('GET', '/api/admin/organizers')]);
  const f = fields('owner');
  const owner = organizerChoice(f, 'Ban tổ chức quản lý', organizers, 'Chưa giao cho ai, chỉ quản trị viên');
  owner.querySelector('select').value = String(e.organizerId ?? '');
  const names = new Map(venues.map((v) => [v.id, `${v.name}, ${v.city}`]));
  return [hero(e.name, e.organizer || ''),
    band(h('h2', {}, 'Suất diễn'), e.performances.length ? h('ul', { class: 'list' }, e.performances.map((p) => h('li', {}, h('a', { class: `stub ${p.status === 'CANCELLED' ? 'dead' : ''}`, href: `#/show/${p.id}` }, day(p.startsAt),
      h('div', { class: 'what' }, h('b', {}, when(p.startsAt)), names.get(p.venueId) || ''), h('div', { class: 'side' }, p.status === 'CANCELLED' ? h('span', { class: 'tag' }, 'Đã huỷ') : 'Quản lý')))))
      : h('p', {}, 'Chưa có suất nào, nên người mua chưa thấy gì để chọn.')),
    e.status !== 'CANCELLED' && band(h('h2', {}, 'Thêm suất diễn'), venues.length ? newShow(id, venues) : h('p', {}, h('a', { href: '#/venues' }, 'Tạo địa điểm'), ' trước đã.')),
    organizers.length > 0 && band(h('h2', {}, 'Ai quản lý sự kiện này'), h('p', { class: 'muted' }, 'Người của ban được chọn làm được mọi việc với sự kiện, kể cả huỷ suất và hoàn tiền. Ban cũ mất quyền ngay. Người mua đọc thấy tên ban mới.'),
      form(owner, 'Giao sự kiện', async (v) => { await api('PUT', `/api/admin/events/${id}/organizer`, { organizerId: number(v.organizerId) }); toast('Đã đổi người quản lý'); go(location.hash); }))].filter(Boolean);
}

function newShow(eventId, venues) {
  const f = fields('show');
  const rows = h('div');
  const byId = new Map(venues.map((v) => [String(v.id), v]));
  const draw = (id) => put(rows, byId.get(id).sections.map((s) => h('div', { class: 'grid' }, h('p', {}, h('b', {}, s.name), h('br'), `${count(s.capacity)} ${s.kind === 'GA' ? 'vé đứng' : 'ghế'}`),
    f.text('Hạng vé', `zone-${s.code}`, { value: s.name }), f.number('Giá (đồng)', `price-${s.code}`, { min: '0', required: false, placeholder: 'để trống là không bán' }))));
  const venue = f.choice('Địa điểm', 'venueId', venues.map((v) => [v.id, `${v.name}, ${v.city}`]), { onchange: (ev) => draw(ev.target.value) });
  draw(String(venues[0].id));
  return form([grid(venue, f.time('Giờ diễn', 'startsAt')), h('p', { class: 'muted' }, 'Các khu cùng tên hạng vé thì bán chung một giá.'), rows], 'Tạo suất diễn', async (v) => {
    const zones = new Map();
    for (const s of byId.get(v.venueId).sections) {
      const price = number(v[`price-${s.code}`]), name = v[`zone-${s.code}`].trim();
      if (price == null) continue;
      const z = zones.get(name);
      if (z && z.price !== price) { toast(`Hạng "${name}" đang có hai giá khác nhau`); return; }
      if (z) z.sectionCodes.push(s.code); else zones.set(name, { code: `Z${zones.size + 1}`, name, price, sectionCodes: [s.code] });
    }
    if (!zones.size) { toast('Nhập giá cho ít nhất một khu'); return; }
    const p = await api('POST', '/api/admin/performances', { eventId: Number(eventId), venueId: Number(v.venueId), startsAt: instant(v.startsAt), priceZones: [...zones.values()] }, { tries: 1 });
    toast('Đã tạo suất diễn. Giờ mở đợt bán cho nó');
    go(`#/show/${p.id}`);
  });
}

// ---------- một suất diễn ----------
const phaseName = { GENERAL: 'Bán rộng rãi', PRESALE: 'Có mã mời', VERIFIED_FAN: 'Bốc thăm' };
async function show(id, page) {
  const perf = await api('GET', `/api/performances/${id}`);
  const [ev, map] = await Promise.all([api('GET', `/api/events/${perf.eventId}`), api('GET', `/api/performances/${id}/seat-map`)]);
  const gone = perf.status === 'CANCELLED';
  const root = `/api/admin/performances/${id}`;
  if (limited()) await api('GET', `${root}/changes`);   // của ban khác thì báo một lần cho cả trang
  const zoneName = new Map(perf.priceZones.map((z) => [z.id, z.name]));
  return [hero(ev.name, when(perf.startsAt), `Suất số ${id}`, gone && 'Suất này đã bị huỷ'),
    band(h('div', { class: 'row' }, h('a', { class: 'button', href: `/#/show/${id}` }, 'Xem như người mua'), h('a', { class: 'button', href: `#/event/${perf.eventId}` }, 'Các suất khác'))),
    part('Tình hình', (load) => numbers(load)),
    !gone && part('Đợt bán', (load) => phases(load)),
    !gone && part('Phòng chờ', (load) => room(load)),
    !gone && part('Giá', (load) => prices(load)),
    !gone && part('Nhận lại vé', (load) => refunds(load)),
    part('Bán lại', () => resale()),
    part('Soát vé', () => gate()),
    part('Dời hoặc huỷ', (load) => changes(load))];

  async function numbers(load) {
    const [stock, gateReport] = await Promise.all([api('GET', `/api/performances/${id}/availability`), api('GET', `${root}/gate-report`)]);
    const taken = new Set(stock.unavailableSeatIds), zones = new Map();
    const add = (zone, total, left) => { const z = zones.get(zone) || { total: 0, left: 0 }; z.total += total; z.left += left; zones.set(zone, z); };
    for (const s of map.sections) { const seats = s.rows.flatMap((r) => r.seats); add(s.priceZoneId, seats.length, seats.filter((x) => !taken.has(x.id)).length); }
    for (const g of stock.ga) add(g.priceZoneId, g.total, g.available);
    const verdict = h('p', { 'aria-live': 'polite' });
    return [table(['Hạng vé', 'Tổng', 'Còn trống', 'Đã giữ hoặc bán'], [...zones].map(([z, n]) => [zoneName.get(z), count(n.total), count(n.left), count(n.total - n.left)])),
      h('p', {}, `Đã phát ${count(gateReport.issued)} vé, ${count(gateReport.checkedIn)} người đã vào cửa${gateReport.revoked ? `, ${count(gateReport.revoked)} vé bị thu hồi` : ''}.`),
      h('div', { class: 'row' }, button('Làm mới', load), button('Kiểm tra sổ sách', async () => {
        const r = await api('GET', `/api/admin/invariants/${id}`);
        const wrong = Object.entries(r).filter(([k, v]) => typeof v === 'number' && v && k !== 'performanceId');
        put(verdict, r.ok ? 'Vé, đơn và tiền khớp nhau.' : h('span', { class: 'err' }, `Có chỗ chưa khớp${wrong.length ? ` (${wrong.map(([k, v]) => `${k}: ${v}`).join(', ')})` : ''}. Đang có người mua thì có thể lệch vài giây, kiểm tra lại lúc yên.`));
      })), verdict];
  }

  async function phases(load) {
    const { salePhases } = await api('GET', `/api/performances/${id}`);
    const f = fields('phase');
    const state = (p) => (new Date(p.endsAt) <= now() ? 'Đã đóng' : new Date(p.startsAt) <= now() ? 'Đang mở' : 'Chưa tới giờ');
    const extra = h('div');
    // 10 giây: server không cho đổi sát giờ mở hơn thế
    const waiting = await Promise.all(salePhases.filter((p) => new Date(p.startsAt) - now() > 10e3).map(async (p) => [p, p.kind === 'VERIFIED_FAN' ? await api('GET', `/api/sale-phases/${p.id}/lottery`) : null]));
    const kind = f.choice('Ai được mua', 'kind', Object.entries(phaseName), { onchange: (e) => drawExtra(e.target.value) });
    const drawExtra = (k) => put(extra, k === 'PRESALE' && grid(f.text('Mã mời', 'accessCode')),
      k === 'VERIFIED_FAN' && grid(f.time('Hạn đăng ký', 'registrationEndsAt'), f.number('Số người trúng', 'winnerCount')));
    return [salePhases.length ? table(['Đợt', 'Từ', 'Tới', 'Mỗi người', ''], salePhases.map((p) => [phaseName[p.kind], when(p.startsAt), when(p.endsAt), `${p.perUserLimit} vé`, state(p)])) : h('p', {}, 'Chưa có đợt bán nào nên chưa ai mua được vé.'),
      salePhases.filter((p) => new Date(p.startsAt) <= now() && now() < new Date(p.endsAt)).map((p) => endPhase(p, load)),
      waiting.map(([p, lottery]) => editPhase(p, lottery, load)),
      adding('Thêm đợt bán', h('p', { class: 'muted' }, 'Các đợt không được chồng giờ nhau. Sửa hay xoá được cho tới khi đợt mở; mở rồi thì chỉ đổi được giờ đóng.'),
        form([grid(kind, f.time('Mở bán', 'startsAt', later(1 / 24)), f.time('Đóng bán', 'endsAt', new Date(perf.startsAt) - 36e5), f.number('Số vé mỗi người', 'perUserLimit', { value: '4' })), extra], 'Tạo đợt bán', async (v) => {
          await api('POST', `${root}/sale-phases`, { kind: v.kind, startsAt: instant(v.startsAt), endsAt: instant(v.endsAt), perUserLimit: Number(v.perUserLimit), accessCode: v.accessCode,
            registrationEndsAt: instant(v.registrationEndsAt), winnerCount: number(v.winnerCount) }, { tries: 1 });
          toast('Đã tạo đợt bán'); await load();
        }))];
  }

  /** Đợt đang mở chỉ đổi được giờ đóng. */
  function endPhase(p, load) {
    const f = fields(`phase-${p.id}`);
    const endAt = async (endsAt, done) => {
      await api('PUT', `${root}/sale-phases/${p.id}`, { startsAt: p.startsAt, endsAt, perUserLimit: p.perUserLimit }); toast(done); await load();
    };
    return adding(`Kéo dài hoặc kết thúc sớm đợt ${phaseName[p.kind].toLowerCase()} đang mở`,
      h('p', { class: 'muted' }, 'Ai đang giữ vé vẫn trả tiền được sau giờ đóng. Phòng chờ không tự tắt theo đợt bán.'),
      form(grid(f.time('Đóng bán', 'endsAt', p.endsAt)), 'Lưu giờ đóng', async (v) => {
        const at = same(v.endsAt, p.endsAt);
        if (new Date(at) <= now()) { toast('Giờ này đã qua. Muốn dừng bán ngay thì dùng nút Kết thúc ngay'); return; }
        await endAt(at, 'Đã đổi giờ đóng bán');
      }),
      form(h('label', { class: 'check' }, h('input', { type: 'checkbox', name: 'sure', id: `phase-${p.id}-sure`, required: true }), 'Tôi muốn dừng bán ngay, đợt đã đóng thì không mở lại được'), 'Kết thúc ngay',
        () => endAt(p.startsAt, 'Đã đóng đợt bán')));   // giờ đã qua: server lấy giờ của chính nó, đồng hồ máy này lệch cũng không sao
  }

  function editPhase(p, lottery, load) {
    const f = fields(`phase-${p.id}`), path = `${root}/sale-phases/${p.id}`;
    return adding(`Sửa hoặc xoá đợt ${phaseName[p.kind].toLowerCase()}, mở ${when(p.startsAt)}`,
      h('p', { class: 'muted' }, 'Ai đã đặt nhắc sẽ được nhắc theo giờ mới. Phòng chờ có giờ mở riêng, nhớ sửa cho khớp.'),
      form(grid(f.time('Mở bán', 'startsAt', p.startsAt), f.time('Đóng bán', 'endsAt', p.endsAt), f.number('Số vé mỗi người', 'perUserLimit', { value: String(p.perUserLimit) }),
        p.kind === 'PRESALE' && f.text('Mã mời mới', 'accessCode', { required: false, placeholder: 'để trống là giữ mã cũ' }),
        lottery && !lottery.drawnAt && [f.time('Hạn đăng ký', 'registrationEndsAt', lottery.registrationEndsAt), f.number('Số người trúng', 'winnerCount', { value: String(lottery.winnerCount) })]),
      'Lưu đợt bán', async (v) => {
        await api('PUT', path, { startsAt: same(v.startsAt, p.startsAt), endsAt: same(v.endsAt, p.endsAt), perUserLimit: Number(v.perUserLimit), accessCode: v.accessCode || null,
          registrationEndsAt: v.registrationEndsAt ? same(v.registrationEndsAt, lottery.registrationEndsAt) : null, winnerCount: number(v.winnerCount) });
        toast('Đã lưu đợt bán'); await load();
      }),
      lottery?.registrations ? h('p', { class: 'muted' }, `Đã có ${count(lottery.registrations)} người đăng ký bốc thăm nên không xoá được.`)
        : button('Xoá đợt bán này', async () => { await api('DELETE', path); toast('Đã xoá đợt bán'); await load(); }));
  }

  async function room(load) {
    const r = await api('GET', `${root}/waiting-room`).catch((e) => { if (e.status === 404) return null; throw e; });
    const f = fields('room');
    return [h('p', {}, r ? `Đang bật. Mở lúc ${when(r.opensAt)}, mỗi giây cho vào ${count(r.admitPerSecond)} người, tối đa ${count(r.maxActive)} người chọn vé cùng lúc.`
      : 'Đang tắt: ai cũng vào thẳng trang chọn vé. Suất đông người thì nên bật, và đặt giờ mở trùng giờ mở bán.'),
      adding(r ? 'Sửa phòng chờ' : 'Bật phòng chờ', form(grid(f.time('Giờ mở', 'opensAt', r?.opensAt || later(1 / 24)), f.number('Số người vào mỗi giây', 'admitPerSecond', { value: r?.admitPerSecond ?? 50 }),
        f.number('Số người chọn vé cùng lúc', 'maxActive', { value: r?.maxActive ?? 2000 }), f.number('Mỗi lượt được bao nhiêu phút', 'minutes', { value: r ? Math.max(1, Math.round(r.passTtlSeconds / 60)) : 10 })), 'Lưu', async (v) => {
        await api('PUT', `${root}/waiting-room`, { opensAt: instant(v.opensAt), admitPerSecond: Number(v.admitPerSecond), maxActive: Number(v.maxActive), passTtlSeconds: Number(v.minutes) * 60 });
        toast('Đã lưu phòng chờ'); await load();
      })), r && button('Tắt phòng chờ', async () => { await api('DELETE', `${root}/waiting-room`); toast('Đã tắt phòng chờ'); await load(); })];
  }

  async function prices(load) {
    const [{ priceZones }, { rules, changes: history }] = await Promise.all([api('GET', `/api/performances/${id}/prices`), api('GET', `${root}/pricing`)]);
    return [priceZones.map((z) => {
      const f = fields(`zone-${z.id}`), rule = rules.find((r) => r.priceZoneId === z.id);
      return h('div', { class: 'box' }, h('p', {}, h('b', {}, z.name), ` ${money(z.price, z.currency)}`, z.price !== z.basePrice && h('span', { class: 'muted' }, ` (giá gốc ${money(z.basePrice, z.currency)})`)),
        rule && h('p', {}, `Giá động: ${money(rule.minPrice)} tới ${money(rule.maxPrice)}, nhắm bán hết trước ${when(rule.sellOutBy)}.`),
        adding('Đổi giá', form(f.number('Giá mới (đồng)', 'price', { min: '0', value: z.price }), 'Đổi giá', async (v) => {
          const r = await api('PUT', `/api/admin/price-zones/${z.id}/price`, { price: Number(v.price) });
          toast(r.effectiveAt ? 'Giá mới có hiệu lực sau 2 giây' : 'Giá vốn đã như vậy');
          setTimeout(load, 2500);
        })),
        adding(rule ? 'Sửa giá động' : 'Bật giá động', h('p', { class: 'muted' }, 'Bán nhanh hơn dự tính thì giá tăng, chậm hơn thì giảm, luôn nằm trong khoảng này.'),
          form(grid(f.number('Giá thấp nhất', 'minPrice', { value: rule?.minPrice ?? '' }), f.number('Giá cao nhất', 'maxPrice', { value: rule?.maxPrice ?? '' }), f.time('Muốn bán hết trước', 'sellOutBy', rule?.sellOutBy || new Date(perf.startsAt) - 864e5),
            f.number('Mỗi lần đổi nhiều nhất (%)', 'maxStepPercent', { value: rule?.maxStepPercent ?? 10, max: '50' }), f.number('Đổi giá mỗi (giây)', 'intervalSeconds', { value: rule?.intervalSeconds ?? 60 })), 'Lưu', async (v) => {
            await api('PUT', `/api/admin/price-zones/${z.id}/pricing-rule`, { minPrice: Number(v.minPrice), maxPrice: Number(v.maxPrice), sellOutBy: instant(v.sellOutBy), maxStepPercent: Number(v.maxStepPercent), intervalSeconds: Number(v.intervalSeconds) });
            toast('Đã lưu giá động'); await load();
          }), rule && button('Tắt giá động', async () => { await api('DELETE', `/api/admin/price-zones/${z.id}/pricing-rule`); toast('Giá đứng yên từ giờ'); await load(); })));
    }), history.length > 0 && adding(`${count(history.length)} lần đổi giá`, table(['Lúc', 'Hạng vé', 'Giá', 'Lý do'], history.slice(0, 50).map((c) => [when(c.effectiveAt), zoneName.get(c.priceZoneId), money(c.price), c.reason])))];
  }

  async function refunds(load) {
    const w = await api('GET', `/api/performances/${id}/refund-window`).catch((e) => { if (e.status === 404) return null; throw e; });
    const f = fields('refund');
    return [h('p', {}, !w ? 'Đang không nhận lại vé.' : new Date(w.closesAt) > now() ? `Người mua trả được vé tới ${when(w.closesAt)}, phí ${w.feePercent}%.` : 'Đã hết hạn trả vé.'),
      adding(w ? 'Sửa' : 'Cho trả vé', form(grid(f.time('Nhận tới', 'closesAt', w?.closesAt || new Date(perf.startsAt) - 2 * 864e5), f.number('Phí (%)', 'feePercent', { min: '0', max: '100', value: w?.feePercent ?? 10 })), 'Lưu', async (v) => {
        await api('PUT', `${root}/refund-window`, { closesAt: instant(v.closesAt), feePercent: Number(v.feePercent) }); toast('Đã lưu'); await load();
      }))];
  }

  async function resale() {
    const r = await api('GET', `${root}/resale-report`);
    return [h('p', {}, `${count(r.active)} vé đang rao, ${count(r.reserved)} vé đang có người trả tiền, ${count(r.sold)} vé đã bán lại, tổng ${money(r.soldAmount)}.`),
      r.withheldPayouts.length > 0 && [h('p', { class: 'err' }, 'Các khoản đang bị giữ: mã cũ của người bán đã được dùng ở cổng. Xem lại rồi mới trả tiền.'),
        table(['Đơn', 'Người bán', 'Số tiền', ''], r.withheldPayouts.map((p) => [p.orderId, String(p.sellerId), money(p.amount, p.currency), limited() ? 'Chờ quản trị viên duyệt' : button('Cho trả tiền', async () => {
          await api('POST', `/api/admin/resale/payouts/${p.orderId}/approve`); toast('Sẽ chuyển ở lượt trả tiền tới'); go(location.hash);
        })]))]];
  }

  async function gate() {
    const r = await api('GET', `${root}/gate-report`), f = fields('revoke');
    return [h('p', {}, h('a', { class: 'button', href: `/gate.html#/scan/${id}` }, 'Mở trang soát vé'), ' Dùng trên điện thoại. Người soát vé đăng nhập bằng tài khoản riêng, thêm ở trang Nhân sự.'),
      r.incidents.length ? table(['Lúc quét', 'Máy', 'Chuyện gì', 'Vé'], r.incidents.slice(0, 100).map((i) => [when(i.scannedAt), i.device, i.reason === 'ALREADY_USED' ? 'Cho vào lúc mất mạng, vé đã dùng rồi' : 'Cho vào lúc mất mạng, vé đã huỷ hoặc đổi chủ', i.ticketId || ''])) : h('p', {}, 'Không có lượt quét nào bất thường.'),
      adding('Thu hồi một vé', h('p', { class: 'muted' }, 'Mã QR của vé chết ngay, không lấy lại được. Tiền không tự hoàn.'),
        form(f.text('Mã vé', 'ticketId', { pattern: '\\s*[0-9a-fA-F\\-]{36}\\s*' }), 'Thu hồi vé', async (v) => { await api('POST', `/api/admin/tickets/${v.ticketId.trim()}/revoke`); toast('Đã thu hồi vé'); }))];
  }

  async function changes(load) {
    const { changes: made } = await api('GET', `${root}/changes`);
    const move = fields('move'), cancel = fields('cancel');
    if (made.some((c) => !c.doneAt)) every(page, 3000, async () => { await load(); return 0; });
    const status = (await api('GET', `/api/performances/${id}`)).status;
    if (status === 'CANCELLED' && !gone) { go(location.hash); return []; }   // các phần khác không còn dùng được nữa
    return [made.length > 0 && table(['Lúc', 'Việc', 'Lý do', ''], made.map((c) => [when(c.createdAt), c.kind === 'CANCELLED' ? 'Huỷ' : `Dời sang ${when(c.newStartsAt)}`, c.reason, c.doneAt ? 'Đã xong' : 'Đang báo tin và hoàn tiền, mất ít nhất 2 phút'])),
      !gone && adding('Dời sang giờ khác', h('p', { class: 'muted' }, 'Mọi người có vé nhận thư báo. Tới hạn trả vé, ai không đi được thì lấy lại đủ tiền.'),
        form(grid(move.time('Giờ diễn mới', 'startsAt', perf.startsAt), move.time('Cho trả vé tới', 'refundUntil', later(7)), move.text('Lý do (người có vé sẽ đọc)', 'reason')), 'Dời suất diễn', async (v) => {
          await api('POST', `${root}/reschedule`, { startsAt: instant(v.startsAt), refundUntil: instant(v.refundUntil), reason: v.reason }, { tries: 1 }); toast('Đã dời, đang gửi thư'); go(location.hash);
        })),
      !gone && adding('Huỷ suất diễn', h('p', { class: 'err' }, 'Dừng bán ngay, mọi vé hết hiệu lực và mọi người được hoàn đủ tiền. Không lấy lại được.'),
        form([cancel.text('Lý do (người có vé sẽ đọc)', 'reason'), h('label', { class: 'check' }, h('input', { type: 'checkbox', name: 'sure', id: 'cancel-sure', required: true }), 'Tôi chắc chắn muốn huỷ')], 'Huỷ suất diễn', async (v) => {
          await api('POST', `${root}/cancel`, { reason: v.reason }, { tries: 1 }); toast('Đã huỷ, đang hoàn tiền'); go(location.hash);
        }))];
  }
}

// ---------- địa điểm ----------
async function venues() {
  const { venues: all } = await api('GET', '/api/admin/venues');
  const f = fields('venue');
  const sections = h('div');
  let next = 0;
  function addSection() {
    const n = next++;
    const size = h('div', { class: 'grid' });
    const draw = (k) => put(size, k === 'GA' ? f.number('Sức chứa', `capacity-${n}`) : [f.number('Số hàng', `rows-${n}`), f.number('Ghế mỗi hàng', `seats-${n}`)]);
    draw('SEATED');
    const row = h('div', { class: 'box', 'data-n': String(n) }, grid(f.text('Tên khu', `name-${n}`), f.choice('Loại', `kind-${n}`, [['SEATED', 'Có ghế'], ['GA', 'Vé đứng']], { onchange: (e) => draw(e.target.value) })), size,
      sections.children.length > 0 && button('Bỏ khu này', () => row.remove()));
    sections.append(row);
  }
  addSection();
  return [hero('Địa điểm', 'Sơ đồ khu và ghế, dùng lại được cho nhiều suất diễn.'),
    band(h('h2', {}, 'Tạo địa điểm'), form([grid(f.text('Tên', 'name'), f.text('Thành phố', 'city')), sections, h('p', {}, button('Thêm khu', addSection))], 'Tạo địa điểm', async (v) => {
      await api('POST', '/api/admin/venues', { name: v.name, city: v.city, sections: [...sections.children].map((row, i) => { const n = row.dataset.n; return { code: `S${i + 1}`, name: v[`name-${n}`], kind: v[`kind-${n}`],
        capacity: number(v[`capacity-${n}`]), rows: number(v[`rows-${n}`]), seatsPerRow: number(v[`seats-${n}`]) }; }) }, { tries: 1 });
      toast('Đã tạo địa điểm'); go(location.hash);
    })),
    band(h('h2', {}, 'Đã có'), all.length ? table(['Tên', 'Thành phố', 'Các khu'], all.map((v) => [v.name, v.city, v.sections.map((s) => `${s.name} (${count(s.capacity)} ${s.kind === 'GA' ? 'vé đứng' : 'ghế'})`).join(', ')])) : h('p', {}, 'Chưa có địa điểm nào.'))];
}

// ---------- mã giảm giá ----------
function vouchers() {
  const f = fields('voucher'), g = fields('find'), found = h('div', { 'aria-live': 'polite' });
  const card = (v) => put(found, h('div', { class: 'box' }, h('p', {}, h('b', {}, v.code), ` giảm ${v.percentOff ? `${v.percentOff}%` : money(v.amountOff)}${v.maxDiscount ? `, tối đa ${money(v.maxDiscount)}` : ''}${v.minOrderAmount ? `, đơn từ ${money(v.minOrderAmount)}` : ''}`),
    h('p', {}, `Còn ${count(v.remaining)} trong ${count(v.total)} lượt. Dùng từ ${when(v.startsAt)} tới ${when(v.endsAt)}${v.performanceId ? `, chỉ cho suất ${v.performanceId}` : ''}.`)));
  return [hero('Mã giảm giá'), band(h('h2', {}, 'Tạo mã'), form(grid(f.text('Mã', 'code', { pattern: '[A-Za-z0-9\\-]{4,40}', title: '4 tới 40 chữ, số hoặc dấu gạch ngang' }), f.choice('Giảm theo', 'by', [['percentOff', 'Phần trăm'], ['amountOff', 'Số tiền (đồng)']]),
    f.number('Giảm bao nhiêu', 'value'), f.number('Giảm tối đa (đồng)', 'maxDiscount', { required: false }), f.number('Cho đơn từ (đồng)', 'minOrderAmount', { min: '0', required: false }), f.number('Số lượt', 'total', { value: '100' }),
    f.time('Từ', 'startsAt', new Date(now())), f.time('Tới', 'endsAt', later(30)), f.number('Chỉ cho suất số', 'performanceId', limited() ? {} : { required: false, placeholder: 'để trống là mọi suất' })), 'Tạo mã', async (v) => {
    card(await api('POST', '/api/admin/vouchers', { code: v.code, [v.by]: Number(v.value), maxDiscount: number(v.maxDiscount), minOrderAmount: number(v.minOrderAmount), total: Number(v.total), startsAt: instant(v.startsAt), endsAt: instant(v.endsAt),
      performanceId: number(v.performanceId) }, { tries: 1 }));
    toast('Đã tạo mã');
  })), band(h('h2', {}, 'Xem một mã'), form(g.text('Mã', 'code'), 'Xem', async (v) => card(await api('GET', `/api/admin/vouchers/${encodeURIComponent(v.code.trim())}`))), h('br'), found)];
}

// ---------- đối soát tiền ----------
const issueText = { UNKNOWN: 'Cổng đã thu, sổ mình không có', MISSING_AT_GATEWAY: 'Sổ ghi đã thu, cổng không có', AMOUNT_MISMATCH: 'Hai bên khác số tiền', REFUND_NOT_DONE: 'Chưa hoàn được cho khách',
  REFUNDED_BUT_KEPT: 'Cổng đã hoàn nhưng khách vẫn giữ vé', SENT_BUT_WITHHELD: 'Đã chuyển khoản đang bị giữ', APPLY: 'Tiền đã về, đang ghi nhận' };
function money_() {
  const f = fields('check');
  const issues = part('Khoản đang lệch', async (load) => {
    const { issues: open } = await api('GET', '/api/admin/payment-issues');
    if (!open.length) return h('p', {}, 'Sổ của mình khớp với cổng thanh toán.');
    const chosen = new Set();
    return [h('p', { class: 'muted' }, 'Hoàn tiền là chuyển tiền thật cho khách. Chỉ chọn khoản đã kiểm tra.'), table(['', 'Chuyện gì', 'Mình ghi', 'Cổng ghi', 'Thấy lúc', 'Mã giao dịch'], open.map((i) => [
      i.kind === 'UNKNOWN' && i.direction === 'IN' ? h('input', { type: 'checkbox', 'aria-label': `Chọn ${i.reference}`, onchange: (e) => (e.target.checked ? chosen.add(i.reference) : chosen.delete(i.reference)) }) : '',
      issueText[i.kind] || i.kind, i.ourAmount == null ? '' : money(i.ourAmount, i.currency), i.gatewayAmount == null ? '' : money(i.gatewayAmount, i.currency), when(i.foundAt), i.reference])),
    button('Hoàn các khoản đã chọn', async () => {
      if (!chosen.size) { toast('Chưa chọn khoản nào'); return; }
      const r = await api('POST', '/api/admin/payment-issues/refund', { references: [...chosen] }, { tries: 1 });
      toast(`Đã hoàn ${r.refunded.length} khoản${r.failed.length ? `, ${r.failed.length} khoản không được: ${r.failed[0].reason}` : ''}`); await load();
    })];
  });
  const runs = part('Các lần đối chiếu', async (load) => {
    const { runs: all } = await api('GET', '/api/admin/statement-checks');
    return [all.length ? table(['Khoảng', 'Kết quả', 'Giao dịch', 'Đã thu', 'Đã hoàn', 'Lệch'], all.map((r) => [`${when(r.from)} tới ${when(r.to)}`, { DONE: 'Xong', RUNNING: 'Đang chạy', FAILED: 'Hỏng' }[r.status] || r.status, count(r.transactions), money(r.collected), money(r.refunded), count(r.issues)])) : h('p', {}, 'Chưa đối chiếu lần nào. Hệ thống tự chạy định kỳ.'),
      adding('Đối chiếu ngay', form(grid(f.time('Từ', 'from', now() - 864e5), f.time('Tới', 'to', now() + 6e4)), 'Đối chiếu', async (v) => {
        const r = await api('POST', '/api/admin/statement-checks', { from: instant(v.from), to: instant(v.to) }, { tries: 1 }); toast(`Đã so ${count(r.transactions)} giao dịch, ${r.issues ? `${count(r.issues)} khoản lệch` : 'khớp hết'}`); await load();
      }))];
  });
  return [hero('Đối soát tiền', 'So sổ của mình với sao kê của cổng thanh toán.'), issues, runs];
}

// ---------- tài khoản ----------
const roles = { USER: 'Người mua', GATE: 'Soát vé', ORGANIZER: 'Ban tổ chức', ADMIN: 'Quản trị viên' };
async function users() {
  const f = fields('user'), g = fields('org'), box = h('div', { 'aria-live': 'polite' });
  let organizers = [];
  const list = part('Các ban tổ chức', async (load) => {
    ({ organizers } = await api('GET', '/api/admin/organizers'));
    return [organizers.length ? table(['Tên', 'Người'], organizers.map((o) => [h('a', { href: `#/staff/${o.id}` }, o.name), o.members.map((m) => `${m.email} (${roles[m.role].toLowerCase()})`).join(', ') || 'chưa có ai'])) : h('p', {}, 'Chưa có ban nào. Tạo một ban, rồi giao sự kiện và thêm người cho họ.'),
      adding('Thêm ban tổ chức', form(g.text('Tên (người mua sẽ đọc)', 'name', { maxlength: '200' }), 'Thêm', async (v) => { await api('POST', '/api/admin/organizers', v, { tries: 1 }); toast('Đã thêm ban tổ chức'); await load(); }))];
  });
  const card = (u) => put(box, h('div', { class: 'box' }, h('p', {}, h('b', {}, u.email), h('br'), `${roles[u.role] || u.role}${u.organizer ? ` của ${u.organizer}` : ''}, ${u.emailVerified ? 'đã' : 'chưa'} xác minh email, ${u.twoFactor ? 'đã' : 'chưa'} bật đăng nhập hai lớp, tạo ${when(u.createdAt)}`), u.locked && h('p', { class: 'err' }, 'Đang bị khoá: không đăng nhập được.'),
    u.id === session.get()?.userId ? h('p', { class: 'muted' }, 'Đây là tài khoản của bạn, nhờ người khác đổi giúp.')
      : [roleForm(u), h('div', { class: 'row after' }, u.locked ? button('Mở khoá', async () => { card(await api('DELETE', `/api/admin/users/${u.id}/lock`)); toast('Đã mở khoá'); }) : button('Khoá tài khoản', async () => { card(await api('PUT', `/api/admin/users/${u.id}/lock`)); toast('Đã khoá, mọi thiết bị của người này bị đăng xuất'); }),
        u.twoFactor && button('Gỡ đăng nhập hai lớp', async () => { card(await api('DELETE', `/api/admin/users/${u.id}/two-factor`)); toast('Đã gỡ. Người này đăng nhập lại chỉ bằng mật khẩu, nên hãy chắc chắn đúng là họ nhờ bạn'); }))]));
  function roleForm(u) {
    const where = h('div'), r = fields('role');
    const draw = (role) => {
      const pick = role === 'ORGANIZER' ? r.choice('Của ban nào', 'organizerId', organizers.map((o) => [String(o.id), o.name]), { required: true })
        : role === 'GATE' && organizerChoice(r, 'Soát vé cho', organizers, 'Mọi sự kiện');
      if (pick && u.organizerId) pick.querySelector('select').value = String(u.organizerId);
      put(where, pick, role === 'ORGANIZER' && !organizers.length && h('p', { class: 'err' }, 'Chưa có ban tổ chức nào, thêm ở phần dưới trước đã.'));
    };
    const role = r.choice('Quyền', 'role', Object.entries(roles), { onchange: (e) => draw(e.target.value) });
    role.querySelector('select').value = u.role;
    draw(u.role);
    return form([grid(role, where)], 'Lưu quyền', async (v) => {
      card(await api('PUT', `/api/admin/users/${u.id}/role`, { role: v.role, organizerId: number(v.organizerId) })); toast('Đã đổi quyền, người này phải đăng nhập lại'); await list.reload();
    });
  }
  return [hero('Tài khoản', 'Cấp quyền cho ban tổ chức và người soát vé, khoá tài khoản gian lận.'),
    h('div', { class: 'band narrow' }, form(f.text('Email', 'email', { type: 'email' }), 'Tìm', async (v) => card(await api('GET', `/api/admin/users?email=${encodeURIComponent(v.email.trim())}`))), h('br'), box), list];
}

// ---------- nhân sự của một ban ----------
const jobs = { ORGANIZER: 'Quản lý sự kiện', GATE: 'Soát vé' };
async function staff(id) {
  const root = `/api/admin/organizers/${id}`;
  const { name } = await api('GET', `${root}/staff`);
  const f = fields('invite'), g = fields('scanner'), key = h('div', { 'aria-live': 'polite' });
  const people = part('Người', async (load) => {
    const { members, invites } = await api('GET', `${root}/staff`);
    const drop = (path, done) => async () => { await api('DELETE', `${root}/${path}`); toast(done); await load(); };
    return [members.length ? table(['Email', 'Việc', 'Hai lớp', ''], members.map((m) => [m.email, `${jobs[m.role]}${m.locked ? ', đang bị khoá' : ''}`, m.twoFactor ? 'Đã bật' : 'Chưa bật',
      m.userId === session.get()?.userId ? 'Bạn' : button('Gỡ', drop(`staff/${m.userId}`, `Đã gỡ ${m.email}. Máy quét người này từng tạo vẫn chạy, xem lại danh sách bên dưới`))])) : h('p', {}, 'Chưa có ai.'),
    invites.length > 0 && [h('h3', {}, 'Đang chờ trả lời'), table(['Email', 'Việc', 'Hết hạn', ''], invites.map((i) => [i.email, jobs[i.role], when(i.expiresAt), button('Rút lại', drop(`invites/${i.id}`, 'Đã rút lời mời'))]))],
    adding('Mời thêm người', h('p', {}, 'Người quản lý sự kiện làm được mọi việc như bạn, kể cả huỷ suất diễn và mời thêm người. Người soát vé chỉ quét được vé.'),
      form([grid(f.text('Email', 'email', { type: 'email' }), f.choice('Việc', 'role', Object.entries(jobs).reverse()))], 'Gửi lời mời', async (v) => {
        await api('POST', `${root}/invites`, v); toast('Đã mời. Người này đăng nhập bằng đúng email đó rồi nhận lời ở trang Tài khoản; chưa có tài khoản thì đăng ký trước'); await load(); }))].flat();
  });
  const machines = part('Máy quét', async (load) => {
    const { scanners } = await api('GET', `${root}/staff`);
    return [scanners.length ? table(['Tên', 'Tên đăng nhập', ''], scanners.map((x) => [x.name, x.login, button('Tắt', async () => { await api('DELETE', `${root}/staff/${x.userId}`); put(key); toast(`Đã tắt ${x.name}, không bật lại được. Cần thì thêm máy mới`); await load(); })])) : h('p', {}, 'Chưa có máy nào.'), key,
      adding('Thêm máy quét', h('p', {}, 'Mỗi máy một tài khoản riêng, chỉ quét được vé của ban này. Mất máy nào thì tắt máy đó. Trên máy đó, mở ', h('b', {}, `${location.host}/gate.html`), ' rồi đăng nhập bằng tên và khoá sắp hiện ra.'),
        form(g.text('Tên máy', 'name', { maxlength: '100', placeholder: 'Cổng A' }), 'Thêm máy', async (v) => { const s = await api('POST', `${root}/scanners`, v, { tries: 1 });
          put(key, h('div', { class: 'box' }, h('p', {}, h('b', {}, s.name), ' đăng nhập bằng:'), h('p', { class: 'codes' }, s.login, h('br'), h('b', {}, s.password)), h('p', {}, 'Khoá chỉ hiện lần này. Nhập vào máy rồi hãy rời trang.'))); await load(); }))];
  });
  return [hero('Nhân sự', `Ai và máy nào làm việc cho ${name}.`), people, machines];
}

const guarded = (page) => (id, p) => (signedIn() ? page(id, p) : null);
start(Object.fromEntries(Object.entries({ '': home, event, show, venues, vouchers, money: money_, users, staff }).map(([name, page]) => [name, guarded(page)])),
  () => [['#/', 'Sự kiện'], ['#/venues', 'Địa điểm'], ['#/vouchers', 'Mã giảm giá'], ...(limited() ? (session.get().organizerId ? [[`#/staff/${session.get().organizerId}`, 'Nhân sự']] : []) : [['#/money', 'Đối soát'], ['#/users', 'Tài khoản']]), ['/#/', 'Trang bán vé']].map(([href, label]) => h('a', { href }, label)));
