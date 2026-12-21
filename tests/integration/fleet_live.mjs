/* Run only with synthetic users on a disposable FleetTrack backend. */
import assert from "node:assert/strict";
import {randomUUID} from "node:crypto";

const base = process.env.FLEET_TEST_URL || "http://localhost:3000";
const password = process.env.FLEET_TEST_PASSWORD || "fleettrack-demo";
const wsUrl = new URL("/ws",base);
wsUrl.protocol = wsUrl.protocol === "https:" ? "wss:" : "ws:";
const delay = ms => new Promise(resolve=>setTimeout(resolve,ms));
const expectedHint = {type:"change",topics:["history","vehicles"],devices:null};

async function request(path,token,body,method=body ? "POST" : "GET") {
  const headers = {"Content-Type":"application/json"};
  if (token) headers.Authorization = "Bearer " + token;
  const response = await fetch(new URL("/api"+path,base),{method,headers,body:body && JSON.stringify(body),
    signal:AbortSignal.timeout(10_000)});
  assert.equal(response.status,200,method+" "+path);
  const text = await response.text();
  return text ? JSON.parse(text) : undefined;
}

function live(token) {
  const ws = new WebSocket(wsUrl);
  const events=[];
  ws.addEventListener("message",e=>events.push({data:JSON.parse(e.data),bytes:Buffer.byteLength(e.data)}));
  ws.addEventListener("open",()=>ws.send(token),{once:true});
  return {ws,events};
}

async function until(predicate,label,timeout=9000) {
  const start = performance.now();
  while (!predicate() && performance.now()-start < timeout) await delay(50);
  assert.ok(predicate(),label);
}

const root = (await request("/login",undefined,{email:"admin@fleettrack.local",password})).token;
const external = (await request("/login",undefined,{email:"external-admin@fleettrack.local",password})).token;
const dashboards = Array.from({length:10},()=>live(root));
const elsewhere = live(external);
const group = [...dashboards,elsewhere];
const eventTypes = () => group.map((client,index)=>({
  panel:index===dashboards.length ? "other-org" : index+1,
  readyState:client.ws.readyState,
  events:client.events.map(event=>event.data.type),
}));
try {
  await until(()=>group.every(c=>c.events[0]?.data.type==="ready"),"All dashboards authenticate and receive ready");
  console.log("All 11 synthetic dashboards authenticated; starting idle window.");
  const idleStart = performance.now();
  await delay(7200); // Two scheduled ticks, no data changed.
  assert.ok(group.every(c=>c.ws.readyState===WebSocket.OPEN),"Idle dashboards stay connected");
  assert.ok(group.every(c=>c.events.length===1),"No application messages on idle dashboards");
  console.log(`10 idle dashboards: 0 refresh messages / 0 application bytes in ${Math.round(performance.now()-idleStart)} ms (excludes WebSocket ping frames and initial ready)`);
  await request("/admin/vehicles/live-"+randomUUID(),root,{name:"Live revision fixture"},"PUT");
  await until(()=>dashboards.every(c=>c.events.length===2),"Every dashboard in the changed organization sees one grouped hint");
  for (const dashboard of dashboards) assert.deepEqual(dashboard.events[1].data,expectedHint);
  await delay(3800);
  assert.equal(elsewhere.ws.readyState,WebSocket.OPEN,"Other organization stays connected");
  assert.equal(elsewhere.events.length,1,"Another organization's change is not broadcast externally");
  assert.ok(dashboards.every(c=>c.events.length===2),"Same revision is not sent on the next tick");
  const reconnect=live(root);
  try { await until(()=>reconnect.events[0]?.data.type==="ready","Reconnect receives resync marker"); }
  finally { reconnect.ws.close(); }
} catch (error) {
  console.error("Fleet live diagnostics (event types only):", JSON.stringify(eventTypes()));
  throw error;
} finally { group.forEach(c=>c.ws.close()); }
console.log("Live fleet passed: batching, idle traffic, organization isolation and reconnect.");
