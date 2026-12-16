import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import vm from "node:vm";

test("the installed driver shell reloads offline, without caching protected requests",async () => {
  const script = await readFile(new URL("../public/driver-sw.js",import.meta.url),"utf8");
  const origin = "https://fleettrack.example";
  const asset = "/assets/index-AB12.js";
  const html = `<!doctype html><script type="module" src="${asset}"></script>`;
  const listeners = new Map(), storage = new Map();
  let online = true, claimed = false;
  const key = input => typeof input === "string" ? input : new URL(input.url).pathname;
  const network = async input => {
    if (!online) throw new TypeError("disconnected");
    return new Response(key(input) === "/driver" ? html : "console.log('driver app')");
  };
  const cache = {
    match: async input => storage.get(key(input))?.clone(),
    put: async (input,response) => storage.set(key(input),response.clone()),
    addAll: async items => {
      const entries = await Promise.all(items.map(async item => [item,await network(item)]));
      for (const [item,response] of entries) storage.set(item,response);
    },
  };
  vm.runInNewContext(script,{self:{location:{origin},addEventListener:(type,fn) => listeners.set(type,fn),
    skipWaiting:async () => {},clients:{claim:async () => {claimed = true;}}},caches:{open:async () => cache},
    fetch:network,URL,Response});
  const run = async (type,properties = {}) => {
    const pending = [];
    let reply;
    listeners.get(type)({...properties,waitUntil:promise => pending.push(promise),
      respondWith:promise => {reply = promise;}});
    const result = await reply;
    await Promise.all(pending);
    return result;
  };
  await run("install");
  await run("activate");
  assert.ok(claimed);
  online = false;
  const get = (path,mode = "cors",method = "GET") => run("fetch",{request:{url:origin + path,mode,method}});
  assert.equal(await (await get("/driver","navigate")).text(),html);
  assert.match(await (await get(asset)).text(),/driver app/);
  assert.equal(await get("/api/phone/my-profile"),undefined);
  assert.equal(await get("/api/login","cors","POST"),undefined);
  assert.equal(await get("/"),undefined);
  assert.deepEqual([...storage.keys()],[asset,"/driver"]);
});
