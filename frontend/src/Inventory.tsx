import { type FormEvent, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";

type Item={id:number;sku:string;name:string;unit:string;minimumStock:number;serialized:boolean};
type Location={id:number;name:string;vehicleId:string|null};
type Vehicle={id:string;name:string};
type Snapshot={
  items:Item[];locations:Location[];vehicles:Vehicle[];
  balances:{itemId:number;locationId:number;quantity:number;averageCost:number|null}[];
  movements:{id:number;itemId:number;locationId:number;delta:number;balanceAfter:number;kind:string;
    actor:string;reason:string;unitCost:number|null;changedAt:string}[];
  vehicleCosts:{vehicleId:string;knownCost:number;unpricedMovements:number}[];
};

const money=new Intl.NumberFormat(undefined,{style:"currency",currency:"EUR"});
const units=new Intl.NumberFormat(undefined,{maximumFractionDigits:3});
const actionLabels:Record<string,string>={ENTRY:"Stock entry",CONSUME:"Consumption",ADJUST:"Stock count",
  TRANSFER_IN:"Transfer in",TRANSFER_OUT:"Transfer out",PURCHASE:"Purchase receipt",
  EQUIPMENT_IN:"Equipment in",EQUIPMENT_OUT:"Equipment out"};

export function InventoryStock({token}:{token:string}) {
  const client=useQueryClient();
  const key=["fleet-inventory",token];
  const query=useQuery({queryKey:key,queryFn:()=>api<Snapshot>("/admin/inventory",token)});
  const [edit,setEdit]=useState<Item|null>(null);
  const [operation,setOperation]=useState("ENTRY");
  const [locKind,setLocKind]=useState("depot");
  const [filter,setFilter]=useState("");
  const [search,setSearch]=useState("");
  const [busy,setBusy]=useState("");
  const [feedback,setFeedback]=useState<{error:boolean;message:string}>();
  async function submit(event:FormEvent<HTMLFormElement>, section:string, path:string,
      payload:(data:FormData)=>unknown, method="POST",done?:()=>void) {
    event.preventDefault();
    const form=event.currentTarget;
    setBusy(section);setFeedback(undefined);
    try {
      await api("/admin/inventory/"+path,token,{method,body:JSON.stringify(payload(new FormData(form)))});
      form.reset();done?.();
      await client.invalidateQueries({queryKey:key});
      setFeedback({error:false,message:section+" saved."});
    } catch (error) {
      setFeedback({error:true,message:(error as Error).message});
    } finally {setBusy("");}
  }
  if (!query.data) return <section className="panel inventory-body">
    {query.isError ? <><p className="error" role="alert">{query.error.message}</p><button onClick={()=>void query.refetch()}>Retry</button></>
      : <p role="status">Loading inventory…</p>}
  </section>;
  const {items,locations,balances,movements,vehicles,vehicleCosts}=query.data;
  const byItem=new Map(items.map(item=>[item.id,item]));
  const byLocation=new Map(locations.map(location=>[location.id,location]));
  const listed=items.filter(item=>`${item.name} ${item.sku}`.toLowerCase().includes(search.trim().toLowerCase()));
  const availableVehicles=vehicles.filter(vehicle=>!locations.some(location=>location.vehicleId===vehicle.id));
  const nonSerialized=items.filter(item=>!item.serialized);
  return <div className="inventory-layout">
    <section className="panel">
      <header className="panel-head"><strong>Stock by location</strong><span>{items.length} catalog items · {locations.length} locations</span></header>
      <div className="inventory-body">
        {feedback && <p className={feedback.error?"error":""} role={feedback.error?"alert":"status"}>{feedback.message}</p>}
        <div className="inventory-grid">
          <label>Search catalog<input value={search} onChange={e=>setSearch(e.target.value)} placeholder="Name or SKU" /></label>
          <label>Location<select value={filter} onChange={e=>setFilter(e.target.value)}><option value="">All locations</option>
            {locations.map(loc=><option key={loc.id} value={loc.id}>{loc.name} ({loc.vehicleId?"vehicle":"depot"})</option>)}
          </select></label>
        </div>
        {!listed.length && <p>{items.length ? "No items match your search." : "Create a catalog item to get started."}</p>}
        <div className="inventory-grid">
          {listed.map(item=>{
            const itemBalances=balances.filter(balance=>balance.itemId===item.id);
            const total=itemBalances.reduce((sum,balance)=>sum+balance.quantity,0);
            const shown=filter ? itemBalances.filter(balance=>balance.locationId===Number(filter)) : itemBalances;
            return <article className="inventory-card" key={item.id}>
              <header><div><strong>{item.name}</strong><p>{item.sku} · {item.serialized?"Serialized":"Bulk stock"}</p></div>
                <button type="button" disabled={!!busy} onClick={()=>setEdit(item)}>Edit</button>
              </header>
              <p>{units.format(filter ? shown[0]?.quantity??0 : total)} {item.unit} available
                {total+1e-8<item.minimumStock && <strong className="inventory-warning"> · Below minimum</strong>}
              </p>
              <ul>{shown.map(b=><li key={b.locationId}>{byLocation.get(b.locationId)?.name}: {units.format(b.quantity)}</li>)}</ul>
            </article>;
          })}
        </div>
      </div>
    </section>
    <div className="inventory-grid">
      <section className="panel">
        <header className="panel-head"><strong>{edit?"Edit catalog item":"New catalog item"}</strong></header>
        <form className="inventory-body inventory-form" key={edit?.id??"new"} onSubmit={e=>void submit(e,"Catalog item",
          edit?`items/${edit.id}`:"items",data=>({
            sku:data.get("sku"),name:data.get("name"),unit:data.get("unit"),
            minimumStock:Number(data.get("minimum")),serialized:edit?.serialized??data.has("serialized"),
          }),edit?"PUT":"POST",()=>setEdit(null))}>
          <div className="inventory-grid">
            <label>SKU<input required maxLength={48} name="sku" defaultValue={edit?.sku}/></label>
            <label>Item name<input required maxLength={120} name="name" defaultValue={edit?.name}/></label>
            <label>Unit of measure<input required maxLength={24} name="unit" placeholder="each, litre, box…" defaultValue={edit?.unit}/></label>
            <label>Minimum stock<input type="number" step={edit?.serialized?1:.001} min="0" required name="minimum" defaultValue={edit?.minimumStock??0}/></label>
          </div>
          {edit ? <p>{edit.serialized?"Tracked by serial number":"Tracked by quantity"}</p> :
            <label className="inventory-check"><input type="checkbox" name="serialized"/> Track individual serial numbers</label>}
          <div className="inventory-actions"><button className="primary" disabled={!!busy}>{edit?"Save changes":"Add item"}</button>
            {edit && <button type="button" onClick={()=>setEdit(null)}>Cancel</button>}</div>
        </form>
      </section>
      <section className="panel">
        <header className="panel-head"><strong>New location</strong></header>
        <form className="inventory-body inventory-form" onSubmit={e=>void submit(e,"Location","locations",
          data=>({name:data.get("name"),vehicleId:data.get("vehicle")}))}>
          <label>Location type<select value={locKind} onChange={e=>setLocKind(e.target.value)}>
            <option value="depot">Depot</option><option value="vehicle">Vehicle</option>
          </select></label>
          {locKind==="depot" ? <label>Depot name<input name="name" required maxLength={120}/></label> :
            <label>Vehicle<select name="vehicle" defaultValue="" required><option value="">Choose a vehicle</option>
              {availableVehicles.map(vehicle=><option key={vehicle.id} value={vehicle.id}>{vehicle.name}</option>)}
            </select></label>}
          {locKind==="vehicle" && !availableVehicles.length && <p>No unlinked real vehicles are available.</p>}
          <button className="primary" disabled={!!busy || (locKind==="vehicle" && !availableVehicles.length)}>Add location</button>
        </form>
      </section>
    </div>
    <section className="panel">
      <header className="panel-head"><strong>Record a stock movement</strong></header>
      <form className="inventory-body inventory-form" onSubmit={e=>void submit(e,"Stock movement","movements",data=>({
        kind:operation,itemId:Number(data.get("item")),locationId:Number(data.get("location")),
        destinationId:data.has("destination")?Number(data.get("destination")):null,quantity:Number(data.get("quantity")),
        unitCost:data.get("cost")?Number(data.get("cost")):null,reason:data.get("reason"),
      }))}>
        {(!nonSerialized.length || !locations.length) && <p>Add a bulk stock item and a location first. For serialized items, use Equipment.</p>}
        <div className="inventory-grid">
          <label>Movement type<select value={operation} onChange={e=>setOperation(e.target.value)}>
            <option value="ENTRY">Stock entry</option><option value="TRANSFER">Transfer</option>
            <option value="CONSUME">Consumption</option><option value="ADJUST">Stock count</option>
          </select></label>
          <label>Item<select name="item" required defaultValue=""><option value="">Choose an item</option>
            {nonSerialized.map(item=><option key={item.id} value={item.id}>{item.name} ({item.sku})</option>)}</select></label>
          <label>{operation==="TRANSFER"?"From location":"Location"}<select name="location" required defaultValue="">
            <option value="">Choose a location</option>{locations.map(loc=><option key={loc.id} value={loc.id}>{loc.name}</option>)}</select></label>
          {operation==="TRANSFER" && <label>To location<select name="destination" required defaultValue="">
            <option value="">Choose a destination</option>{locations.map(loc=><option key={loc.id} value={loc.id}>{loc.name}</option>)}</select></label>}
          <label>{operation==="ADJUST"?"Counted quantity":"Quantity"}<input name="quantity" type="number" required step=".001" min={operation==="ADJUST"?"0":".001"}/></label>
          {(operation==="ENTRY"||operation==="ADJUST")&&<label>Unit cost in EUR (optional)<input name="cost" type="number" step=".0001" min="0"/></label>}
          <label>Reason or reference<input name="reason" required maxLength={300}/></label>
        </div>
        <button className="primary" disabled={!!busy || !nonSerialized.length || !locations.length}>Save movement</button>
      </form>
    </section>
    <section className="panel">
      <header className="panel-head"><strong>Vehicle consumption costs</strong><span>Recorded inventory usage · all time</span></header>
      <div className="inventory-body">
        {vehicleCosts.length ? <ul>{vehicleCosts.map(cost=><li key={cost.vehicleId}>
          {vehicles.find(vehicle=>vehicle.id===cost.vehicleId)?.name??cost.vehicleId}: {money.format(cost.knownCost)} known
          {cost.unpricedMovements>0 && ` · ${cost.unpricedMovements} unpriced movements`}</li>)}</ul> :
          <p>Consumption from a vehicle stock location will appear here.</p>}
      </div>
    </section>
    <section className="panel">
      <header className="panel-head"><strong>Movement history</strong><span>Latest 100 records</span></header>
      <div className="inventory-body">
        {!movements.length ? <p>No movements recorded yet.</p> : <ul className="inventory-history">{movements
          .filter(m=>!filter||m.locationId===Number(filter)).map(m=><li key={m.id}>
          <strong>{actionLabels[m.kind]??m.kind} · {byItem.get(m.itemId)?.name} · {m.delta>0?"+":""}{units.format(m.delta)}</strong>
          <span>{byLocation.get(m.locationId)?.name} · balance {units.format(m.balanceAfter)} · {new Date(m.changedAt).toLocaleString()}</span>
          <span>{m.actor} · {m.reason}{m.unitCost!=null ? ` · ${money.format(m.unitCost)} per unit` : ""}</span>
        </li>)}</ul>}
      </div>
    </section>
  </div>;
}
