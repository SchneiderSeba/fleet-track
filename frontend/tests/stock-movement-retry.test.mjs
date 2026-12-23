import assert from "node:assert/strict";
import {after,test} from "node:test";
import {createElement} from "react";
import {renderToStaticMarkup} from "react-dom/server";
import {createServer} from "vite";

const server=await createServer({server:{middlewareMode:true,ws:false},appType:"custom",optimizeDeps:{noDiscovery:true,include:[]}});
after(()=>server.close());
const {pendingMovement,rememberMovement,movementRejected}=await server.ssrLoadModule("/src/inventoryMovementDraft.ts");
const {StockMovementForm}=await server.ssrLoadModule("/src/StockMovementForm.tsx");

test("stores the exact pending payload only for its own organization/account and clears on confirmation",()=>{
  const scope=JSON.stringify(["demo",1]),other=JSON.stringify(["external",1]);
  const draft={operationId:"4ebefe1a-ae82-4d0d-b563-ce8854f369b5",kind:"TRANSFER",itemId:1,locationId:2,
    destinationId:3,quantity:"1.001",unitCost:null,reason:"stock transfer"};
  const entries=new Map();
  globalThis.sessionStorage={getItem:k=>entries.get(k)??null,setItem:(k,v)=>entries.set(k,v),removeItem:k=>entries.delete(k)};
  rememberMovement(scope,draft);
  assert.deepEqual(pendingMovement(scope),draft);
  assert.equal(pendingMovement(other),undefined);
  assert.equal(pendingMovement(JSON.stringify(["demo",2])),undefined);
  assert.equal(JSON.stringify(JSON.parse([...entries.values()][0])),JSON.stringify(draft));
  const html=renderToStaticMarkup(createElement(StockMovementForm,{token:"test",scope,items:[],
    locations:[],busy:"",setBusy(){},setFeedback(){},refresh(){return Promise.resolve()}}));
  assert.match(html,/Retry movement confirmation/);
  assert.match(html,/1\.001/);
  assert.doesNotMatch(html,/Save movement/);
  rememberMovement(scope,null);
  assert.equal(pendingMovement(scope),undefined);
  assert.equal(entries.size,0);
  delete globalThis.sessionStorage;
});


test("old backend or generic gateway errors cannot erase an uncertain movement",async()=>{
  const {ApiError}=await server.ssrLoadModule("/src/api.ts");
  assert.equal(movementRejected(new ApiError(404,"Request failed (404)")),false);
  assert.equal(movementRejected(new ApiError(404,"Not Found")),false);
  assert.equal(movementRejected(new ApiError(401,"Sign-in required. Check your credentials.")),false);
  assert.equal(movementRejected(new ApiError(409,"This movement request ID was already used with a different payload or account.")),false);
  assert.equal(movementRejected(new ApiError(409,"Not enough stock at this location.")),true);
});
