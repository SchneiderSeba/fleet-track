import assert from "node:assert/strict";
import {after,test} from "node:test";
import {createElement} from "react";
import {renderToStaticMarkup} from "react-dom/server";
import {createServer} from "vite";

const server=await createServer({server:{middlewareMode:true,ws:false},appType:"custom",optimizeDeps:{noDiscovery:true,include:[]}});
after(()=>server.close());
const {fetchAlertPage,AlertPageStatus}=await server.ssrLoadModule("/src/alertPages.tsx");

test("status and precise cursor go to the server for both alert sources",async(t)=>{
  const original=globalThis.fetch;
  const calls=[];
  globalThis.fetch=async(path,options)=>{
    calls.push({path,auth:options.headers.get("Authorization")});
    return new Response(JSON.stringify({items:[],next:null,openCount:205}));
  };
  t.after(()=>{globalThis.fetch=original;});
  const cursor={openedAt:"2026-01-01T10:00:00.123456Z",id:"a"};
  const page=await fetchAlertPage("/admin/alerts","secret","closed",cursor);
  await fetchAlertPage("/admin/alerts/inventory","secret","open");
  assert.equal(page.openCount,205);
  const first=new URL(calls[0].path,"https://fleettrack.example");
  assert.equal(first.pathname,"/api/admin/alerts/page");
  assert.deepEqual(Object.fromEntries(first.searchParams),{status:"closed",limit:"25",beforeAt:cursor.openedAt,beforeId:"a"});
  assert.equal(calls[1].path,"/api/admin/alerts/inventory/page?status=open&limit=25");
  assert.ok(calls.every(c=>c.auth==="Bearer secret"));
});

test("shows exact count, explicit unavailable and last-confirmed states",()=>{
  const render=props=>renderToStaticMarkup(createElement(AlertPageStatus,{pending:false,retry:()=>{},...props}));
  assert.match(render({data:{items:[{}],openCount:205}}),/205 open · 1 shown/);
  assert.match(render({data:{items:[],openCount:205},error:"Connection lost"}),/205 open \(last confirmed; refresh failed\)/);
  assert.match(render({error:"Connection lost"}),/Open count unavailable/);
  assert.match(render({pending:true}),/Loading open count/);
});
