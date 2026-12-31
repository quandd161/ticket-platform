// Phần quyết định của trang soát vé (ADR-0018, 0034): đọc vé, kiểm tra chữ ký, hỏi server, và khi mất mạng thì tự quyết rồi báo về sau.
import { api, newKey } from '/api.js';

const ASK = 2500;             // chờ server lâu hơn thế này thì tự quyết: người ta đang đứng chờ
const BATCH = 100;

// ---------- cất trong máy ----------
let opened;
const database = () => opened ??= new Promise((done, failed) => {
  const r = indexedDB.open('gate', 1);
  r.onupgradeneeded = () => {
    r.result.createObjectStore('kept');                                    // tên suất, khoá công khai, tên ghế...
    r.result.createObjectStore('used', { keyPath: ['perf', 'ticket'] });   // vé máy này biết là đã vào
    r.result.createObjectStore('pending', { keyPath: 'scanId' });          // đã cho vào lúc mất mạng, chưa báo về
  };
  r.onsuccess = () => done(r.result);
  r.onerror = () => failed(r.error);
});
/** Chạy {@code work} trong một transaction. Xong nghĩa là đã ghi xuống đĩa: điện thoại tắt ngay sau đó cũng không mất. */
async function store(names, mode, work) {
  const tx = (await database()).transaction(names, mode, { durability: 'strict' });
  return new Promise((done, failed) => {
    const r = work(...[names].flat().map((n) => tx.objectStore(n)));
    tx.oncomplete = () => done(r?.result);
    tx.onabort = tx.onerror = () => failed(tx.error || new Error('Không ghi được vào máy'));
  });
}
export const kept = (key) => store('kept', 'readonly', (s) => s.get(key));
export const keep = (key, value) => store('kept', 'readwrite', (s) => s.put(value, key));
const ofShow = (id) => IDBKeyRange.bound([id], [id, []]);

/** Bỏ dữ liệu của những suất không còn soát nữa. Lượt chưa báo về thì không bao giờ bỏ. */
export async function forgetExcept(ids) {
  const old = (await store('kept', 'readonly', (s) => s.getAllKeys())).filter((k) => k.includes(':') && !ids.includes(Number(k.split(':')[1])));
  if (old.length) await store(['kept', 'used'], 'readwrite', (k, used) => old.forEach((key) => { k.delete(key); used.delete(ofShow(Number(key.split(':')[1]))); }));
}
export const unsent = () => store('pending', 'readonly', (s) => s.count());

// ---------- đọc vé ----------
const bytes = (base64) => Uint8Array.from(atob(base64), (c) => c.charCodeAt(0));
const uuid = (hex) => hex.replace(/^(.{8})(.{4})(.{4})(.{4})(.{12})$/, '$1-$2-$3-$4-$5');

/** Cùng cách xếp byte với TicketSigner. @return null nếu mã này không phải vé */
export function read(qr) {
  if (!/^[\w-]{146}$/.test(qr)) return null;
  const all = bytes(`${qr.replaceAll('-', '+').replaceAll('_', '/')}==`);
  if (all[0] !== 1) return null;
  const hex = [...all].map((b) => b.toString(16).padStart(2, '0')).join('');
  const long = (at) => Number(new DataView(all.buffer).getBigInt64(at));
  return { qr, all, keyId: hex.slice(2, 10), ticketId: uuid(hex.slice(10, 42)), performanceId: long(21), priceZoneId: long(29), seatId: long(37) || null };
}

const sameKeys = (a, b) => JSON.stringify(a?.keys) === JSON.stringify(b?.keys);

/** Không tới được server, hoặc server không làm nổi. Lỗi khác là câu trả lời thật và phải nghe theo. */
export const unreachable = (e) => e.status === 0 || e.status === 429 || e.status >= 500;

/** Một máy đứng ở cổng của một suất diễn. */
export class Gate {
  #perf; #device; #changed;
  #keys = new Map();       // rỗng = không kiểm tra được chữ ký
  #dead = new Set();
  #lists = null;           // bản đã tải gần nhất: khoá công khai, vé đã chết, mốc để lần sau chỉ hỏi phần mới
  #used = new Map();       // vé đã vào, ở máy này hoặc ở cổng khác
  #undecided = new Map();  // vé đã hỏi mà chưa biết kết quả: hỏi lại phải cùng scanId, vì lượt trước có thể đã được tính
  #working = false;
  saved = true;            // cất được dữ liệu trong máy
  online = null;
  listsAt = null;          // biết chuyện ở các cổng khác tới lúc nào
  pending = 0;
  late = [];               // vé đã cho vào lúc mất mạng mà server nói là không nên
  stopped = null;          // lỗi khiến máy này không được soát nữa: hết phiên, mất quyền

  constructor(perf, changed) {
    this.#perf = perf;
    this.#changed = changed;
  }
  get device() { return this.#device; }
  /** Soát được khi mất mạng. */
  get ready() { return this.saved && this.#keys.size > 0; }
  get admitted() { return [...this.#used.values()].filter((u) => u.mine).length; }

  /** Đọc lại những gì máy này đã có, để mở được trang khi mất mạng. */
  async load() {
    try {
      this.#device = await kept('device');
      const lists = await kept(`lists:${this.#perf}`);
      if (lists) await this.#take(lists);
      for (const u of await store('used', 'readonly', (s) => s.getAll(ofShow(this.#perf)))) this.#used.set(u.ticket, u);
      this.late = await kept(`late:${this.#perf}`) || [];
      this.pending = await unsent();
    } catch (e) {
      console.error(e);
      this.saved = false;
    }
  }
  async name(device) {
    this.#device = device;
    if (this.saved) await keep('device', device);
  }

  async #take(lists) {
    if (!sameKeys(lists, this.#lists)) {
      const keys = new Map();
      try {
        for (const k of lists.keys) keys.set(k.keyId, await crypto.subtle.importKey('spki', bytes(k.publicKey), 'Ed25519', false, ['verify']));
      } catch { /* trình duyệt cũ không có Ed25519, hoặc trang không mở bằng HTTPS: chỉ soát được khi có mạng */ }
      this.#keys = keys;
    }
    this.#dead = new Set(lists.revokedTicketIds);
    this.#lists = lists;
    this.listsAt = lists.asOf;
  }

  async #genuine(t) {
    const key = this.#keys.get(t.keyId);
    return key && crypto.subtle.verify('Ed25519', key, t.all.subarray(45), t.all.subarray(0, 45));   // undefined = không biết
  }

  async scan(qr) {
    if (this.stopped) throw this.stopped;   // máy đã bị tắt thì không được tự quyết như lúc mất mạng
    const t = read(qr.trim());
    if (!t) return { result: 'NOT_A_TICKET' };
    const genuine = await this.#genuine(t);
    if (genuine === false) return { result: 'INVALID_QR' };
    // Những điều này không bao giờ đổi lại, nên biết rồi thì không cần hỏi server. Chưa chắc là vé thật thì chưa tin gì ghi trên đó.
    if (genuine) {
      if (t.performanceId !== this.#perf) return { ...t, result: 'WRONG_PERFORMANCE' };
      if (this.#dead.has(t.ticketId)) return { ...t, result: 'REVOKED' };
      // Đang chờ kết quả của chính vé này thì "đã vào" có thể là lượt của máy này, phải hỏi lại
      if (this.#used.has(t.ticketId) && !this.#undecided.has(t.ticketId)) return this.#alreadyUsed(t);
    }
    const scan = { scanId: this.#undecided.get(t.ticketId) || uuid(newKey()), qr: t.qr, scannedAt: new Date().toISOString() };
    if (this.online !== false || !this.ready) {
      this.#undecided.set(t.ticketId, scan.scanId);
      try {
        const [r] = await this.#send(this.#perf, this.#device, [scan], false, ASK);
        this.#undecided.delete(t.ticketId);
        this.#online(true);
        if (r.result === 'ACCEPTED') await this.#remember(t, { at: scan.scannedAt, by: this.#device, mine: true });
        if (r.result === 'ALREADY_USED') await this.#remember(t, { at: r.usedAt, by: r.usedBy });
        return { ...t, ...r };
      } catch (e) {
        if (!unreachable(e)) { this.#stop(e); throw e; }
        this.#online(false);
      }
    }
    if (!genuine || !this.ready) return { ...t, result: 'CANNOT_CHECK' };
    // Trong lúc chờ server có thể đã biết thêm: cổng khác vừa cho vé này vào
    if (this.#dead.has(t.ticketId)) return { ...t, result: 'REVOKED' };
    if (this.#used.has(t.ticketId) && this.#used.get(t.ticketId).by !== this.#device) return this.#alreadyUsed(t);
    // Ghi xuống đĩa trước, cho vào sau: lượt này là bằng chứng duy nhất vé đã dùng. Không ghi được thì ném lỗi và chưa cho vào.
    const use = { perf: this.#perf, ticket: t.ticketId, at: scan.scannedAt, by: this.#device, mine: true };
    await store(['pending', 'used'], 'readwrite', (pending, used) => { pending.put({ ...scan, perf: this.#perf, device: this.#device }); used.put(use); });
    this.#undecided.delete(t.ticketId);
    this.#used.set(t.ticketId, use);
    this.pending++;
    this.#changed();
    return { ...t, result: 'ACCEPTED', offline: true };
  }

  #alreadyUsed(t) {
    const { at, by, mine } = this.#used.get(t.ticketId);
    return { ...t, result: 'ALREADY_USED', usedAt: at, usedBy: by, mine };
  }
  async #remember(t, use) {
    const row = { perf: this.#perf, ticket: t.ticketId, ...use };
    this.#used.set(t.ticketId, row);
    if (this.saved) await store('used', 'readwrite', (s) => s.put(row)).catch(console.error);   // server đã biết, nên không ghi được cũng không sao
  }

  async #send(perf, device, scans, admitted, timeout) {
    const body = { performanceId: perf, device, scans: scans.map(({ scanId, qr, scannedAt }) => ({ scanId, qr, scannedAt, admitted })) };
    return (await api('POST', '/api/gate/check-ins', body, { tries: 1, timeout })).results;
  }

  /** Gọi định kỳ: báo về các lượt còn nợ, hỏi các cổng khác có gì mới, và nhận ra lúc mất mạng hay có mạng lại. */
  async contact() {
    if (this.#working) return;
    this.#working = true;
    try {
      if (this.saved) await this.#sync();
      await this.#refresh();
      this.stopped = null;
      this.#online(true);
    } catch (e) {
      if (e.status === undefined) console.error(e);
      else if (unreachable(e)) this.#online(false);
      else this.#stop(e);
    } finally {
      this.#working = false;
    }
  }
  /** Lần đầu tải tất cả, sau đó chỉ phần mới. Vé cũ có thể được gửi lại, nên gộp vào chứ không cộng. */
  async #refresh() {
    const since = this.#lists?.cursor;
    const { used, ...lists } = await api('GET', `/api/gate/performances/${this.#perf}/bundle${since ? `?since=${since}` : ''}`, undefined, { tries: 1, timeout: since ? 10_000 : 30_000 });
    const before = this.#lists;
    if (!lists.complete) lists.revokedTicketIds = [...new Set([...this.#dead, ...lists.revokedTicketIds])];
    await this.#take(lists);
    const fresh = used.flatMap((g) => g.ticketIds.map((ticket, i) => ({ perf: this.#perf, ticket, at: new Date(g.at[i]).toISOString(), by: g.by }))).filter((u) => !this.#used.has(u.ticket));
    fresh.forEach((u) => this.#used.set(u.ticket, u));
    // Không có gì mới thì không ghi đĩa: mốc cũ trong máy chỉ làm lần sau tải trùng một ít
    if (!this.saved || (since && !lists.complete && !fresh.length && lists.revokedTicketIds.length === before.revokedTicketIds.length && sameKeys(lists, before))) return;
    // Mốc và vé phải cùng một transaction: có mốc mà thiếu vé là không bao giờ được gửi lại
    await store(['kept', 'used'], 'readwrite', (k, all) => { k.put(lists, `lists:${this.#perf}`); fresh.forEach((u) => all.put(u)); })
      .catch((e) => { console.error(e); this.saved = false; });
  }

  /** Gửi trùng không sao (idempotent theo scanId), nên chỉ xoá khỏi máy sau khi có câu trả lời. */
  async #sync() {
    const gates = new Map();   // API nhận mỗi lần một suất diễn và một máy
    for (const s of await store('pending', 'readonly', (all) => all.getAll())) {
      const k = JSON.stringify([s.perf, s.device]);
      if (!gates.has(k)) gates.set(k, []);
      gates.get(k).push(s);
    }
    for (const [gate, scans] of gates) {
      const [perf, device] = JSON.parse(gate);
      for (let i = 0; i < scans.length; i += BATCH) {
        const part = scans.slice(i, i + BATCH);
        let results;
        try {
          results = await this.#send(perf, device, part, true, 15_000);
        } catch (e) {
          if (unreachable(e) || e.status === 401) throw e;
          console.error(e);   // lượt của suất mà tài khoản này không được soát: để lại trong máy, chờ đúng tài khoản
          break;
        }
        const bad = results.filter((r) => r.result !== 'ACCEPTED').map((r) => ({ ...r, at: part.find((s) => s.scanId === r.scanId).scannedAt }));
        await store(['pending', 'kept'], 'readwrite', (pending, k) => {
          part.forEach((s) => pending.delete(s.scanId));
          if (bad.length) { const r = k.get(`late:${perf}`); r.onsuccess = () => k.put([...(r.result || []), ...bad], `late:${perf}`); }
        });
        if (perf === this.#perf) this.late = [...this.late, ...bad];
      }
    }
    this.pending = await unsent();
  }

  #online(now) {
    this.online = now;
    this.#changed();
  }
  #stop(e) {
    this.stopped = e;
    this.#changed();
  }
}
