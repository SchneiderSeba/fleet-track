import { type FormEvent, useRef, useState } from "react";
import { api, ApiError } from "./api";
import { pendingMovement, rememberMovement, type MovementDraft } from "./inventoryMovementDraft";

type Item={id:number;sku:string;name:string;serialized:boolean};
type Location={id:number;name:string};
type Feedback={error:boolean;message:string};

export function StockMovementForm({token,scope,items,locations,busy,setBusy,setFeedback,refresh}:{
  token:string;scope:string;items:Item[];locations:Location[];busy:string;
  setBusy:(value:string)=>void;setFeedback:(value:Feedback|undefined)=>void;refresh:()=>Promise<unknown>;
}) {
  const [operation,setOperation]=useState("ENTRY");
  const [pending,setPending]=useState(()=>pendingMovement(scope));
  const [lastRejected,setLastRejected]=useState<MovementDraft>();
  const sending=useRef(false);
  const nonSerialized=items.filter(item=>!item.serialized);

  async function save(draft:MovementDraft) {
    if (busy || sending.current) return;
    sending.current=true;
    rememberMovement(scope,draft);setPending(draft);setLastRejected(undefined);
    setBusy("Stock movement");setFeedback(undefined);
    try {
      await api("/admin/inventory/movements",token,{method:"POST",body:JSON.stringify(draft)});
      rememberMovement(scope,null);setPending(undefined);setOperation("ENTRY");
      setFeedback({error:false,message:"Stock movement saved."});
      // Refresh failures must not convert a confirmed 204 into an uncertain write.
      await refresh().catch(()=>{});
    } catch (error) {
      // Business validation after the server's claim is definitive. Authentication,
      // transport and server failures cannot prove whether the earlier write committed.
      const rejected=error instanceof ApiError && [400,404,409].includes(error.status)
        && !error.message.includes("request ID was already used");
      if (rejected) {
        rememberMovement(scope,null);setPending(undefined);setLastRejected(draft);setOperation(draft.kind);
      }
      setFeedback({error:true,message:(error as Error).message+
        (rejected?"":" Retry the original movement to confirm its result.")});
    } finally {sending.current=false;setBusy("");}
  }

  async function submit(event:FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || sending.current || pending) return;
    const data=new FormData(event.currentTarget);
    await save({
      operationId:crypto.randomUUID(),kind:operation,itemId:Number(data.get("item")),
      locationId:Number(data.get("location")),
      destinationId:data.has("destination")?Number(data.get("destination")):null,
      quantity:String(data.get("quantity")),unitCost:data.get("cost")?String(data.get("cost")):null,
      reason:String(data.get("reason")),
    });
  }
  return (<section className="panel">
      <header className="panel-head"><strong>Record a stock movement</strong></header>
      {pending ? <div className="inventory-body inventory-form">
        <p role="status">{busy==="Stock movement"?"Waiting for server confirmation…":"The movement may already have been saved. Retry its original request before creating another movement."}</p>
        <p><strong>{pending.kind}</strong> · {items.find(i=>i.id===pending.itemId)?.name??pending.itemId} · {pending.quantity}
          · {locations.find(l=>l.id===pending.locationId)?.name??pending.locationId}
          {pending.destinationId!=null && ` → ${locations.find(l=>l.id===pending.destinationId)?.name??pending.destinationId}`}</p>
        {pending.unitCost!=null && <p>Unit cost: €{pending.unitCost}</p>}
        <p>Reason: {pending.reason}</p>
        <button type="button" className="primary" disabled={!!busy} onClick={()=>void save(pending)}>Retry movement confirmation</button>
      </div> : <form className="inventory-body inventory-form" onSubmit={e=>void submit(e)}>
        {(!nonSerialized.length || !locations.length) && <p>Add a bulk stock item and a location first. For serialized items, use Equipment.</p>}
        <fieldset disabled={!!busy} className="inventory-grid" style={{border:0,padding:0,margin:0,minWidth:0}}>
          <label>Movement type<select value={operation} onChange={e=>setOperation(e.target.value)}>
            <option value="ENTRY">Stock entry</option><option value="TRANSFER">Transfer</option>
            <option value="CONSUME">Consumption</option><option value="ADJUST">Stock count</option>
          </select></label>
          <label>Item<select name="item" required defaultValue={lastRejected?.itemId??""}><option value="">Choose an item</option>
            {nonSerialized.map(item=><option key={item.id} value={item.id}>{item.name} ({item.sku})</option>)}</select></label>
          <label>{operation==="TRANSFER"?"From location":"Location"}<select name="location" required defaultValue={lastRejected?.locationId??""}>
            <option value="">Choose a location</option>{locations.map(loc=><option key={loc.id} value={loc.id}>{loc.name}</option>)}</select></label>
          {operation==="TRANSFER" && <label>To location<select name="destination" required defaultValue={lastRejected?.destinationId??""}>
            <option value="">Choose a destination</option>{locations.map(loc=><option key={loc.id} value={loc.id}>{loc.name}</option>)}</select></label>}
          <label>{operation==="ADJUST"?"Counted quantity":"Quantity"}<input name="quantity" type="number" defaultValue={lastRejected?.quantity??""} required step=".001" min={operation==="ADJUST"?"0":".001"}/></label>
          {(operation==="ENTRY"||operation==="ADJUST")&&<label>Unit cost in EUR (optional)<input name="cost" type="number" defaultValue={lastRejected?.unitCost??""} step=".0001" min="0"/></label>}
          <label>Reason or reference<input name="reason" defaultValue={lastRejected?.reason??""} required maxLength={300}/></label>
        </fieldset>
        <button className="primary" disabled={!!busy || !nonSerialized.length || !locations.length}>Save movement</button>
      </form>}
    </section>);
}
