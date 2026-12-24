import assert from "node:assert/strict";
import {after,test} from "node:test";
import {createElement} from "react";
import {renderToStaticMarkup} from "react-dom/server";
import {createServer} from "vite";

const server=await createServer({server:{middlewareMode:true,ws:false},appType:"custom",optimizeDeps:{noDiscovery:true,include:[]}});
after(()=>server.close());
const {fetchPurchasePage,initialPurchaseFilters,pendingPurchaseReceipt,rememberPurchaseReceipt,legacyPurchaseReceipt,receiptRejected}=await server.ssrLoadModule("/src/purchaseOrders.ts");
const {PurchasePageStatus}=await server.ssrLoadModule("/src/PurchasingPanel.tsx");
const {ApiError}=await server.ssrLoadModule("/src/api.ts");

test("all filters, exact cursor, bearer and cancellation go to the server",async t=>{
  const original=globalThis.fetch;
  const calls=[];
  globalThis.fetch=async(path,options)=>{
    calls.push({path,auth:options.headers.get("Authorization"),signal:options.signal});
    return new Response(JSON.stringify({items:[],nextBeforeId:null,totalCount:0,pendingCount:0,receivedCount:0}));
  };
  t.after(()=>{globalThis.fetch=original;});
  const signal=new AbortController().signal;
  await fetchPurchasePage("demo",{status:"received",supplier:"7",from:"2030-01-02",to:"2030-01-03",search:" #4 "},"9223372036854775806",signal);
  await fetchPurchasePage("demo",initialPurchaseFilters);
  assert.equal(calls[0].path,"/api/admin/purchasing/orders/page?status=received&limit=25&supplierId=7&from=2030-01-02&to=2030-01-03&search=%234&beforeId=9223372036854775806");
  assert.equal(calls[0].signal,signal);
  assert.equal(calls[1].path,"/api/admin/purchasing/orders/page?status=pending&limit=25");
  assert.ok(calls.every(c=>c.auth==="Bearer demo"));
});

test("unknown counts on error, exact filtered counts on success and explicit staleness",()=>{
  const render=props=>renderToStaticMarkup(createElement(PurchasePageStatus,{pending:false,retry:()=>{},...props}));
  const page={items:[],nextBeforeId:null,totalCount:12,pendingCount:215,receivedCount:12};
  assert.match(render({data:page}),/12 matching · 215 pending · 12 fully received/);
  assert.match(render({error:"503"}),/Orders unavailable/);
  assert.doesNotMatch(render({error:"503"}),/0 matching/);
  assert.match(render({data:page,error:"503"}),/last confirmed; refresh failed/);
  assert.match(render({pending:true}),/Loading purchase orders/);
});

test("uncertain receipt remains independently retryable across pages and isolated accounts",t=>{
  const storage=new Map();
  const original=globalThis.sessionStorage;
  Object.defineProperty(globalThis,"sessionStorage",{configurable:true,value:{getItem:k=>storage.get(k)??null,
    setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)}});
  t.after(()=>Object.defineProperty(globalThis,"sessionStorage",{configurable:true,value:original}));
  const draft={orderId:17,operationId:"uuid",quantity:"2.000"};
  rememberPurchaseReceipt("demo-17",draft);
  assert.deepEqual(pendingPurchaseReceipt("demo-17"),draft);
  assert.equal(pendingPurchaseReceipt("another"),undefined);
  assert.equal(receiptRejected(new ApiError(503,"Unavailable")),false);
  assert.equal(receiptRejected(new ApiError(404,"Request failed (404)")),false);
  assert.equal(receiptRejected(new ApiError(409,"The delivery exceeds this order's outstanding quantity.")),true);
  storage.set("fleettrack:purchase-receipt:17",JSON.stringify({operationId:"prior",quantity:"2"}));
  assert.deepEqual(legacyPurchaseReceipt(17),{orderId:17,operationId:"prior",quantity:"2"});
  rememberPurchaseReceipt("demo-17",null,17);
  assert.equal(pendingPurchaseReceipt("demo-17"),undefined);
  assert.equal(legacyPurchaseReceipt(17),undefined);
});
