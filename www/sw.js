const CACHE_NAME = 'signal-stabilizer-shell-v12';
const PRECACHE_ASSETS = [
  './index.html',
  './manifest.webmanifest',
  './icon.svg',
  './pwa-192x192.png',
  './pwa-512x512.png',
  './apple-touch-icon.png',
];

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME).then((cache) => cache.addAll(PRECACHE_ASSETS).catch(() => {})).then(() => self.skipWaiting())
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k)))).then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (!req || req.method !== 'GET') return;
  let url;
  try { url = new URL(req.url); } catch { return; }
  if (url.origin !== self.location.origin) return;
  if (req.cache === 'no-store' || url.searchParams.has('ping_check') || url.searchParams.has('t')) return;
  if (req.mode === 'navigate') {
    event.respondWith(fetch(req, { cache: 'no-cache' }).catch(() => caches.match('./index.html')));
  }
});

self.addEventListener('message', (event) => {
  const data = event.data;
  if (!data || typeof data !== 'object') return;
  if (data.type === 'KEEPALIVE_PING') {
    const reply = { type: 'KEEPALIVE_PONG', ts: Date.now() };
    if (event.ports && event.ports[0]) { try { event.ports[0].postMessage(reply); } catch {} }
    else if (event.source && typeof event.source.postMessage === 'function') { try { event.source.postMessage(reply); } catch {} }
    if (typeof event.waitUntil === 'function') {
      event.waitUntil(new Promise((resolve) => setTimeout(resolve, 1500)));
    }
  } else if (data.type === 'SKIP_WAITING') {
    self.skipWaiting();
  }
});
