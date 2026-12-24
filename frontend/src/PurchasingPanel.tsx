import {AlertPager,AlertPageStatus,useAlertPage,type AlertStatus} from "./alertPages";
import { FormEvent, useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";
import {fetchPurchasePage,initialPurchaseFilters,legacyPurchaseReceipt,pendingPurchaseReceipt,rememberPurchaseReceipt,receiptRejected,
  type Order, type OrderPage, type PurchaseFilters, type PurchaseStatus, type ReceiptDraft} from "./purchaseOrders";

type Option = {id:number;name:string};
type Options = {suppliers:Option[];items:(Option & {unit:string})[];locations:Option[]};
type Alert = {id:string;itemName:string;quantity:number;minimumStock:number;
  openedAt:string;acknowledgedAt:string|null;closedAt:string|null};
const date=(v:string)=>new Date(v).toLocaleString();
const amount=new Intl.NumberFormat(undefined,{maximumFractionDigits:3});
const money=new Intl.NumberFormat(undefined,{style:"currency",currency:"EUR",maximumFractionDigits:4});
const request=(data:unknown):RequestInit=>({method:"POST",body:JSON.stringify(data)});

export function PurchasePageStatus({data,error,pending,retry}:{data?:OrderPage;error?:string;pending:boolean;retry:()=>void}) {
  return <>
    {data && <p className="empty" role="status">{data.totalCount} matching · {data.pendingCount} pending · {data.receivedCount} fully received
      {error?" (last confirmed; refresh failed)":""}</p>}
    {error && <p className="empty error" role="alert">{data?"Refresh failed. Showing last confirmed orders. ":"Orders unavailable. "}{error} <button type="button" onClick={retry}>Retry</button></p>}
    {pending && !error && <p className="empty" role="status">Loading purchase orders…</p>}
  </>;
}

export function PurchasingPanel({token,scope}:{token:string;scope:string}) {
  const client=useQueryClient();
  const optionsKey=["purchasing-options",token], ordersKey=["purchasing-orders",token];
  const options=useQuery({queryKey:optionsKey,queryFn:()=>api<Options>("/admin/purchasing/options",token)});
  const [filters,setFilters]=useState<PurchaseFilters>(initialPurchaseFilters);
  const [draftFilters,setDraftFilters]=useState<PurchaseFilters>(initialPurchaseFilters);
  const [history,setHistory]=useState<string[]>([]);
  const cursor=history.at(-1);
  const orders=useQuery({queryKey:[...ordersKey,filters,cursor],queryFn:({signal})=>fetchPurchasePage(token,filters,cursor,signal),retry:false});
  const [busy,setBusy]=useState(false);
  const sending=useRef(false);
  const [notice,setNotice]=useState<{error:boolean;text:string;orderId?:number}>();
  const [pending,setPending]=useState(()=>pendingPurchaseReceipt(scope));
  // A receipt can empty the last page of a pending filter. Move to the
  // preceding cursor only after the new page has been confirmed.
  useEffect(()=>{
    if (history.length && !orders.isFetching && !orders.isError && orders.data?.items.length===0)
      setHistory(old=>orders.data?.totalCount===0?[]:old.slice(0,-1));
  },[history,orders.data,orders.isFetching,orders.isError]);

  function applyFilters(next:PurchaseFilters) {
    setFilters(next);setDraftFilters(next);setHistory([]);
  }
  function showOrder(id:number) {
    applyFilters({...initialPurchaseFilters,status:"all",search:"#"+id});
  }
  function updateFilter<K extends keyof PurchaseFilters>(key:K,value:PurchaseFilters[K]) {
    setDraftFilters(old=>({...old,[key]:value}));
  }

  async function submit(event:FormEvent<HTMLFormElement>,path:string,build:(form:FormData)=>unknown,success:string) {
    event.preventDefault();
    if (sending.current) return;
    const element=event.currentTarget;
    const form=new FormData(element);
    sending.current=true;setBusy(true);setNotice(undefined);
    try {
      const result=await api<number>(path,token,request(build(form)));
      element.reset();
      if(path.endsWith("/orders")) applyFilters(initialPurchaseFilters);
      setNotice({error:false,text:success,orderId:path.endsWith("/orders")?result:undefined});
      await Promise.all([client.invalidateQueries({queryKey:optionsKey}),client.invalidateQueries({queryKey:ordersKey})]).catch(()=>{});
    } catch (error) {
      setNotice({error:true,text:(error as Error).message});
    } finally {sending.current=false;setBusy(false);}
  }
  async function sendReceipt(draft:ReceiptDraft) {
    if (sending.current) return;
    sending.current=true;setBusy(true);setNotice(undefined);
    rememberPurchaseReceipt(scope,draft);setPending(draft);
    try {
      await api(`/admin/purchasing/orders/${draft.orderId}/receipts`,token,request({
        operationId:draft.operationId,quantity:draft.quantity,
      }));
      rememberPurchaseReceipt(scope,null,draft.orderId);setPending(undefined);
      setNotice({error:false,text:"Delivery recorded.",orderId:draft.orderId});
      await Promise.all([client.invalidateQueries({queryKey:ordersKey}),
        client.invalidateQueries({queryKey:["fleet-inventory",token]})]).catch(()=>{});
    } catch (error) {
      const rejected=receiptRejected(error);
      if (rejected) {rememberPurchaseReceipt(scope,null,draft.orderId);setPending(undefined);}
      setNotice({error:true,text:(error as Error).message+(rejected?"":" Retry the original delivery to confirm its result.")});
    } finally {sending.current=false;setBusy(false);}
  }
  async function receive(event:FormEvent<HTMLFormElement>,order:Order,legacy?:ReceiptDraft) {
    event.preventDefault();
    if (pending || sending.current) return;
    const form=event.currentTarget;
    const draft=legacy??{orderId:order.id,operationId:crypto.randomUUID(),quantity:String(new FormData(form).get("quantity"))};
    form.reset();
    await sendReceipt(draft);
  }
  const opts=options.data;
  return <section className="panel" aria-label="Purchasing">
    <div className="panel-head"><div><h2>Purchasing</h2><p>Manage suppliers, orders and partial deliveries.</p></div></div>
    {notice&&<p className={notice.error?"empty error":"empty"} role={notice.error?"alert":"status"}>{notice.text}
      {notice.orderId!==undefined && <> <button type="button" onClick={()=>showOrder(notice.orderId!)}>View order #{notice.orderId}</button></>}</p>}
    {pending && <div className="settings alerts-rules" role="status">
      <strong>Delivery confirmation pending</strong>
      <p>Order #{pending.orderId} · {pending.quantity}. Retry this original request before recording another delivery, even if the order is no longer on the current page.</p>
      <button type="button" className="primary" disabled={busy} onClick={()=>void sendReceipt(pending)}>Retry delivery confirmation</button>
    </div>}
    <form className="settings alerts-rules" onSubmit={e=>void submit(e,"/admin/purchasing/suppliers",data=>({
      name:data.get("name"),contact:data.get("contact")}),"Supplier added.")}>
      <h3>Add supplier</h3>
      <label>Supplier name<input name="name" required maxLength={120}/></label>
      <label>Contact (optional)<input name="contact" maxLength={200}/></label>
      <div className="form-buttons"><button className="primary" disabled={busy}>Add supplier</button></div>
    </form>
    {options.isError && <p className="empty error" role="alert">{options.error.message} <button type="button" onClick={()=>void options.refetch()}>Retry options</button></p>}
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
    <form className="settings alerts-rules" aria-label="Purchase order filters" onSubmit={e=>{e.preventDefault();applyFilters(draftFilters);}}>
      <h3>Purchase orders</h3>
      <label>Status<select value={draftFilters.status} onChange={e=>updateFilter("status",e.target.value as PurchaseStatus)}>
        <option value="pending">Pending / partially received</option><option value="received">Fully received</option><option value="all">All orders</option>
      </select></label>
      <label>Filter by supplier<select value={draftFilters.supplier} onChange={e=>updateFilter("supplier",e.target.value)}>
        <option value="">All suppliers</option>{opts?.suppliers.map(s=><option key={s.id} value={s.id}>{s.name}</option>)}
      </select></label>
      <label>Expected from<input type="date" value={draftFilters.from} max={draftFilters.to||undefined} onChange={e=>updateFilter("from",e.target.value)}/></label>
      <label>Expected to<input type="date" value={draftFilters.to} min={draftFilters.from||undefined} onChange={e=>updateFilter("to",e.target.value)}/></label>
      <label>Search orders<input value={draftFilters.search} maxLength={120} placeholder="#123, item, SKU, supplier or location" onChange={e=>updateFilter("search",e.target.value)}/></label>
      <div className="form-buttons"><button className="primary" type="submit">Apply filters</button>
        <button type="button" onClick={()=>applyFilters(initialPurchaseFilters)}>Reset filters</button></div>
    </form>
    <PurchasePageStatus data={orders.data} error={orders.error?.message} pending={orders.isPending} retry={()=>void orders.refetch()}/>
    {!orders.isError && orders.data?.items.length===0 && <p className="empty">No orders match the selected filters.</p>}
    <div className="alerts-grid">{orders.data?.items.map(order=>{
      const remaining=Math.round((order.ordered-order.received)*1000)/1000;
      const legacy=legacyPurchaseReceipt(order.id);
      return <article className="incident-card" key={order.id}>
        <h3>#{order.id} · {order.item}</h3>
        <dl><dt>Supplier</dt><dd>{order.supplier}</dd><dt>Deliver to</dt><dd>{order.location}</dd>
          <dt>Expected</dt><dd>{order.expectedDate}</dd><dt>Unit price</dt><dd>{money.format(order.unitCost)}</dd>
          <dt>Received</dt><dd>{amount.format(order.received)} / {amount.format(order.ordered)} {order.unit}</dd>
          <dt>Remaining</dt><dd>{amount.format(remaining)} {order.unit}</dd></dl>
        {remaining>0||legacy?<form onSubmit={e=>void receive(e,order,legacy)}>
          <label>Quantity received<input name="quantity" type="number" required min="0.001" step="0.001" max={legacy?Number(legacy.quantity):remaining}
            defaultValue={legacy?.quantity} readOnly={!!legacy} disabled={!!pending}/></label>
          <div className="form-buttons"><button className="primary" disabled={busy||!!pending||orders.isFetching||orders.isError}>{legacy?"Retry confirmation":"Confirm delivery"}</button></div>
        </form>:<span className="status online">Fully received</span>}
      </article>;
    })}</div>
    <div className="form-buttons" aria-label="Purchase order pages">
      <button type="button" disabled={!history.length} onClick={()=>setHistory([])}>First</button>
      <button type="button" disabled={!history.length} onClick={()=>setHistory(old=>old.slice(0,-1))}>Previous</button>
      <span>Page {history.length+1}</span>
      <button type="button" disabled={!orders.data?.nextBeforeId||orders.isFetching||orders.isError}
        onClick={()=>{const next=orders.data?.nextBeforeId;if(next)setHistory(old=>[...old,next]);}}>Next</button>
    </div>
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
