/* Keeps the scout page on the phone (a service worker), so that it opens without a connection: a reload in a cellar would leave
   the scout with the browser's error page, and without SOS. Only the page itself is kept, never what the server knows. */
const FILES = ['/scout', '/net.js', '/i18n-server.js', '/i18n.js', '/scout.js'];
const PATIENCE = 4000;   // ms: a server that hangs is as good as none
let missing = -1e9;      // since when it is, by performance.now(): the other files of the page do not wait as well

self.addEventListener('install', event => {
  self.skipWaiting();
  event.waitUntil(caches.open('scout').then(kept => kept.addAll(FILES)));
});
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));

// from the server if it answers, so that a new version arrives; else as it was the last time. A request that hangs is given up:
// a browser has few connections to one server, and an SOS needs one of them.
self.addEventListener('fetch', event => {
  const path = new URL(event.request.url).pathname;
  if (event.request.method === 'GET' && FILES.includes(path)) event.respondWith(newest(event.request, path));
});
async function newest(request, path) {
  const kept = await caches.open('scout'), old = await kept.match(path);
  if (old && performance.now() - missing < 10000) return old;
  const hanging = new AbortController(), late = setTimeout(() => { if (old) hanging.abort(); }, PATIENCE);
  try {
    const reply = await fetch(request, { signal: hanging.signal });
    if (reply.ok) await kept.put(path, reply.clone());
    return reply.ok || !old ? reply : old;
  } catch (e) {
    missing = performance.now();
    return old || Response.error();
  } finally { clearTimeout(late); }
}
