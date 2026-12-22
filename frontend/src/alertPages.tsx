import {useState} from "react";
import {useQuery} from "@tanstack/react-query";
import {api} from "./api";

export type AlertStatus="all"|"open"|"closed";
type Cursor={openedAt:string;id:string};
type AlertPage<T>={items:T[];next:Cursor|null;openCount:number};
export function fetchAlertPage<T>(path:string,token:string,status:AlertStatus,cursor?:Cursor,signal?:AbortSignal) {
  const params=new URLSearchParams({status,limit:"25"});
  if (cursor) {
    params.set("beforeAt",cursor.openedAt);
    params.set("beforeId",cursor.id);
  }
  return api<AlertPage<T>>(`${path}/page?${params}`,token,{signal});
}
export function useAlertPage<T>(path:string,token:string,status:AlertStatus,key:string) {
  const [history,setHistory]=useState<Cursor[]>([]);
  const cursor=history.at(-1);
  const query=useQuery({queryKey:[key,token,status,cursor],
    queryFn:({signal})=>fetchAlertPage<T>(path,token,status,cursor,signal),
    refetchInterval:5000,refetchIntervalInBackground:false});
  return {query,history,next:()=>{const next=query.data?.next;if(next)setHistory(old=>[...old,next]);},
    previous:()=>setHistory(old=>old.slice(0,-1)),first:()=>setHistory([])};
}
export function AlertPager({page,label}:{page:ReturnType<typeof useAlertPage<unknown>>;label:string}) {
  const {query,history,next,previous,first}=page;
  return <div className="form-buttons" aria-label={label}>
    <button className="secondary" disabled={!history.length} onClick={first}>First</button>
    <button className="secondary" disabled={!history.length} onClick={previous}>Previous</button>
    <span>Page {history.length+1}</span>
    <button className="secondary" disabled={!query.data?.next || query.isFetching || query.isError} onClick={next}>Next</button>
  </div>;
}
export function AlertPageStatus({data,error,pending,retry}:{data?:{openCount:number;items:unknown[]};error?:string;pending:boolean;retry:()=>void}) {
  return <>
    <span>{error ? data ? `${data.openCount} open (last confirmed; refresh failed)` : "Open count unavailable" :
      data ? `${data.openCount} open · ${data.items.length} shown` : "Loading open count…"}</span>
    {error && <p className="empty error" role="alert">{error} <button className="secondary" onClick={retry}>Retry</button></p>}
    {pending && !error && <p className="empty" role="status">Loading incidents…</p>}
  </>;
}
