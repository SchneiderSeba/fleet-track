import {AlertPager,AlertPageStatus,useAlertPage,type AlertStatus} from "./alertPages";
import { FormEvent, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, ApiError } from "./api";

type Option = {id:number;name:string};
type Options = {suppliers:Option[];items:(Option & {unit:string})[];locations:Option[]};
type Order = {id:number;supplier:string;item:string;unit:string;location:string;
  ordered:number;received:number;unitCost:number;expectedDate:string};
type Alert = {id:string;itemName:string;quantity:number;minimumStock:number;
  openedAt:string;acknowledgedAt:string|null;closedAt:string|null};
const date=(v:string)=>new Date(v).toLocaleString();
const amount=new Intl.NumberFormat(undefined,{maximumFractionDigits:3});
const money=new Intl.NumberFormat(undefined,{style:"currency",currency:"EUR",maximumFractionDigits:4});
const request=(data:unknown):RequestInit=>({method:"POST",body:JSON.stringify(data)});

export function PurchasingPanel({token}:{token:string}) {
  const client=useQueryClient();
  const optionsKey=["purchasing-options",token], ordersKey=["purchasing-orders",token];
  const options=useQuery({queryKey:optionsKey,queryFn:()=>api<Options>("/admin/purchasing/options",token)});
  const orders=useQuery({queryKey:ordersKey,queryFn:()=>api<Order[]>("/admin/purchasing/orders",token)});
  const [busy,setBusy]=useState(false);
  const [notice,setNotice]=useState<{error:boolean;text:string}>();
  const receipts=useRef(new Map<number,{operationId:string;quantity:string}>());
  const storageKey=(id:number)=>`fleettrack:purchase-receipt:${id}`;
  function pendingReceipt(id:number) {
    const current=receipts.current.get(id);
    if (current) return current;
    try {
      const value=JSON.parse(sessionStorage.getItem(storageKey(id))??"null");
      if (typeof value?.operationId==="string" && typeof value.quantity==="string")
        return value as {operationId:string;quantity:string};
    } catch { /* Session storage may not be available. */ }
  }
  function saveReceipt(id:number,value:{operationId:string;quantity:string}|null) {
    if (value) receipts.current.set(id,value); else receipts.current.delete(id);
    try {
      if (value) sessionStorage.setItem(storageKey(id),JSON.stringify(value));
      else sessionStorage.removeItem(storageKey(id));
    } catch { /* In-memory retries still reuse the same request ID. */ }
  }

  async function submit(event:FormEvent<HTMLFormElement>,path:string,build:(form:FormData)=>unknown,success:string,order?:Order) {
    event.preventDefault();
    if (busy) return;
    const element=event.currentTarget;
    const form=new FormData(element);
    if (order) {
      const pending=pendingReceipt(order.id);
      if (pending && pending.quantity!==form.get("quantity")) {
        setNotice({error:true,text:"Retry the original quantity first. Its delivery confirmation might have already been saved."});
        return;
      }
    }
    setBusy(true);setNotice(undefined);
    try {
      await api(path,token,request(build(form)));
      if(order) saveReceipt(order.id,null);
      element.reset();
      await Promise.all([client.invalidateQueries({queryKey:optionsKey}),client.invalidateQueries({queryKey:ordersKey})]);
      setNotice({error:false,text:success});
    } catch (error) {
      if(order && error instanceof ApiError && [400,404,409].includes(error.status)) saveReceipt(order.id,null);
      setNotice({error:true,text:(error as Error).message});
    } finally {setBusy(false);}
  }
  const opts=options.data;
  return <section className="panel" aria-label="Purchasing">
    <div className="panel-head"><div><h2>Purchasing</h2><p>Manage suppliers, orders and partial deliveries.</p></div></div>
    {notice&&<p className={notice.error?"empty error":"empty"} role={notice.error?"alert":"status"}>{notice.text}</p>}
    <form className="settings alerts-rules" onSubmit={e=>void submit(e,"/admin/purchasing/suppliers",data=>({
      name:data.get("name"),contact:data.get("contact")}),"Supplier added.")}>
      <h3>Add supplier</h3>
      <label>Supplier name<input name="name" required maxLength={120}/></label>
      <label>Contact (optional)<input name="contact" maxLength={200}/></label>
      <div className="form-buttons"><button className="primary" disabled={busy}>Add supplier</button></div>
    </form>
    {options.isError && <p className="empty error" role="alert">{options.error.message}</p>}
    {opts && <form className="settings alerts-rules" onSubmit={e=>void submit(e,"/admin/purchasing/orders",data=>({
      supplierId:Number(data.get("supplier")),itemId:Number(data.get("item")),locationId:Number(data.get("location")),
      quantity:String(data.get("quantity")),unitCost:String(data.get("cost")),expectedDate:data.get("date")}),"Purchase order created.")}>
      <h3>New purchase order</h3>
      <label>Supplier<select name="supplier" defaultValue="" required><option value="" disabled>Select supplier</option>
        {opts.suppliers.map(x=><option key={x.id} value={x.id}>{x.name}</option>)}</select></label>
      <label>Stock item<select name="item" defaultValue="" required><option value="" disabled>Select item</option>
        {opts.items.map(x=><option key={x.id} value={x.id}>{x.name} ({x.unit})</option>)}</select></label>
      <label>Receive at<select name="location" defaultValue="" required><option value="" disabled>Select location</option>
        {opts.locations.map(x=><option key={x.id} value={x.id}>{x.name}</option>)}</select></label>
      <label>Quantity<input name="quantity" type="number" step="0.001" min="0.001" required /></label>
      <label>Unit price (EUR)<input name="cost" type="number" step="0.0001" min="0" required /></label>
      <label>Expected delivery<input name="date" type="date" required /></label>
      {(!opts.suppliers.length||!opts.items.length||!opts.locations.length)&&<p>Create a supplier, non-serialized stock item and location first.</p>}
      <div className="form-buttons"><button className="primary" disabled={busy||!opts.suppliers.length||!opts.items.length||!opts.locations.length}>Create order</button></div>
    </form>}
    {orders.isError && <p className="empty error" role="alert">{orders.error.message}</p>}
    {orders.isPending && <p className="empty" role="status">Loading purchase orders…</p>}
    {orders.data?.length===0 && <p className="empty">No orders yet.</p>}
    <div className="alerts-grid">{orders.data?.map(order=>{
      const remaining=Math.round((order.ordered-order.received)*1000)/1000;
      const pending=pendingReceipt(order.id);
      return <article className="incident-card" key={order.id}>
        <h3>#{order.id} · {order.item}</h3>
        <dl><dt>Supplier</dt><dd>{order.supplier}</dd><dt>Deliver to</dt><dd>{order.location}</dd>
          <dt>Expected</dt><dd>{order.expectedDate}</dd><dt>Unit price</dt><dd>{money.format(order.unitCost)}</dd>
          <dt>Received</dt><dd>{amount.format(order.received)} / {amount.format(order.ordered)} {order.unit}</dd>
          <dt>Remaining</dt><dd>{amount.format(remaining)} {order.unit}</dd></dl>
        {remaining>0||pending?<form onSubmit={e=>void submit(e,`/admin/purchasing/orders/${order.id}/receipts`,data=>{
          const quantity=String(data.get("quantity"));
          const pending=pendingReceipt(order.id)??{operationId:crypto.randomUUID(),quantity};
          saveReceipt(order.id,pending);
          return pending;
        },"Delivery recorded.",order)}>
          <label>Quantity received<input name="quantity" type="number" required min="0.001" step="0.001" max={pending?Number(pending.quantity):remaining} defaultValue={pending?.quantity} readOnly={!!pending}/></label>
          <div className="form-buttons"><button className="primary" disabled={busy}>{pending?"Retry confirmation":"Confirm delivery"}</button></div>
        </form>:<span className="status online">Fully received</span>}
      </article>;
    })}</div>
  </section>;
}

export function InventoryAlerts({token,filter}:{token:string;filter:AlertStatus}) {
  const client=useQueryClient();
  const key=["inventory-alerts",token];
  const page=useAlertPage<Alert>("/admin/alerts/inventory",token,filter,key[0]);
  const alerts=page.query;
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState("");
  const data=alerts.data?.items;
  async function acknowledge(id:string) {
    setBusy(true);setError("");
    try {
      await api(`/admin/alerts/inventory/${id}/acknowledge`,token,{method:"POST"});
    } catch (e) {setError((e as Error).message);}
    finally {await client.invalidateQueries({queryKey:key});setBusy(false);}
  }
  return <section aria-label="Inventory alerts">
    <div className="panel-head"><div><h2>Inventory alerts</h2><p>Low stock across the organization’s locations.</p></div></div>
    <AlertPageStatus data={alerts.data} error={alerts.error?.message} pending={alerts.isPending} retry={()=>void alerts.refetch()} />
    {error&&<p className="empty error" role="alert">{error}</p>}
    {!alerts.isError&&data?.length===0&&<p className="empty">No stock incidents to show.</p>}
    <div className="alerts-grid">{data?.map(a=><article className="incident-card" key={a.id}>
      <div className="incident-title"><h3>Low stock · {a.itemName}</h3>
        <span className={`status ${a.closedAt?"online":"offline"}`}>{a.closedAt?"Recovered":"Open"}</span></div>
      <dl><dt>Available / minimum</dt><dd>{amount.format(a.quantity)} / {amount.format(a.minimumStock)}</dd>
        <dt>Opened</dt><dd>{date(a.openedAt)}</dd>
        {a.acknowledgedAt&&<><dt>Acknowledged</dt><dd>{date(a.acknowledgedAt)}</dd></>}
        {a.closedAt&&<><dt>Recovered</dt><dd>{date(a.closedAt)}</dd></>}</dl>
      {!a.acknowledgedAt&&!a.closedAt&&<div className="form-buttons">
        <button className="primary" disabled={busy} onClick={()=>void acknowledge(a.id)}>Acknowledge</button></div>}
    </article>)}</div>
    <AlertPager page={page} label="Inventory incident pages" />
  </section>;
}
