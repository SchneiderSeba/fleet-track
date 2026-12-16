/* Only the public Driver GPS shell and immutable build assets are stored. No accounts or API responses. */
const CACHE = "fleettrack-driver-shell-v1";
const DRIVER = "/driver";
const ASSET = /^\/assets\/[a-zA-Z0-9._-]+\.(?:js|css)$/;

function buildAssets(html) {
  return [...new Set([...html.matchAll(/(?:src|href)=["'](\/assets\/[a-zA-Z0-9._-]+\.(?:js|css))["']/g)]
    .map(match => match[1]))];
}

async function saveShell(cache,response) {
  const html = await response.clone().text();
  const assets = buildAssets(html);
  if (!assets.some(path => path.endsWith(".js"))) throw new Error("Driver build assets unavailable");
  const available = await Promise.all(assets.map(path => cache.match(path)));
  const missing = assets.filter((_,index) => !available[index]);
  if (missing.length) await cache.addAll(missing);
  // Replace the fallback only after all assets are available for this build.
  await cache.put(DRIVER,response);
}

async function prime() {
  const cache = await caches.open(CACHE);
  const response = await fetch(DRIVER,{cache:"reload"});
  if (!response.ok || response.redirected) throw new Error("Driver page unavailable");
  await saveShell(cache,response);
  await self.skipWaiting();
}

self.addEventListener("install",event => event.waitUntil(prime()));
self.addEventListener("activate",event => event.waitUntil(self.clients.claim()));

self.addEventListener("fetch",event => {
  const req = event.request;
  if (req.method !== "GET") return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;
  if (req.mode === "navigate" && (url.pathname === DRIVER || url.pathname === DRIVER + "/")) {
    const navigation = (async () => {
      const cache = await caches.open(CACHE).catch(() => undefined);
      try {
        const response = await fetch(req);
        if (!response.ok && response.status >= 500) throw new Error("Driver page temporarily unavailable");
        const update = cache && response.ok && !response.redirected
          ? saveShell(cache,response.clone()).catch(() => { /* Keep the last complete shell. */ }) : undefined;
        return {response,update};
      } catch {
        return {response:await cache?.match(DRIVER) ?? Response.error()};
      }
    })();
    event.respondWith(navigation.then(result => result.response));
    event.waitUntil(navigation.then(result => result.update));
  } else if (ASSET.test(url.pathname) && !url.search) {
    event.respondWith((async () => {
      const cache = await caches.open(CACHE);
      return await cache.match(req) ?? fetch(req);
    })());
  }
});
