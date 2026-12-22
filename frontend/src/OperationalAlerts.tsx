import { FormEvent, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";
import { Icon } from "./Icon";
import { InventoryAlerts } from "./PurchasingPanel";
import {AlertPager,AlertPageStatus,useAlertPage,type AlertStatus} from "./alertPages";

type Rules = {offlineSeconds:number;gpsLossSeconds:number;deviationMeters:number;deviationSeconds:number};
type Kind = "OFFLINE"|"GPS_LOST"|"OFF_ROUTE";
type Incident = {id:string;kind:Kind;deviceName:string;vehicleId:string;vehicleName:string;tripId:string|null;
  openedAt:string;lastValidAt:string|null;acknowledgedAt:string|null;acknowledgedBy:string|null;
  closedAt:string|null;closedReason:"RECOVERED"|"MONITORING_ENDED"|null};
const categories:Record<Kind,string> = {OFFLINE:"Device offline",GPS_LOST:"GPS signal lost",OFF_ROUTE:"Sustained route deviation"};
const fields: {key:keyof Rules;label:string;min:number;max:number}[] = [
  {key:"offlineSeconds",label:"Device offline (seconds)",min:15,max:600},
  {key:"gpsLossSeconds",label:"GPS loss (seconds)",min:5,max:600},
  {key:"deviationMeters",label:"Route corridor (metres)",min:25,max:2000},
  {key:"deviationSeconds",label:"Time outside corridor (seconds)",min:10,max:300}
];
const date=(value:string|null)=>value ? new Date(value).toLocaleString() : "No recorded fix";
function duration(from:string,to:string|null,now:number) {
  const seconds=Math.max(0,Math.floor(((to ? Date.parse(to) : now)-Date.parse(from))/1000));
  return seconds<60 ? `${seconds}s` : seconds<3600 ? `${Math.floor(seconds/60)}m ${seconds%60}s` :
    `${Math.floor(seconds/3600)}h ${Math.floor(seconds%3600/60)}m`;
}

export function OperationalAlerts({token,openVehicle,openTrip,hasVehicle}:{token:string;
    openVehicle:(id:string)=>void;openTrip:(id:string)=>void;hasVehicle:(id:string)=>boolean}) {
  const [filter,setFilter]=useState<AlertStatus>("all");
  return <OperationalAlertList key={token+":"+filter} token={token} openVehicle={openVehicle}
    openTrip={openTrip} hasVehicle={hasVehicle} filter={filter} setFilter={setFilter} />;
}
function OperationalAlertList({token,openVehicle,openTrip,hasVehicle,filter,setFilter}:{
  token:string;openVehicle:(id:string)=>void;openTrip:(id:string)=>void;hasVehicle:(id:string)=>boolean;
  filter:AlertStatus;setFilter:(filter:AlertStatus)=>void}) {
  const client=useQueryClient();
  const key=["operational-incidents",token], ruleKey=["operational-alert-rules",token];
  const page=useAlertPage<Incident>("/admin/alerts",token,filter,key[0]);
  const incidents=page.query;
  const rules=useQuery({queryKey:ruleKey,queryFn:()=>api<Rules>("/admin/alerts/rules",token)});
  const [editing,setEditing]=useState(false);
  const [busy,setBusy]=useState("");
  const [feedback,setFeedback]=useState<{error:boolean;text:string}>();
  const visible=incidents.data?.items??[];
  const now=incidents.dataUpdatedAt || Date.now();
  async function saveRules(event:FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data=new FormData(event.currentTarget);
    const values=Object.fromEntries(fields.map(({key})=>[key,Number(data.get(key))]));
    setBusy("rules");setFeedback(undefined);
    try {
      await api("/admin/alerts/rules",token,{method:"PUT",body:JSON.stringify(values)});
      await client.invalidateQueries({queryKey:ruleKey});
      setEditing(false);setFeedback({error:false,text:"Thresholds saved."});
    } catch (error) {setFeedback({error:true,text:(error as Error).message});}
    finally {setBusy("");}
  }
  async function acknowledge(id:string) {
    setBusy(id);setFeedback(undefined);
    try {
      await api(`/admin/alerts/${id}/acknowledge`,token,{method:"POST"});
      setFeedback({error:false,text:"Incident acknowledged. It stays open until the condition clears."});
    } catch (error) {setFeedback({error:true,text:(error as Error).message});}
    finally {await client.invalidateQueries({queryKey:key});setBusy("");}
  }

  return <section className="panel alerts-panel" aria-label="Operational alerts">
    <div className="panel-head wrap">
      <div><h2>Operational alerts</h2><p>Review and acknowledge incidents. Recovery is recorded automatically.</p></div>
      <button className="secondary" disabled={!rules.data || Boolean(busy)} onClick={()=>{
        setFeedback(undefined);setEditing(!editing);
      }}>{editing?"Hide thresholds":"Configure thresholds"}</button>
    </div>
    {rules.isError && <p className="empty error" role="alert">{rules.error.message}</p>}
    {editing && rules.data && <form className="settings alerts-rules" onSubmit={saveRules}>
      {fields.map(({key,label,min,max})=><label key={key}>{label}
        <input required name={key} type="number" step={1} min={min} max={max} defaultValue={rules.data[key]} />
        <small>{min}–{max}</small>
      </label>)}
      <div className="form-buttons"><button className="primary" disabled={Boolean(busy)}>Save thresholds</button>
        <button type="button" className="secondary" disabled={Boolean(busy)} onClick={()=>setEditing(false)}>Cancel</button></div>
    </form>}
    <div className="alerts-filters">
      <label>Incident status<select disabled={Boolean(busy)||editing} value={filter} onChange={event=>setFilter(event.target.value as AlertStatus)}>
        <option value="all">All incidents</option><option value="open">Open</option><option value="closed">Closed</option>
      </select></label>
      <AlertPageStatus data={incidents.data} error={incidents.error?.message} pending={incidents.isPending}
        retry={()=>void incidents.refetch()} />
    </div>
    {feedback && <p className={`empty ${feedback.error?"error":""}`} role={feedback.error?"alert":"status"}>{feedback.text}</p>}
    {!incidents.isPending&&!incidents.isError&&!visible.length && <p className="empty">No incidents to show.</p>}
    <div className="alerts-grid">{visible.map(i=><article className="incident-card" key={i.id}>
      <div className="incident-title"><Icon name="alert" /><h3>{categories[i.kind]}</h3>
        <span className={`status ${i.closedReason==="RECOVERED"?"online":i.closedAt?"":"offline"}`}>
          {i.closedReason==="RECOVERED"?"Recovered":i.closedAt?"Monitoring ended":"Open"}
        </span></div>
      <p className="incident-vehicle"><strong>{i.vehicleName}</strong> · {i.deviceName}</p>
      <dl>
        <dt>Opened</dt><dd>{date(i.openedAt)}</dd>
        <dt>Duration</dt><dd>{duration(i.openedAt,i.closedAt,now)}</dd>
        <dt>Last valid GPS</dt><dd>{date(i.lastValidAt)}</dd>
        {i.closedAt && <><dt>Closed</dt><dd>{date(i.closedAt)}</dd></>}
        {i.acknowledgedAt && <><dt>Acknowledged</dt><dd>{i.acknowledgedBy} · {date(i.acknowledgedAt)}</dd></>}
      </dl>
      <div className="form-buttons">
        {!i.closedAt && !i.acknowledgedAt && <button className="primary" disabled={Boolean(busy)}
          onClick={()=>void acknowledge(i.id)}>Acknowledge</button>}
        {hasVehicle(i.vehicleId) && <button className="secondary" onClick={()=>openVehicle(i.vehicleId)}>Open vehicle</button>}
        {i.tripId && <button className="secondary" onClick={()=>openTrip(i.tripId!)}>Open trip</button>}
      </div>
    </article>)}</div>
    <AlertPager page={page} label="Operational incident pages" />
    <InventoryAlerts token={token} filter={filter} />
  </section>;
}
