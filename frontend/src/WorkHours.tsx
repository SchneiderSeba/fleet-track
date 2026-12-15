import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { api } from "./api";
type Shift = {id:string; driver_name:string; started_at:string; ended_at:string|null; seconds:number;
 interruptions:{last_signal:string; resumed_at:string; seconds:number}[];
 corrections:{id:number; reason:string; created_at:string; old_start:string; old_end:string|null; new_start:string; new_end:string}[]};
const stamp=(value:string|null)=>value?new Date(value).toLocaleString():"Open";
const duration=(seconds:number)=>`${Math.floor(seconds/3600)}h ${Math.floor(seconds%3600/60)}m`;
export function WorkHours({token,admin=false}:{token:string;admin?:boolean}) {
 const path=admin?"/admin/work-hours":"/phone/work-hours";
 const query=useQuery({queryKey:["work-hours",admin],queryFn:()=>api<Shift[]>(path,token),refetchInterval:15000});
 const [edit,setEdit]=useState<Shift>(); const [error,setError]=useState(""); const [busy,setBusy]=useState(false);
 return <section className="panel"><div className="panel-head"><h2>{admin?"Driver work hours":"My work hours"}</h2></div>
 <p className="empty">Start sharing GPS opens your shift. Stop sharing closes it. Signal interruptions do not reduce work hours. Latest 200 shifts.</p>
 {query.isPending&&<p className="empty">Loading work hours…</p>}
 {(query.isError||error)&&<p className="error" role="alert">{error||query.error?.message}</p>}
 {query.data?.length===0&&<p className="empty">No shifts recorded yet.</p>}
 {query.data?.map(s=><div className="work-shift" key={s.id}><strong>{s.driver_name} · {duration(s.seconds)}</strong>
 <p>{stamp(s.started_at)} — {stamp(s.ended_at)}</p>
 {s.interruptions.length>0&&<details><summary>{s.interruptions.length} signal interruptions (over 60 seconds)</summary>{s.interruptions.map((gap,i)=><p key={i}>{stamp(gap.last_signal)} — {stamp(gap.resumed_at)} · {duration(gap.seconds)}</p>)}</details>}
 {s.corrections.length>0&&<details><summary>Correction history ({s.corrections.length})</summary>{s.corrections.map(c=><p key={c.id}>{stamp(c.created_at)} · {c.reason}<br/>{stamp(c.old_start)} — {stamp(c.old_end)} → {stamp(c.new_start)} — {stamp(c.new_end)}</p>)}</details>}
 {admin&&<button className="secondary" onClick={()=>setEdit(s)}>Correct hours</button>}</div>)}
 {edit&&<form className="settings" onSubmit={async e=>{e.preventDefault();const f=new FormData(e.currentTarget);setBusy(true);setError("");try{
 await api(path+"/"+edit.id,token,{method:"PUT",body:JSON.stringify({startedAt:new Date(String(f.get("start"))).toISOString(),endedAt:new Date(String(f.get("end"))).toISOString(),reason:f.get("reason")})});setEdit(undefined);await query.refetch();
 }catch(e){setError((e as Error).message)}finally{setBusy(false)}}}>
 <label>Start (local time)<input name="start" type="datetime-local" required defaultValue={local(edit.started_at)}/></label>
 <label>End (local time)<input name="end" type="datetime-local" required defaultValue={local(edit.ended_at??new Date().toISOString())}/></label>
 <label>Reason<input name="reason" required maxLength={2000}/></label><button className="primary" disabled={busy}>Save correction</button><button type="button" className="secondary" onClick={()=>setEdit(undefined)}>Cancel</button>
 </form>}
 </section>;
}
function local(value:string){const d=new Date(value);return new Date(d.getTime()-d.getTimezoneOffset()*60000).toISOString().slice(0,16)}
