// Service worker của trang soát vé: giữ cả trang trong máy, để mở lại được khi mất mạng (ADR-0034).
// Luôn trả bản đã lưu, rồi tải bản mới cho lần mở sau: cả bộ file cùng một phiên bản, và mạng chập chờn không làm trang mở chậm.
// Chỉ phục vụ các trang có đường dẫn bắt đầu bằng /gate; trang mua vé không đi qua đây.
const FILES = ['/gate.html', '/gate.css', '/app.css', '/gate.js', '/gate-core.js', '/ui.js', '/api.js', '/gate-decode.js', '/vendor/jsqr-1.4.0.js', '/favicon.svg'];
const CACHE = 'gate';

/** Tải đủ mọi file rồi mới ghi. @return có gì đổi so với bản đã lưu không */
async function update() {
  const fresh = await Promise.all(FILES.map(async (path) => {
    const res = await fetch(path, { cache: 'no-cache' });
    if (!res.ok || res.redirected) throw new Error(`${path}: ${res.status}`);
    return { path, res, text: await res.clone().text() };
  }));
  const cache = await caches.open(CACHE);
  const old = await Promise.all(FILES.map(async (path) => (await cache.match(path))?.text()));
  if (fresh.every((f, i) => f.text === old[i])) return false;
  await Promise.all(fresh.map((f) => cache.put(f.path, f.res)));
  return old.some((text) => text !== undefined);
}

addEventListener('install', (e) => { skipWaiting(); e.waitUntil(update()); });
addEventListener('activate', (e) => e.waitUntil(clients.claim()));
addEventListener('message', (e) => {
  if (e.data === 'update') e.waitUntil(update().then((changed) => changed && e.source.postMessage('changed')).catch(() => { /* đang mất mạng */ }));
});
addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.origin !== location.origin || !FILES.includes(url.pathname)) return;
  e.respondWith(caches.open(CACHE).then((c) => c.match(url.pathname)).then((saved) => saved || fetch(e.request)));
});
