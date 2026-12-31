// Phần dùng chung của trang mua vé (app.js) và trang ban tổ chức (admin.js).
import { now, session } from '/api.js';

// ---------- dựng trang ----------
// Mọi nội dung đi qua text node hoặc thuộc tính, không ghép chuỗi HTML: tên sự kiện do người khác nhập.
export function h(tag, props = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k in el && typeof v !== 'string') el[k] = v;
    else if (v != null && v !== false) el.setAttribute(k, v);
  }
  el.append(...solid(children));
  return el;
}
export const solid = (children) => children.flat().filter((c) => c != null && c !== false);   // DOM in cả chữ "false" ra trang
export const put = (el, ...children) => el.replaceChildren(...solid(children));
export const main = document.getElementById('main');
const toastBox = document.getElementById('toast');
let toastTimer;
export function toast(text) {
  toastBox.textContent = text;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { toastBox.textContent = ''; }, 6000);
}

export const money = (n, c = 'VND') => new Intl.NumberFormat('vi-VN', { style: 'currency', currency: c }).format(n);
export const when = (t) => new Date(t).toLocaleString('vi-VN', { weekday: 'long', day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit' });
export const clock = (ms) => { const s = Math.max(0, Math.ceil(ms / 1000)); const d = Math.floor(s / 86400);
  const p = (n) => String(n).padStart(2, '0'); const hh = Math.floor(s / 3600) % 24;
  return `${d ? `${d} ngày ` : ''}${d || hh ? `${p(hh)}:` : ''}${p(Math.floor(s / 60) % 60)}:${p(s % 60)}`; };
export const day = (t) => h('div', { class: 'day' }, h('b', {}, t ? String(new Date(t).getDate()).padStart(2, '0') : '–'), t ? `tháng ${new Date(t).getMonth() + 1}` : 'chưa có lịch');

/** Nút tự khoá trong lúc chạy, để bấm đúp không gửi hai lần, và báo lỗi bằng lời. */
export function button(label, run, cls) {
  const b = h('button', { type: 'button', class: cls, onclick: () => act(b, run) }, label);
  return b;
}
export async function act(el, run) {
  if (el.disabled) return;
  el.disabled = true;
  toastBox.textContent = '';   // thông báo của bước trước
  try { await run(); } catch (e) { fail(e); } finally { el.disabled = false; }
}
/** Lỗi mà cách chữa nằm ở một trang khác: mở trang đó, xong thì quay lại. */
export function detour(e) {
  if (e.type === 'email-not-verified' || e.type === 'unauthenticated') signIn();
  if (e.type === 'two-factor-not-set-up') away('#/twofactor');
}
function fail(e) {
  detour(e);
  if (!(e instanceof Error) || e.status === undefined) console.error(e);
  toast(e.message);
}
export function form(fields, submit, run) {
  const b = h('button', { class: 'main' }, submit);
  const f = h('form', { onsubmit: (ev) => { ev.preventDefault(); act(b, () => run(Object.fromEntries(new FormData(f)))); } }, fields, b);
  return f;
}
export const field = (label, name, props = {}) => h('label', {}, label, h('input', { name, id: `f-${name}`, required: true, ...props }));
export const hero = (title, ...lines) => h('section', { class: 'hero' }, h('h1', {}, title), lines.map((l) => h('p', {}, l)));
export const band = (...c) => h('section', { class: 'band' }, ...c);

// ---------- điều hướng ----------
let page = { alive: false };   // trang đang mở; trang cũ thấy alive = false thì ngừng hẹn giờ
let routes;
export async function open() {
  page.alive = false;
  page.close?.();
  const mine = page = { alive: true };
  const [name, id] = location.hash.replace(/^#\/?/, '').split('/');
  scrollTo(0, 0);
  try {
    const content = await (routes[name] || routes[''])(id, mine);
    if (mine.alive && content) { put(main, ...[content].flat()); main.focus({ preventScroll: true }); }
  } catch (e) {
    if (!mine.alive) return;
    if (e.status === undefined) console.error(e);
    put(main, band(h('h1', {}, e.status === 404 ? 'Không tìm thấy' : 'Chưa tải được'), h('p', { class: 'err' }, e.message), button('Thử lại', open)));
    detour(e);
  }
}
export const go = (hash) => { if (location.hash === hash) open(); else location.hash = hash; };
/** Trang ban tổ chức cũng đăng nhập ở trang mua vé, xong thì quay lại. */
export function signIn() { away(session.get() ? '#/verify' : '#/login'); }
function away(to) {
  if (!/^#\/(login|verify|twofactor)/.test(location.hash)) sessionStorage.setItem('back', location.pathname + location.hash);
  if (location.pathname === '/') go(to); else location.href = `/${to}`;
}
export const signedIn = () => { const s = session.get(); if (!s) signIn(); return s; };
/** Gọi lại {@code tick} mỗi {@code ms} khi trang này còn mở. */
export function every(p, ms, tick) {
  const loop = async () => { if (!p.alive) return; let next = ms; try { next = (await tick()) ?? ms; } catch (e) { if (e.status === undefined) console.error(e); }
    if (p.alive && next) setTimeout(loop, next); };
  setTimeout(loop, ms);
}
export function countdown(p, until, done) {
  const el = h('div', { class: 'clock', role: 'timer' });
  const draw = () => { const left = new Date(until) - now(); el.textContent = clock(left); el.classList.toggle('low', left < 60e3);
    if (left <= 0) { done(); return 0; } return 250; };
  if (draw()) every(p, 250, draw);
  return el;
}
/** @param draw vẽ lại thanh trên cùng khi đăng nhập hay đăng xuất */
export function start(pages, draw) {
  routes = pages;
  const nav = () => put(document.getElementById('nav'), ...draw(session.get()));
  addEventListener('hashchange', open);
  addEventListener('session', nav);
  nav();
  open();
}
