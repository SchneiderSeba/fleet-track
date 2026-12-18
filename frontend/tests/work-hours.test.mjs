import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

const server = await createServer({server:{middlewareMode:true,ws:false},appType:"custom",optimizeDeps:{noDiscovery:true,include:[]}});
after(()=>server.close());
const {fetchShiftPage,fetchShiftDetails,saveShiftAction}=await server.ssrLoadModule("/src/workHoursApi.ts");
const {WorkHoursRow}=await server.ssrLoadModule("/src/WorkHoursRow.tsx");
const {WorkHoursForm}=await server.ssrLoadModule("/src/WorkHoursForm.tsx");

const at="2026-03-07T04:05:06.123456Z";
const admin={token:"test-token",admin:true};
const driver={...admin,admin:false};
const shift={
  id:"shift",driver_name:"Driver",seconds:3600,started_at:at,ended_at:at,
  declared_started_at:at,declared_ended_at:at,reviewed_at:null,paid_at:null,payment_reference:null,
  gps_permission_denied:true,late_closure:false,unusual_duration:false,has_corrections:true,
};

test("requests retain role routes, cursor precision and mutation payloads",async(t)=>{
  const original=globalThis.fetch;
  const calls=[];
  globalThis.fetch=async(path,options)=>{
    calls.push({path,method:options.method,authorization:options.headers.get("Authorization"),
      payload:options.body && JSON.parse(options.body)});
    return new Response(null,{status:204});
  };
  t.after(()=>{globalThis.fetch=original;});

  await fetchShiftPage(driver,{startedAt:at,id:"shift"});
  await fetchShiftDetails(admin,"shift");
  await saveShiftAction(admin,{kind:"review",id:"shift",startedAt:at,endedAt:at});
  await saveShiftAction(admin,{kind:"payment",id:"shift",reviewedAt:at,reference:"receipt"});
  await saveShiftAction(admin,{kind:"correction",id:"shift",startedAt:at,endedAt:at,reason:"correct"});
  const [page,detail,review,payment,correction]=calls;
  const pageUrl=new URL(page.path,"https://fleettrack.example");
  assert.equal(pageUrl.pathname,"/api/phone/work-hours/page");
  assert.deepEqual(Object.fromEntries(pageUrl.searchParams),{limit:"25",beforeAt:at,beforeId:"shift"});
  assert.equal(detail.path,"/api/admin/work-hours/shift/details");
  assert.deepEqual([review,payment,correction].map(x=>[x.path,x.method,x.payload]),[
    ["/api/admin/work-hours/shift/review","POST",{startedAt:at,endedAt:at}],
    ["/api/admin/work-hours/shift/payment","POST",{reviewedAt:at,reference:"receipt"}],
    ["/api/admin/work-hours/shift","PUT",{startedAt:at,endedAt:at,reason:"correct"}],
  ]);
  assert.ok(calls.every(call=>call.authorization==="Bearer test-token"));
});

function row(scope,extra={}) {
  return renderToStaticMarkup(createElement(QueryClientProvider,{client:new QueryClient()},
    createElement(WorkHoursRow,{shift:{...shift,...extra},scope,busy:false,
      onCorrect:()=>{},onReview:()=>{},onPay:()=>{}})));
}

test("shift row shows status and lazy detail affordance without exposing admin actions to a driver",()=>{
  const driverRow=row(driver);
  assert.match(driverRow,/Awaiting review/);
  assert.match(driverRow,/GPS permission denied/);
  assert.match(driverRow,/Signal interruptions and corrections/);
  assert.doesNotMatch(driverRow,/Loading shift details|Correct hours|Mark reviewed/);
  assert.match(row(admin),/Mark reviewed/);
  assert.match(row(admin,{reviewed_at:at}),/Record completed payment/);
  assert.doesNotMatch(row(admin,{paid_at:at}),/Correct hours|Mark reviewed|Record completed payment/);
});

test("correction and payment editors remain distinct",()=>{
  const render=editor=>renderToStaticMarkup(createElement(WorkHoursForm,{editor,busy:false,onSave:()=>{},onCancel:()=>{}}));
  const correction=render({shift,kind:"correction"});
  assert.match(correction,/Save correction/);
  assert.match(correction,/datetime-local/);
  assert.doesNotMatch(correction,/Payment reference/);
  const payment=render({shift,kind:"payment",reviewedAt:at});
  assert.match(payment,/Payment reference/);
  assert.match(payment,/Save payment record/);
  assert.doesNotMatch(payment,/datetime-local/);
});
