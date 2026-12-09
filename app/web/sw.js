// Веб-версия «Самовывоз эксперт»: после первого открытия работает без интернета.
// Страница отдаётся из сохранённой копии, а при наличии связи копия тихо обновляется.
const CACHE = "samovyvoz-expert-v1";
const FILES = ["./", "index.html", "manifest.webmanifest", "apple-touch-icon.png", "icon-512.png"];
self.addEventListener("install", e => { e.waitUntil(caches.open(CACHE).then(c => c.addAll(FILES)).then(() => self.skipWaiting())); });
self.addEventListener("activate", e => { e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k => k !== CACHE).map(k => caches.delete(k)))).then(() => self.clients.claim())); });
self.addEventListener("fetch", e => {
  const r = e.request;
  if (r.method !== "GET" || new URL(r.url).origin !== location.origin) return;
  e.respondWith(caches.open(CACHE).then(async c => {
    const hit = await c.match(r, {ignoreSearch: true});
    const net = fetch(r).then(res => { if (res && res.ok) c.put(r, res.clone()); return res; }).catch(() => null);
    return hit || (await net) || new Response("Нет связи, а сохранённой копии ещё нет. Откройте приложение один раз с интернетом.", {status: 503, headers: {"Content-Type": "text/plain; charset=utf-8"}});
  }));
});
