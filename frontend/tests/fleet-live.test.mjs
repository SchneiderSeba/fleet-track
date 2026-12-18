import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createServer } from "vite";

const vite = await createServer({server:{middlewareMode:true},appType:"custom",optimizeDeps:{noDiscovery:true,include:[]}});
after(()=>vite.close());
const { ageVehicle, nextVehicleTransition, parseFleetMessage } = await vite.ssrLoadModule("/src/fleetLive.ts");

test("heartbeat ages offline without HTTP requests and stops scheduling thresholds",()=>{
  const item = {connectivity:"SYNCING",gps:"LOST",heartbeat_age_ms:1000};
  assert.equal(nextVehicleTransition([item],0),11000);
  assert.equal(ageVehicle(item,10999).connectivity,"SYNCING");
  assert.equal(ageVehicle(item,11000).connectivity,"DELAYED");
  assert.equal(nextVehicleTransition([item],11000),18000);
  assert.deepEqual(ageVehicle(item,29000),{...item,connectivity:"OFFLINE",gps:"UNKNOWN"});
  assert.equal(nextVehicleTransition([item],29000),undefined);
  assert.equal(nextVehicleTransition([{...item,heartbeat_age_ms:null}],0),undefined);
});

test("validates the live protocol and recognizes frontend/backend deployment overlap",()=>{
  assert.deepEqual(parseFleetMessage('{"type":"ready"}'),{type:"ready"});
  assert.deepEqual(parseFleetMessage('{"type":"change","topics":["history"],"devices":["demo"]}'),
    {type:"change",topics:["history"],devices:["demo"]});
  assert.deepEqual(parseFleetMessage("refresh"),{type:"legacy"});
  assert.equal(parseFleetMessage('{"type":"change","topics":["history"],"devices":12}'),undefined);
  assert.equal(parseFleetMessage("{}"),undefined);
});
