import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createServer } from "vite";

const server = await createServer({configFile:false,optimizeDeps:{noDiscovery:true,include:[]},server:{middlewareMode:true,ws:false},appType:"custom"});
const { timelineOf, frameAt, vehicleTimeline, nextMark } = await server.ssrLoadModule("/src/routeReplay.ts");
after(() => server.close());

const ts = second => new Date(Date.UTC(2025,0,1,7,0,second)).toISOString();
const fix = (second, longitude, provenance="CONFIRMED") => ({time:ts(second),latitude:53.35,longitude,provenance});
const markers = [fix(0,-6.27), fix(60,-6.266), fix(120,-6.264)];
const geometry = [markers[0], fix(1,-6.269), markers[1]];
const known={start:ts(0),end:ts(60),status:"ESTIMATED",positions:geometry,reason:"Road match passed checks."};
const unknown={start:ts(60),end:ts(120),status:"UNKNOWN",positions:null,reason:"Ambiguous road paths"};

test("estimated marker moves by road distance; exact GPS anchors override it",() => {
  const model=timelineOf(markers,[known,unknown]);
  const middle=frameAt(model,Date.parse(ts(30)));
  assert.equal(middle.status,"ESTIMATED");
  assert.ok(Math.abs(middle.point.longitude - (-6.268))<0.000001);
  assert.equal(frameAt(model,Date.parse(ts(60))).status,"CONFIRMED");
  assert.equal(nextMark(model,Date.parse(ts(60)),1),Date.parse(ts(90)));
  assert.equal(nextMark(model,Date.parse(ts(60)),-1),Date.parse(ts(30)));
});

test("unknown holds only the last recorded fix, even with bad legacy geometry",() => {
  const model=timelineOf(markers,[{...unknown,positions:geometry}]);
  const held=frameAt(model,Date.parse(ts(90)));
  assert.equal(held.status,"UNKNOWN");
  assert.equal(held.reason,"Ambiguous road paths");
  assert.equal(held.point,undefined);
  assert.equal(held.lastFix.at,Date.parse(ts(60)));
  const one=timelineOf([markers[0]],[]);
  assert.equal(one.start,one.end);
  assert.equal(frameAt(one,one.start).status,"CONFIRMED");
});

test("new real fixes win and a replaced estimate remains an independent overlay",() => {
  const restored=fix(30,-6.2677,"RECOVERED");
  const model=timelineOf([...markers,restored],[known,unknown],[{...known,id:17}]);
  assert.equal(model.replaced.length,1);
  assert.deepEqual(frameAt(model,Date.parse(restored.time)).point.longitude,restored.longitude);
  assert.equal(frameAt(model,Date.parse(ts(15))).status,"BETWEEN");
  assert.equal(frameAt(model,Date.parse(ts(90))).point,undefined);
});

test("vehicle history never applies an estimate across an internal real fix",() => {
  const attempt={id:17,start_at:ts(0),end_at:ts(60),status:"RECONSTRUCTED",active:true,
    result:JSON.stringify({positions:geometry})};
  const before=vehicleTimeline(markers,[attempt],[]);
  const recovered=fix(30,-6.2678,"RECOVERED");
  const after=vehicleTimeline([...markers,recovered],[{...attempt,active:false,status:"SUPERSEDED"}],[]);
  assert.equal(frameAt(before,Date.parse(ts(15))).status,"ESTIMATED");
  assert.equal(after.replaced.length,1);
  assert.equal(frameAt(after,Date.parse(ts(30))).status,"RECOVERED");
  assert.equal(frameAt(after,Date.parse(ts(15))).point,undefined);
  const stale=vehicleTimeline([...markers,recovered],[attempt],[]);
  assert.ok(!stale.gaps.some(g=>g.status==="ESTIMATED"));
});

test("vehicle history never draws a line between different GPS source periods",() => {
  const first={...fix(0,-6.27),source_window:"phone:first"};
  const next={...fix(8,-6.26),source_window:"phone:second"};
  const model=vehicleTimeline([first,next],[],[]);
  assert.equal(model.gaps.length,1);
  const held=frameAt(model,Date.parse(ts(4)));
  assert.equal(held.status,"UNKNOWN");
  assert.equal(held.reason,"The vehicle’s GPS source changed.");
  assert.equal(held.lastFix.point.longitude,first.longitude);
  assert.equal(frameAt(model,Date.parse(ts(8))).status,"CONFIRMED");
});


const run = "a".repeat(32);
const simulated = (second,latitude,longitude,step,via=[],execution=run) => ({
  ...fix(second,longitude), latitude, simulated:true, source_window:"sim-001:unbounded",
  simulation_trace:JSON.stringify({run:execution,step,via}),
});
const start = simulated(0,53.35,-6.27,1);
const end = simulated(60,53.351,-6.269,2,[[53.35,-6.269]]);
test("simulated replay rounds the corner even with a long sample interval",() => {
  const model=vehicleTimeline([start,end],[],[]);
  assert.equal(model.gaps.length,0);
  assert.deepEqual(model.fixes[1].road,[{latitude:53.35,longitude:-6.27},
    {latitude:53.35,longitude:-6.269},{latitude:53.351,longitude:-6.269}]);
  const early=frameAt(model,Date.parse(ts(10)));
  const late=frameAt(model,Date.parse(ts(45)));
  assert.equal(early.status,"SIMULATED");
  assert.equal(early.point.latitude,53.35);
  assert.ok(Math.abs(late.point.longitude - (-6.269)) < 1e-8);
  assert.ok(late.point.latitude>53.35);
});

test("incomplete or legacy simulation traces never create a chord",() => {
  for (const point of [simulated(4,53.351,-6.269,3), simulated(4,53.351,-6.269,2,[],"b".repeat(32)),
    {...fix(4,-6.269),source_window:"sim-001:unbounded"}, {...end,time:ts(4),simulation_trace:"broken"}]) {
    const model=vehicleTimeline([start,point],[],[]);
    assert.equal(model.fixes[1].road,undefined);
    assert.equal(frameAt(model,Date.parse(ts(3))).lastFix.at,Date.parse(ts(0)));
  }
});

test("no last-known marker precedes the first recorded observation",() => {
  const model=timelineOf([markers[1]],[{...known,status:"UNKNOWN",positions:null}]);
  assert.equal(frameAt(model,Date.parse(ts(5))).lastFix,undefined);
  const mid=frameAt(timelineOf([fix(0,-6.27),fix(4,-6.269)],[]),Date.parse(ts(2)));
  assert.equal(mid.status,"BETWEEN");
  assert.equal(mid.point,undefined);
  assert.equal(mid.lastFix.point.longitude,-6.27);
});

test("the assigned-trip replay uses the same road trace and preserves explicit gaps",() => {
  const shortEnd={...end,time:ts(10)};
  const duringTurn=timelineOf([start,shortEnd],[]);
  assert.equal(frameAt(duringTurn,Date.parse(ts(5))).status,"SIMULATED");
  const noGeometry=timelineOf([start,{...shortEnd,simulation_trace:null}],[]);
  assert.equal(frameAt(noGeometry,Date.parse(ts(5))).status,"UNKNOWN");
  const withGap=timelineOf([start,shortEnd],[{...unknown,start:ts(0),end:ts(10)}]);
  assert.equal(frameAt(withGap,Date.parse(ts(5))).status,"UNKNOWN");
});
