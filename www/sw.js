const CACHE_NAME = 'signal-stabilizer-shell-v16';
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
  } else if (data.type === 'SHOW_STATUS_NOTIFICATION') {
    const title = String(data.title || '신호 안정화기 Pro');
    const body = String(data.body || '백그라운드 신호 유지 엔진이 작동 중입니다.');
    if (self.registration && typeof self.registration.showNotification === 'function') {
      event.waitUntil(
        self.registration.showNotification(title, {
          body,
          tag: 'signal-stabilizer-status',
          renotify: false,
          silent: true,
          requireInteraction: false,
          icon: './pwa-192x192.png',
          badge: './pwa-192x192.png',
          actions: [{ action: 'switch_route', title: '즉시 경로 변경' }],
        }).catch(() => {})
      );
    }
  } else if (data.type === 'CLEAR_STATUS_NOTIFICATION') {
    if (self.registration && typeof self.registration.getNotifications === 'function') {
      event.waitUntil(
        self.registration.getNotifications({ tag: 'signal-stabilizer-status' })
          .then((list) => list.forEach((n) => n.close()))
          .catch(() => {})
      );
    }
  }
});

self.addEventListener('notificationclick', (event) => {
  const isSwitch = event.action === 'switch_route';
  if (!isSwitch) event.notification.close();
  event.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((clients) => {
      if (isSwitch && clients.length > 0) {
        clients[0].postMessage({ type: 'SWITCH_ROUTE_FROM_NOTIF' });
        if ('focus' in clients[0]) return clients[0].focus();
        return;
      }
      for (const client of clients) {
        if ('focus' in client) return client.focus();
      }
      if (self.clients.openWindow) return self.clients.openWindow('./index.html');
    }).catch(() => {})
  );
});
