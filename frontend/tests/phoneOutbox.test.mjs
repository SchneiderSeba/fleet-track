import "fake-indexeddb/auto";
import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createServer } from "vite";

const server = await createServer({configFile:false,server:{middlewareMode:true,ws:false},appType:"custom"});
const { PhoneOutbox, openPhoneDatabase } = await server.ssrLoadModule("/src/phoneOutbox.ts");
const { syncOutbox } = await server.ssrLoadModule("/src/phoneSync.ts");
after(() => server.close());

const fix = {
  recordedAt:"2026-01-15T10:00:00Z",latitude:53.35,longitude:-6.26,accuracy:4,speed:null,heading:null,altitude:null
};
const now = "2026-01-15T10:05:00Z";

test("reload and sign-in recover queued fixes, signal changes and original shift closure",async () => {
  const account = "one@example.test";
  let db = await openPhoneDatabase();
  let q = new PhoneOutbox(db,account);
  await q.initialize();
  const id = await q.startId();
  assert.equal(await q.startId(),id,"Start request survives loss of its first acknowledgement");
  assert.ok(await q.markStarted(id,"shift-1",false));
  const first = await q.enqueuePosition(fix);
  assert.equal(await q.enqueuePosition(fix), null, "Another tab cannot add the same last capture twice");
  await q.recordLoss("2026-01-15T10:00:30Z");
  await q.recordLoss("2026-01-15T10:00:35Z");
  assert.equal(await q.enqueuePosition({...fix,recordedAt:"2026-01-15T10:00:29Z"}),null);
  const second = await q.enqueuePosition({...fix,recordedAt:"2026-01-15T10:01:00Z"});
  await q.enqueueStop(now);
  await q.enqueueStop("2026-01-15T10:10:00Z");
  const browser = (await q.snapshot()).browser;
  db.close();

  db = await openPhoneDatabase();
  q = new PhoneOutbox(db,"ONE@example.test");
  await q.initialize();
  const snap = await q.snapshot();
  assert.equal(snap.browser,browser);
  assert.equal(snap.shift,"shift-1");
  assert.deepEqual(snap.stop,{id:"shift-1",endedAt:now});
  assert.equal(snap.pendingPositions,2);
  assert.equal(snap.pendingSignals,3);
  assert.equal(snap.confirmed,0);
  assert.deepEqual((await q.batch()).filter(x => x.kind === "signal").map(x => x.data.status),["VALID","LOST","VALID"]);
  assert.deepEqual((await q.batch()).filter(x => x.kind === "position").map(x => x.id),[first.eventId,second.eventId]);
  assert.ok(first.sequence < second.sequence);
  await assert.rejects(q.startId());
  assert.equal(await q.enqueuePosition(fix),undefined);

  const other = new PhoneOutbox(db,"other@example.test");
  await other.initialize();
  assert.equal((await other.snapshot()).pendingPositions,0);
  assert.equal((await other.snapshot()).stop,undefined);
  assert.notEqual((await other.snapshot()).browser,browser);
  assert.equal(await other.acknowledge(first.eventId),false);

  await q.acknowledge("stop:shift-1");
  await q.acknowledge(first.eventId);
  assert.equal(await q.acknowledge(first.eventId),false);
  assert.equal((await q.snapshot()).confirmed,1);
  assert.equal((await q.snapshot()).pendingPositions,1);
  assert.equal((await q.snapshot()).shift,undefined);
  db.close();
});

test("migration keeps the original browser, sequence, event and pending closure",async () => {
  const db = await openPhoneDatabase();
  const q = new PhoneOutbox(db,"legacy@example.test");
  const legacy = {browser:"existing-browser",order:88,positions:[{...fix,eventId:"legacy-event",sequence:84}],
    stop:{id:"old-shift",endedAt:now}};
  await q.initialize(legacy);
  await q.initialize(legacy);
  assert.equal((await q.snapshot()).browser,"existing-browser");
  assert.equal((await q.snapshot()).pendingPositions,1);
  assert.equal((await q.batch())[0].id,"legacy-event");
  await q.acknowledge("stop:old-shift");
  const id = await q.startId();
  await q.markStarted(id,"new-shift",false);
  assert.ok((await q.enqueuePosition(fix)).sequence > 88);
  db.close();
});

test("network loss, new token, and 200 without persistence do not clear saved records",async (t) => {
  const originalFetch = globalThis.fetch;
  t.after(() => {globalThis.fetch = originalFetch;});
  let db = await openPhoneDatabase();
  const account = "retry@example.test";
  let q = new PhoneOutbox(db,account);
  await q.initialize();
  await q.markStarted(await q.startId(),"shift-retry",false);
  const a = await q.enqueuePosition(fix);
  await q.enqueueStop(now);
  globalThis.fetch = async () => { throw new TypeError("network disconnected"); };
  await assert.rejects(syncOutbox(q,"old-token",async () => "browser"));
  assert.equal((await q.snapshot()).pendingPositions,1);
  assert.ok((await q.snapshot()).stop);
  db.close();

  db = await openPhoneDatabase();
  q = new PhoneOutbox(db,account);
  await q.initialize();
  const observations = [];
  let committed = false;
  globalThis.fetch = async (path,options) => {
    assert.equal(options.headers.get("Authorization"),"Bearer new-token");
    const payload = JSON.parse(options.body);
    observations.push([path,payload]);
    if (path.endsWith("/stop")) return new Response(null,{status:204});
    if (path.endsWith("/heartbeat")) return new Response(null,{status:204});
    return Response.json({committed:path.endsWith("/signal-events") || committed});
  };
  assert.ok((await syncOutbox(q,"new-token",async () => "browser")).waiting);
  assert.equal((await q.snapshot()).pendingPositions,1);
  assert.equal((await q.snapshot()).stop,undefined);
  assert.equal((await q.snapshot()).confirmed,0);
  committed = true;
  await syncOutbox(q,"new-token",async () => "browser");
  await syncOutbox(q,"new-token",async () => "browser");
  assert.equal((await q.snapshot()).pendingPositions,0);
  assert.equal((await q.snapshot()).confirmed,1);
  assert.deepEqual(observations.filter(([url]) => url.endsWith("/positions")).map(([,p])=>p.eventId),[a.eventId,a.eventId]);
  assert.deepEqual(observations.filter(([url]) => url.endsWith("/stop")).map(([,p]) => p.endedAt),[now]);
  assert.equal(observations.at(-1)[1].synced,true);
  db.close();
});

test("permanent invalid entries are retained without starving valid records",async (t) => {
  const originalFetch = globalThis.fetch;
  t.after(() => {globalThis.fetch = originalFetch;});
  const db = await openPhoneDatabase();
  const q = new PhoneOutbox(db,"rejected@example.test");
  await q.initialize();
  await q.markStarted(await q.startId(),"shift-bad",false);
  const bad = await q.enqueuePosition(fix);
  await q.enqueuePosition({...fix,recordedAt:"2026-01-15T10:00:10Z"});
  globalThis.fetch = async (path,options) => {
    if (path.endsWith("/heartbeat")) return new Response(null,{status:204});
    if (JSON.parse(options.body).eventId === bad.eventId) return new Response(null,{status:400});
    return Response.json({committed:true});
  };
  await syncOutbox(q,"token",async () => "browser");
  assert.equal((await q.snapshot()).rejected,1);
  assert.equal((await q.snapshot()).pendingPositions,1);
  assert.equal((await q.snapshot()).confirmed,1);
  assert.deepEqual(await q.batch(),[]);
  db.close();
});
