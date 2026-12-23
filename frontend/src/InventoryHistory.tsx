import {useState} from "react";
import {useQuery} from "@tanstack/react-query";
import {api} from "./api";

type Named={id:number;name:string};
type Movement={id:number;itemId:number;locationId:number;delta:number;balanceAfter:number;kind:string;
  actor:string;reason:string;unitCost:number|null;changedAt:string};
type MovementPage={items:Movement[];nextBeforeId:string|null};

const money=new Intl.NumberFormat(undefined,{style:"currency",currency:"EUR"});
const units=new Intl.NumberFormat(undefined,{maximumFractionDigits:3});
const actionLabels:Record<string,string>={ENTRY:"Stock entry",CONSUME:"Consumption",ADJUST:"Stock count",
  TRANSFER_IN:"Transfer in",TRANSFER_OUT:"Transfer out",PURCHASE:"Purchase receipt",
  EQUIPMENT_IN:"Equipment in",EQUIPMENT_OUT:"Equipment out"};

export function fetchMovementPage(token:string,location:string,cursor?:string,signal?:AbortSignal) {
  const params=new URLSearchParams({limit:"25"});
  if (location) params.set("locationId",location);
  if (cursor) params.set("beforeId",cursor);
  return api<MovementPage>(`/admin/inventory/movements/page?${params}`,token,{signal});
}

export function HistoryPageStatus({data,error,pending,retry}:{data?:MovementPage;error?:string;pending:boolean;retry:()=>void}) {
  return <>
    {error && <p className="error" role="alert">{data?"Refresh failed. Showing last confirmed records. ":"History unavailable. "}{error} <button type="button" onClick={retry}>Retry</button></p>}
    {pending && !error && <p role="status">Loading movement history…</p>}
    {!error && data && !data.items.length && <p>No movements recorded for this selection.</p>}
  </>;
}

export function InventoryHistory({token,location,items,locations}:{token:string;location:string;items:Named[];locations:Named[]}) {
  const [history,setHistory]=useState<string[]>([]);
  const cursor=history.at(-1);
  // Same prefix as the stock query so successful writes invalidate both.
  const query=useQuery({queryKey:["fleet-inventory",token,"movements",location,cursor],
    queryFn:({signal})=>fetchMovementPage(token,location,cursor,signal),retry:false});
  const byItem=new Map(items.map(item=>[item.id,item.name]));
  const byLocation=new Map(locations.map(loc=>[loc.id,loc.name]));
  return <section className="panel" aria-label="Movement history">
    <header className="panel-head"><strong>Movement history</strong><span>25 records per page · {byLocation.get(Number(location))??"All locations"}</span></header>
    <div className="inventory-body">
      <HistoryPageStatus data={query.data} error={query.error?.message} pending={query.isPending} retry={()=>void query.refetch()}/>
      {query.data?.items.length ? <ul className="inventory-history">{query.data.items.map(m=><li key={m.id}>
        <strong>{actionLabels[m.kind]??m.kind} · {byItem.get(m.itemId)??m.itemId} · {m.delta>0?"+":""}{units.format(m.delta)}</strong>
        <span>{byLocation.get(m.locationId)??m.locationId} · balance {units.format(m.balanceAfter)} · {new Date(m.changedAt).toLocaleString()}</span>
        <span>{m.actor} · {m.reason}{m.unitCost!=null ? ` · ${money.format(m.unitCost)} per unit` : ""}</span>
      </li>)}</ul> : null}
      <div className="form-buttons" aria-label="Movement history pages">
        <button type="button" className="secondary" disabled={!history.length} onClick={()=>setHistory([])}>First</button>
        <button type="button" className="secondary" disabled={!history.length} onClick={()=>setHistory(old=>old.slice(0,-1))}>Previous</button>
        <span>Page {history.length+1}</span>
        <button type="button" className="secondary" disabled={!query.data?.nextBeforeId||query.isFetching||query.isError}
          onClick={()=>{const next=query.data?.nextBeforeId;if(next)setHistory(old=>[...old,next]);}}>Next</button>
      </div>
    </div>
  </section>;
}
