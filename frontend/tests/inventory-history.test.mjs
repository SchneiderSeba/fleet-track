import assert from "node:assert/strict";
import {after,test} from "node:test";
import {createElement} from "react";
import {renderToStaticMarkup} from "react-dom/server";
import {createServer} from "vite";

const server=await createServer({server:{middlewareMode:true,ws:false},appType:"custom",optimizeDeps:{noDiscovery:true,include:[]}});
after(()=>server.close());
const {fetchMovementPage,HistoryPageStatus}=await server.ssrLoadModule("/src/InventoryHistory.tsx");

test("location and exact bigint cursor reach server, including cancellation",async(t)=>{
  const original=globalThis.fetch;
  const calls=[];
  globalThis.fetch=async(path,options)=>{
    calls.push({path,auth:options.headers.get("Authorization"),signal:options.signal});
    return new Response(JSON.stringify({items:[],nextBeforeId:null}));
  };
  t.after(()=>{globalThis.fetch=original;});
  const signal=new AbortController().signal;
  await fetchMovementPage("secret","44","9223372036854775806",signal);
  await fetchMovementPage("secret","");
  assert.equal(calls[0].path,"/api/admin/inventory/movements/page?limit=25&locationId=44&beforeId=9223372036854775806");
  assert.equal(calls[0].signal,signal);
  assert.equal(calls[1].path,"/api/admin/inventory/movements/page?limit=25");
  assert.ok(calls.every(c=>c.auth==="Bearer secret"));
});

test("empty, failed and loading states cannot be confused",()=>{
  const render=props=>renderToStaticMarkup(createElement(HistoryPageStatus,{pending:false,retry:()=>{},...props}));
  assert.match(render({data:{items:[],nextBeforeId:null}}),/No movements recorded/);
  assert.match(render({error:"503"}),/History unavailable/);
  assert.doesNotMatch(render({error:"503"}),/No movements recorded/);
  assert.match(render({error:"503",data:{items:[],nextBeforeId:null}}),/last confirmed records/);
  assert.match(render({pending:true}),/Loading movement history/);
});
