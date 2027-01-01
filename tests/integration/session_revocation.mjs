/* Run only with synthetic users on a disposable FleetTrack backend. Node 22+. */
import assert from "node:assert/strict";
import {randomUUID} from "node:crypto";

const base = process.env.FLEET_TEST_URL || "http://localhost:3000";
const rootEmail = process.env.FLEET_TEST_EMAIL || "admin@fleettrack.local";
const rootPassword = process.env.FLEET_TEST_PASSWORD || "fleettrack-demo";
const password = "temporary-fixture-password";
const changed = "new-fixture-password";
const wsUrl = new URL("/ws",base);
wsUrl.protocol = wsUrl.protocol === "https:" ? "wss:" : "ws:";

async function request(path,token,body,method=body ? "POST" : "GET",expected=200) {
  const headers = {"Content-Type":"application/json"};
  if (token) headers.Authorization = "Bearer " + token;
  const response = await fetch(new URL("/api"+path,base),{method,headers,body:body && JSON.stringify(body),
    signal:AbortSignal.timeout(10_000)});
  assert.equal(response.status,expected,method+" "+path);
  const text = response.status===200 ? await response.text() : "";
  return text ? JSON.parse(text) : undefined;
}

const login = (email,password,expected) => request("/login",undefined,{email,password},"POST",expected);
const root = (await login(rootEmail,rootPassword)).token;
const driverEmail = `session-driver-${randomUUID()}@example.test`;
const adminEmail = `session-admin-${randomUUID()}@example.test`;
const changeUser = async (id,email,role,enabled,newPassword) => {
  const accountRevision = id === "new" ? undefined :
    (await request("/admin/users",root)).find(row=>String(row.id)===String(id)).account_revision;
  return request("/admin/users/"+id,root,{email,role,enabled,password:newPassword,accountRevision},"PUT",200);
};
await changeUser("new",driverEmail,"DRIVER",true,password);
await changeUser("new",adminEmail,"ADMIN",true,password);

const driver = await login(driverEmail,password);
const checkDriver = (token,expected=200) => request("/phone/work-hours",token,undefined,"GET",expected);
const revoke = (id,admin,expected=204) =>
  request(`/admin/users/${id}/revoke-sessions`,admin,{},"POST",expected);
await checkDriver(driver.token);
if (process.env.FLEET_TEST_CROSS_ORG) {
  const external = await login("external-admin@fleettrack.local",rootPassword);
  await revoke(driver.accountId,external.token,404);
}
await revoke(driver.accountId,driver.token,403);
await revoke(driver.accountId,root);
await checkDriver(driver.token,401);
const afterRevoke = await login(driverEmail,password);
await checkDriver(afterRevoke.token);
await changeUser(driver.accountId,driverEmail,"DRIVER",false);
await checkDriver(afterRevoke.token,401);
await changeUser(driver.accountId,driverEmail,"DRIVER",true);
await checkDriver(afterRevoke.token,401);
await checkDriver((await login(driverEmail,password)).token);

function live(token) {
  const ws = new WebSocket(wsUrl);
  const closed = new Promise(resolve => ws.addEventListener("close",e=>resolve(e.code),{once:true}));
  const ready = new Promise((resolve,reject) => {
    const timeout = setTimeout(()=>reject(new Error("No live refresh received")),9000);
    ws.addEventListener("open",()=>ws.send(token),{once:true});
    ws.addEventListener("message",e=>{clearTimeout(timeout);resolve(e.data);},{once:true});
    ws.addEventListener("error",()=>{clearTimeout(timeout);reject(new Error("Live connection failed"));},{once:true});
  });
  return {ws,ready,closed};
}

const admin = await login(adminEmail,password);
const before = live(admin.token);
try {
  assert.deepEqual(JSON.parse(await before.ready),{type:"ready"});
  const started = performance.now();
  await changeUser(admin.accountId,adminEmail,"ADMIN",true,changed);
  await request("/vehicles",admin.token,undefined,"GET",401);
  const timeout = AbortSignal.timeout(9000);
  const code = await Promise.race([before.closed,new Promise((_,reject)=>
    timeout.addEventListener("abort",()=>reject(new Error("Revoked live session did not close")),{once:true}))]);
  assert.equal(code,1008);
  console.log(`Prior admin live session closed after ${Math.round(performance.now()-started)} ms.`);
  await login(adminEmail,password,401);
  const renewed = await login(adminEmail,changed);
  assert.equal(renewed.accountId,admin.accountId);
  await request("/vehicles",renewed.token);
  const later = live(renewed.token);
  try { assert.deepEqual(JSON.parse(await later.ready),{type:"ready"}); }
  finally { later.ws.close(); }
} finally { before.ws.close(); }
console.log("Session tests passed: explicit revoke, disable/re-enable, password rotation, live close and fresh sign-in.");
