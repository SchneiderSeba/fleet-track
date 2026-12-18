import "fake-indexeddb/auto";
import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createServer } from "vite";

const server = await createServer({configFile:false,server:{middlewareMode:true,ws:false},appType:"custom"});
const { PhoneOutbox, openPhoneDatabase, legacyBrowser } = await server.ssrLoadModule("/src/phoneOutbox.ts");
const { syncOutbox } = await server.ssrLoadModule("/src/phoneSync.ts");
after(() => server.close());

const fix = {
  recordedAt:"2026-01-15T10:00:00Z",latitude:53.35,longitude:-6.26,accuracy:4,speed:null,heading:null,altitude:null
};
const now = "2026-01-15T10:05:00Z";
const owner = (accountId,organizationId="demo") => ({accountId,organizationId});

test("same account ID after sign-in or email change recovers fixes and shift closure",async () => {
  const account = owner("1");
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
  q = new PhoneOutbox(db,owner("1"));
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

  const other = new PhoneOutbox(db,owner("2"));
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

test("email-based records stay on disk; stable identity keeps queues separate",async () => {
  const db = await openPhoneDatabase();
  const email = "reassigned@example.test";
  const oldBrowser = crypto.randomUUID();
  const tx = db.transaction(["accounts","outbox"],"readwrite");
  tx.objectStore("accounts").put({account:email,browser:oldBrowser,order:84,confirmed:0,shift:"old-shift"});
  tx.objectStore("outbox").put({account:email,id:"legacy-event",order:84,kind:"position",data:{...fix,eventId:"legacy-event",sequence:84}});
  await new Promise((ok,fail) => {tx.oncomplete=ok; tx.onabort=fail;});
  const noStorage = {getItem: () => { throw new Error("Unavailable"); }};
  assert.equal(await legacyBrowser(db,email,noStorage),oldBrowser);
  const oldOwner = new PhoneOutbox(db,owner("5"));
  const newOwner = new PhoneOutbox(db,owner("6"));
  const otherOrg = new PhoneOutbox(db,owner("5","second"));
  for (const q of [oldOwner,newOwner,otherOrg]) {
    await q.initialize();
    assert.notEqual((await q.snapshot()).browser,oldBrowser);
    assert.deepEqual(await q.batch(),[]);
  }
  await oldOwner.markStarted(await oldOwner.startId(),"new-shift",false);
  const point = await oldOwner.enqueuePosition(fix);
  assert.equal((await oldOwner.batch()).at(-1).id,point.eventId);
  assert.equal((await newOwner.snapshot()).pendingPositions,0);
  assert.equal((await otherOrg.snapshot()).pendingPositions,0);
  const old = db.transaction("outbox").objectStore("outbox").get([email,"legacy-event"]);
  const row = await new Promise((ok,fail) => {old.onsuccess=()=>ok(old.result); old.onerror=fail;});
  assert.equal(row.data.sequence,84);
  db.close();
});

test("network loss, new token, and 200 without persistence do not clear saved records",async (t) => {
  const originalFetch = globalThis.fetch;
  t.after(() => {globalThis.fetch = originalFetch;});
  let db = await openPhoneDatabase();
  const account = owner("3");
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
  const q = new PhoneOutbox(db,owner("4"));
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

test("revoked session cannot drain GPS; same account resumes after reauthentication",async (t) => {
  const original = globalThis.fetch;
  t.after(() => {globalThis.fetch=original;});
  let db = await openPhoneDatabase();
  let q = new PhoneOutbox(db,owner("7"));
  await q.initialize();
  await q.markStarted(await q.startId(),"shift-revoked",false);
  const pending = await q.enqueuePosition(fix);
  globalThis.fetch = async () => new Response(null,{status:401});
  await assert.rejects(syncOutbox(q,"revoked-token",async () => "browser"),{status:401});
  assert.equal((await q.snapshot()).pendingPositions,1);
  db.close();
  db = await openPhoneDatabase();
  q = new PhoneOutbox(db,owner("7"));
  await q.initialize();
  const freshAccount = new PhoneOutbox(db,owner("8"));
  await freshAccount.initialize();
  assert.equal((await freshAccount.snapshot()).pendingPositions,0);
  const sent=[];
  globalThis.fetch = async (path,options) => {
    assert.equal(options.headers.get("Authorization"),"Bearer new-token");
    if (path.endsWith("/heartbeat")) return new Response(null,{status:204});
    if (path.endsWith("/positions")) sent.push(JSON.parse(options.body).eventId);
    return Response.json({committed:true});
  };
  await syncOutbox(q,"new-token",async () => "browser");
  await syncOutbox(q,"new-token",async () => "browser");
  assert.deepEqual(sent,[pending.eventId]);
  assert.equal((await q.snapshot()).pendingPositions,0);
  db.close();
});

test("GPS permission warning survives reload and offline shift closure",async (t) => {
  const original = globalThis.fetch;
  t.after(() => {globalThis.fetch=original;});
  let db = await openPhoneDatabase();
  let q = new PhoneOutbox(db,owner("91"));
  await q.initialize();
  await q.markStarted(await q.startId(),"shift-permission",false);
  await q.recordPermissionDenied();
  db.close();

  db = await openPhoneDatabase();
  q = new PhoneOutbox(db,owner("91"));
  await q.initialize();
  assert.equal((await q.snapshot()).pendingPermissionDenied,true);
  globalThis.fetch = async () => { throw new TypeError("offline"); };
  await assert.rejects(syncOutbox(q,"token",async () => "browser"));
  assert.equal((await q.snapshot()).pendingPermissionDenied,true);
  await q.enqueueStop(now);
  globalThis.fetch = async (path,options) => {
    assert.match(path,/\/shift-permission\/stop$/);
    assert.deepEqual(JSON.parse(options.body),{endedAt:now,gpsPermissionDenied:true});
    return new Response(null,{status:204});
  };
  await syncOutbox(q,"token",async () => "browser");
  assert.equal((await q.snapshot()).pendingPermissionDenied,undefined);
  assert.equal((await q.snapshot()).shift,undefined);
  db.close();
});
