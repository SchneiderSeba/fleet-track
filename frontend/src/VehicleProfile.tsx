import { type FormEvent, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, ApiError } from "./api";
import { AdminPhoto } from "./AdminPhoto";
import { FleetRecordAdmin } from "./FleetRecords";
import { pendingProfile, rememberProfile, type ProfileDraft } from "./vehicleProfileDraft";

type Vehicle={id:string;name:string;registration?:string;make?:string;model?:string;fleetName?:string;driverName?:string;cardPhotoRevision?:string};
type Technical={revision:number;modelYear?:number;vin?:string;fuelType?:string;transmission?:string;engine?:string;consumptionLph?:number;notes?:string};
type Odometer={id:string;readingOn:string;kilometres:number;note:string;actorId:number;recordedAt:string};
type Part={id:string;installedOn:string;name:string;reference?:string;quantity:number;unit:string;notes?:string;actorId:number;recordedAt:string};
type Plan={id:string;revision:number;title:string;intervalDays?:number;intervalKm?:number;nextDueOn?:string;nextDueKm?:number;active:boolean;status:"OVERDUE"|"DUE"|"UNKNOWN"|"UPCOMING"|"INACTIVE"};
type Completion={id:string;title:string;completedOn:string;odometerKm?:number;note:string;actorId:number;recordedAt:string};
type Profile={vehicle:Vehicle;technical:Technical;currentOdometer?:Odometer;today:string;plans:Plan[]};
type Page<T>={rows:T[];hasNext:boolean;page:number};
type Period="DAY"|"WEEK"|"MONTH";
type Window={from:string;to:string};
type Reading={window:Window;observedKm:number|null;classifiedIntervals:number;observedSeconds:number;skippedIntervals:number;containsSimulated:boolean};
type Comparison={period:Period;current:Reading;previous:Reading;changeKm:number|null;changePercent:number|null};
type Statistics={timeZone:string;asOf:string;comparisons:Comparison[]};
const numeric=(n:number|null|undefined,precision=3)=>n==null?"Unknown":new Intl.NumberFormat("en-IE",{maximumFractionDigits:precision}).format(n);
const fmtDate=(date:string)=>new Intl.DateTimeFormat("en-IE",{timeZone:"Europe/Dublin",dateStyle:"medium",timeStyle:"short"}).format(new Date(date));
const field=(d:FormData,name:string)=>String(d.get(name)??"").trim();
const optional=(d:FormData,name:string)=>field(d,name)||null;
const numberField=(d:FormData,name:string)=>field(d,name)?Number(field(d,name)):null;
const statusLabel:Record<Plan["status"],string>={OVERDUE:"Overdue",DUE:"Due",UNKNOWN:"Mileage status unknown",UPCOMING:"Upcoming",INACTIVE:"Inactive"};

function Feedback({error,retry}:{error:Error;retry:()=>void}) {
  return <p role="alert" className="empty error">{error.message} <button type="button" className="secondary" onClick={retry}>Retry</button></p>;
}
function Definition({rows}:{rows:[string,string|number|null|undefined][]}) {
  return <dl className="fleet-details">{rows.map(([key,value])=><div key={key}><dt>{key}</dt><dd>{value??"Not set"}</dd></div>)}</dl>;
}
function StatisticsPanel({token,path,queryKey}:{token:string;path:string;queryKey:readonly unknown[]}) {
  const [period,setPeriod]=useState<Period>("WEEK");
  const stats=useQuery({queryKey:[...queryKey,"statistics"],queryFn:()=>api<Statistics>(path+"/statistics",token),retry:false,staleTime:60_000});
  const comparison=stats.data?.comparisons.find(c=>c.period===period);
  const max=Math.max(comparison?.current.observedKm??0,comparison?.previous.observedKm??0,1);
  return <section className="vehicle-section panel">
    <header className="panel-head wrap"><h3>Distance statistics</h3><div className="form-buttons">
      {(["DAY","WEEK","MONTH"] as const).map(value=><button type="button" key={value} aria-pressed={period===value}
        className={period===value?"primary":"secondary"} onClick={()=>setPeriod(value)}>{value==="DAY"?"Day":value==="WEEK"?"Week":"Month"}</button>)}
      <button type="button" className="secondary" disabled={stats.isFetching} onClick={()=>void stats.refetch()}>Refresh</button></div></header>
    <div className="vehicle-section-body">
      <p className="vehicle-help">Observed GPS only. Compares this period with the same elapsed part of the previous period in Europe/Dublin. Excludes estimated paths, signal gaps and unclassified intervals; these are not odometer totals.</p>
      {stats.isPending&&<p role="status">Loading distance statistics…</p>}
      {stats.isError&&<Feedback error={stats.error} retry={()=>void stats.refetch()}/>}
      {stats.isError&&comparison&&<p className="error">Showing the last confirmed comparison, not current figures.</p>}
      {comparison&&stats.data&&<>
        <div className="vehicle-stat-grid">
          {([["Current",comparison.current],["Previous",comparison.previous]] as const).map(([label,reading])=><article key={label} className="vehicle-stat">
            <h4>{label} {period.toLowerCase()}</h4><strong>{reading.observedKm==null?"No classified GPS":`${numeric(reading.observedKm)} km`}</strong>
            <div className="vehicle-stat-track" aria-hidden="true"><div style={{width:`${(reading.observedKm??0)/max*100}%`}}/></div>
            <small>{fmtDate(reading.window.from)} – {fmtDate(reading.window.to)}</small>
            <small>{reading.classifiedIntervals} classified intervals · {numeric(reading.observedSeconds/60,1)} min observed</small>
            {reading.skippedIntervals>0&&<small>{reading.skippedIntervals} unclassified/gap intervals excluded</small>}
            {reading.containsSimulated&&<small className="status offline">Contains simulated GPS</small>}
          </article>)}
          <article className="vehicle-stat"><h4>Change in observed distance</h4>
            <strong>{comparison.changeKm==null?"Not comparable":`${comparison.changeKm>0?"+":""}${numeric(comparison.changeKm)} km`}</strong>
            <span>{comparison.changePercent==null?"Percentage unavailable":`${comparison.changePercent>0?"+":""}${numeric(comparison.changePercent,1)}%`}</span>
            <small>Different GPS coverage can affect comparisons.</small>
          </article>
        </div><small>Calculated {fmtDate(stats.data.asOf)} · {stats.data.timeZone}</small>
      </>}
    </div>
  </section>;
}

function History<T extends {id:string}>({title,token,path,queryKey,render}:{title:string;token:string;path:string;queryKey:readonly unknown[];render:(row:T)=>React.ReactNode}) {
  const [page,setPage]=useState(0);
  const data=useQuery({queryKey:[...queryKey,path,page],queryFn:()=>api<Page<T>>(path+`?page=${page}`,token),retry:false});
  return <div className="vehicle-history">
    <h4>{title}</h4>
    {data.isPending&&<p role="status">Loading history…</p>}
    {data.isError&&<Feedback error={data.error} retry={()=>void data.refetch()}/>}
    {data.isError&&data.data&&<p className="error">Last confirmed page; refresh to get current records.</p>}
    {data.data&&(!data.data.rows.length?<p className="empty">{page?"No more records on this page.":"No records yet."}</p>:
      <ul className="vehicle-history-list">{data.data.rows.map(row=><li key={row.id}>{render(row)}</li>)}</ul>)}
    <div className="form-buttons"><button type="button" className="secondary" disabled={!page||data.isFetching} onClick={()=>setPage(v=>v-1)}>Previous</button>
      <span>Page {page+1}</span><button type="button" className="secondary" disabled={!data.data?.hasNext||data.isFetching||data.isError} onClick={()=>setPage(v=>v+1)}>Next</button></div>
  </div>;
}

export function VehicleProfile({token,scope,vehicleId,close}:{token:string;scope:string;vehicleId:string;close:()=>void}) {
  const key=["vehicle-profile",scope,vehicleId] as const;
  const path="/admin/vehicles/"+encodeURIComponent(vehicleId)+"/profile";
  const draftScope=JSON.stringify([scope,vehicleId]);
  const client=useQueryClient();
  const data=useQuery({queryKey:key,queryFn:()=>api<Profile>(path,token),retry:false,refetchInterval:60_000,staleTime:20_000});
  const [pending,setPending]=useState(()=>pendingProfile(draftScope));
  const [busy,setBusy]=useState(false);
  const sending=useRef(false);
  const [feedback,setFeedback]=useState<{error:boolean;message:string}>();
  const [tech,setTech]=useState<Technical>();
  const [showOdometer,setShowOdometer]=useState(false);
  const [showPart,setShowPart]=useState(false);
  const [planEdit,setPlanEdit]=useState<Plan|"new">();
  const [completion,setCompletion]=useState<Plan>();
  const [documents,setDocuments]=useState(false);
  const writable=data.isSuccess&&!data.isFetching&&!busy&&!pending;
  const profile=data.data;

  function resetEditors() {
    setTech(undefined);setShowOdometer(false);setShowPart(false);setPlanEdit(undefined);setCompletion(undefined);
  }
  async function send(draft:ProfileDraft) {
    if(sending.current) return;
    sending.current=true;rememberProfile(draftScope,draft);setPending(draft);setBusy(true);setFeedback(undefined);
    try {
      await api(path+draft.suffix,token,{method:"PUT",body:JSON.stringify(draft.body)});
      rememberProfile(draftScope,null);setPending(undefined);resetEditors();
      setFeedback({error:false,message:draft.description+" saved."});
      await client.invalidateQueries({queryKey:key}).catch(()=>undefined);
    } catch(error) {
      // Explicit validation/version conflicts do not create another write. Review refreshed state before a new operation.
      const definitive=error instanceof ApiError&&[400,409].includes(error.status);
      if(definitive) {rememberProfile(draftScope,null);setPending(undefined);void data.refetch();}
      setFeedback({error:true,message:(error as Error).message+(definitive?" Review the current record before trying again.":" The request may have committed; retry the original request.")});
    } finally {sending.current=false;setBusy(false);}
  }
  function submit(e:FormEvent<HTMLFormElement>,suffix:string,description:string,body:(d:FormData)=>Record<string,unknown>) {
    e.preventDefault();if(!writable||sending.current)return;
    void send({suffix,description,body:body(new FormData(e.currentTarget))});
  }
  const plan=typeof planEdit==="object"?planEdit:undefined;

  return <div className="vehicle-profile-view">
    <header className="panel-head wrap vehicle-profile-header">
      <div><button type="button" className="secondary" disabled={busy} onClick={close}>← Back to vehicles</button>
        <h2>{profile?.vehicle.name??"Vehicle profile"}</h2><small>Technical profile · {vehicleId}</small></div>
      <button type="button" className="secondary" disabled={data.isFetching||busy} onClick={()=>void data.refetch()}>Refresh profile</button>
    </header>
    {pending&&<aside className="vehicle-section vehicle-section-body" role="status">
      <strong>Awaiting confirmation: {pending.description}</strong>
      <p>Retry the original request before recording another operation for this vehicle. Leaving this view keeps it on this tab.</p>
      <button type="button" className="primary" disabled={busy} onClick={()=>void send(pending)}>Retry original request</button>
    </aside>}
    {feedback&&<p role={feedback.error?"alert":"status"} className={feedback.error?"error vehicle-feedback":"vehicle-feedback"}>{feedback.message}</p>}
    {data.isPending&&<p role="status" className="empty">Loading vehicle profile…</p>}
    {data.isError&&<Feedback error={data.error} retry={()=>void data.refetch()}/>}
    {profile&&<>
      {data.isError&&<p className="error">Last confirmed vehicle details. Editing is unavailable until refresh succeeds.</p>}
      <section className="vehicle-section panel">
        <header className="panel-head wrap"><h3>Technical details</h3><button type="button" className="secondary" disabled={!writable||!!tech}
          onClick={()=>{resetEditors();setTech(profile.technical);}}>Edit technical details</button></header>
        <div className="vehicle-section-body vehicle-technical">
          <AdminPhoto path={`/admin/vehicles/${encodeURIComponent(vehicleId)}/photo`} revision={profile.vehicle.cardPhotoRevision} token={token} icon="truck"/>
          <Definition rows={[["Registration",profile.vehicle.registration],["Make",profile.vehicle.make],["Model",profile.vehicle.model],
            ["Fleet",profile.vehicle.fleetName],["Driver",profile.vehicle.driverName],["Model year",profile.technical.modelYear],["VIN / chassis",profile.technical.vin],
            ["Fuel type",profile.technical.fuelType],["Transmission",profile.technical.transmission],["Engine",profile.technical.engine],
            ["Fuel consumption / hour",profile.technical.consumptionLph==null?null:`${numeric(profile.technical.consumptionLph)} L/h`],["Notes",profile.technical.notes]]}/>
        </div>
        <p className="vehicle-help vehicle-section-body">Consumption is a configured rate in litres per hour, not measured fuel use. No engine-run hours are inferred from GPS or driver shifts.</p>
        {tech&&<form className="vehicle-edit-form" onSubmit={e=>submit(e,"/technical","Technical details",d=>({
          revision:tech.revision,modelYear:numberField(d,"modelYear"),vin:optional(d,"vin"),fuelType:optional(d,"fuelType"),
          transmission:optional(d,"transmission"),engine:optional(d,"engine"),consumptionLph:numberField(d,"consumptionLph"),notes:optional(d,"notes")
        }))}>
          <label>Model year<input name="modelYear" type="number" min="1886" max={Number(profile.today.slice(0,4))+1} defaultValue={tech.modelYear??""}/></label>
          <label>VIN / chassis<input name="vin" maxLength={32} defaultValue={tech.vin??""}/></label>
          <label>Fuel type<input name="fuelType" maxLength={30} defaultValue={tech.fuelType??""}/></label>
          <label>Transmission<input name="transmission" maxLength={40} defaultValue={tech.transmission??""}/></label>
          <label>Engine<input name="engine" maxLength={80} defaultValue={tech.engine??""}/></label>
          <label>Fuel consumption (L/h)<input name="consumptionLph" type="number" min=".001" max="99999.999" step=".001" defaultValue={tech.consumptionLph??""}/></label>
          <label>Technical notes<textarea name="notes" maxLength={1000} defaultValue={tech.notes??""}/></label>
          <div className="form-buttons"><button className="primary" disabled={!writable}>Save technical details</button>
            <button type="button" className="secondary" disabled={busy||!!pending} onClick={()=>setTech(undefined)}>Cancel</button></div>
        </form>}
      </section>
      <StatisticsPanel token={token} path={path} queryKey={key}/>
      <section className="vehicle-section panel">
        <header className="panel-head wrap"><h3>Confirmed odometer</h3><button type="button" className="secondary" disabled={!writable||showOdometer}
          onClick={()=>{resetEditors();setShowOdometer(true);}}>Record odometer</button></header>
        <div className="vehicle-section-body"><strong className="vehicle-emphasis">{profile.currentOdometer?`${numeric(profile.currentOdometer.kilometres)} km`:"Not recorded"}</strong>
          {profile.currentOdometer&&<p>Last reading: {profile.currentOdometer.readingOn} · {profile.currentOdometer.note}</p>}
          <p className="vehicle-help">Enter an observed dashboard reading. It is not calculated from incomplete GPS history.</p></div>
        {showOdometer&&<form className="vehicle-edit-form" onSubmit={e=>submit(e,"/odometer/"+crypto.randomUUID(),"Odometer reading",d=>({
          readingOn:field(d,"readingOn"),kilometres:numberField(d,"kilometres"),note:field(d,"note")
        }))}>
          <label>Reading date<input name="readingOn" type="date" min={profile.currentOdometer?.readingOn??"1900-01-01"} max={profile.today} defaultValue={profile.today} required/></label>
          <label>Odometer (km)<input name="kilometres" type="number" min={profile.currentOdometer?.kilometres??0} max="999999999.999" step=".001" required/></label>
          <label>Reading source / note<input name="note" maxLength={300} required placeholder="Dashboard reading"/></label>
          <div className="form-buttons"><button className="primary" disabled={!writable}>Save reading</button><button type="button" className="secondary" disabled={busy||!!pending} onClick={()=>setShowOdometer(false)}>Cancel</button></div>
        </form>}
        <History<Odometer> title="Odometer history" token={token} path={path+"/odometer"} queryKey={key} render={r=><>
          <strong>{numeric(r.kilometres)} km</strong><span>{r.readingOn} · {r.note}</span><small>Recorded by account #{r.actorId} · {fmtDate(r.recordedAt)}</small></>}/>
      </section>
      <section className="vehicle-section panel">
        <header className="panel-head wrap"><h3>Installed parts</h3><button type="button" className="secondary" disabled={!writable||showPart}
          onClick={()=>{resetEditors();setShowPart(true);}}>Record installation</button></header>
        <p className="vehicle-help vehicle-section-body">Installation history only. This does not deduct warehouse stock or create a stock movement.</p>
        {showPart&&<form className="vehicle-edit-form" onSubmit={e=>submit(e,"/parts/"+crypto.randomUUID(),"Part installation",d=>({
          installedOn:field(d,"installedOn"),name:field(d,"name"),reference:optional(d,"reference"),quantity:numberField(d,"quantity"),unit:field(d,"unit"),notes:optional(d,"notes")
        }))}>
          <label>Installed date<input name="installedOn" type="date" min="1900-01-01" max={profile.today} defaultValue={profile.today} required/></label>
          <label>Part name<input name="name" required maxLength={120}/></label>
          <label>Reference / SKU<input name="reference" maxLength={100}/></label>
          <label>Quantity<input name="quantity" type="number" min=".001" step=".001" max="999999999.999" defaultValue="1" required/></label>
          <label>Unit<input name="unit" maxLength={30} defaultValue="unit" required/></label>
          <label>Notes<textarea name="notes" maxLength={500}/></label>
          <div className="form-buttons"><button className="primary" disabled={!writable}>Save installation</button><button type="button" className="secondary" disabled={busy||!!pending} onClick={()=>setShowPart(false)}>Cancel</button></div>
        </form>}
        <History<Part> title="Installation history" token={token} path={path+"/parts"} queryKey={key} render={r=><>
          <strong>{r.name} · {numeric(r.quantity)} {r.unit}</strong><span>{r.installedOn}{r.reference&&" · "+r.reference}</span>
          {r.notes&&<span>{r.notes}</span>}<small>Recorded by account #{r.actorId} · {fmtDate(r.recordedAt)}</small></>}/>
      </section>
      <section className="vehicle-section panel">
        <header className="panel-head wrap"><h3>Preventive maintenance</h3><button type="button" className="secondary" disabled={!writable||!!planEdit}
          onClick={()=>{resetEditors();setPlanEdit("new");}}>Add service plan</button></header>
        <div className="vehicle-section-body">
          <p className="vehicle-help">Set date and/or kilometre intervals. Either threshold can make a service due. Mileage status is unknown without a current confirmed reading. Recording service advances both configured due values.</p>
          {!profile.plans.length&&<p>No maintenance plans yet.</p>}
          <div className="vehicle-plan-grid">{profile.plans.map(p=><article className="vehicle-stat" key={p.id}>
            <h4>{p.title}</h4><span className={`status ${p.status==="OVERDUE"||p.status==="DUE"?"offline":p.status==="UPCOMING"?"online":""}`}>{statusLabel[p.status]}</span>
            <Definition rows={[["Next due date",p.nextDueOn],["Next due (km)",p.nextDueKm==null?null:numeric(p.nextDueKm)],
              ["Interval (days)",p.intervalDays],["Interval (km)",p.intervalKm==null?null:numeric(p.intervalKm)]]}/>
            <div className="form-buttons"><button type="button" className="secondary" disabled={!writable}
              onClick={()=>{resetEditors();setPlanEdit(p);}}>Edit plan</button>
              {p.active&&<button type="button" className="primary" disabled={!writable||(p.intervalKm!=null&&profile.currentOdometer?.readingOn!==profile.today)}
                onClick={()=>{resetEditors();setCompletion(p);}}>Record service completed</button>}</div>
            {p.active&&p.intervalKm!=null&&profile.currentOdometer?.readingOn!==profile.today&&<small>Record today's confirmed odometer first.</small>}
          </article>)}</div>
        </div>
        {planEdit&&<form key={plan?.id??"new"} className="vehicle-edit-form" onSubmit={e=>submit(e,"/maintenance/"+(plan?.id??crypto.randomUUID()),"Maintenance plan",d=>({
          revision:plan?.revision??0,title:field(d,"title"),intervalDays:numberField(d,"intervalDays"),intervalKm:numberField(d,"intervalKm"),
          nextDueOn:optional(d,"nextDueOn"),nextDueKm:numberField(d,"nextDueKm"),active:field(d,"active")==="true"
        }))}>
          <label>Service name<input name="title" maxLength={120} required defaultValue={plan?.title??""}/></label>
          <label>Repeat every (days)<input name="intervalDays" type="number" min="1" max="3650" defaultValue={plan?.intervalDays??""}/></label>
          <label>Next due date<input name="nextDueOn" type="date" min="1900-01-01" max="9999-12-31" defaultValue={plan?.nextDueOn??""}/></label>
          <label>Repeat every (km)<input name="intervalKm" type="number" min=".001" step=".001" max="999999999.999" defaultValue={plan?.intervalKm??""}/></label>
          <label>Next due odometer (km)<input name="nextDueKm" type="number" min="0" step=".001" max="999999999.999" defaultValue={plan?.nextDueKm??""}/></label>
          <label>Status<select name="active" defaultValue={plan?.active===false?"false":"true"}><option value="true">Active</option><option value="false">Inactive</option></select></label>
          <small>For each interval entered, also set its next due value.</small>
          <div className="form-buttons"><button className="primary" disabled={!writable}>Save maintenance plan</button><button type="button" className="secondary" disabled={busy||!!pending} onClick={()=>setPlanEdit(undefined)}>Cancel</button></div>
        </form>}
        {completion&&<form className="vehicle-edit-form" onSubmit={e=>submit(e,`/maintenance/${completion.id}/complete/${crypto.randomUUID()}`,"Service completion",d=>({
          revision:completion.revision,completedOn:profile.today,note:field(d,"note"),
          odometerReadingId:completion.intervalKm!=null?profile.currentOdometer?.id:null
        }))}>
          <p>Confirm service: <strong>{completion.title}</strong> · {profile.today}
            {completion.intervalKm!=null&&` · ${numeric(profile.currentOdometer?.kilometres)} km`}</p>
          <label>Service performed / evidence<textarea name="note" maxLength={500} required/></label>
          <div className="form-buttons"><button className="primary" disabled={!writable||(completion.intervalKm!=null&&profile.currentOdometer?.readingOn!==profile.today)}>Confirm completed service</button>
            <button type="button" className="secondary" disabled={busy||!!pending} onClick={()=>setCompletion(undefined)}>Cancel</button></div>
        </form>}
        <History<Completion> title="Maintenance history" token={token} path={path+"/maintenance-history"} queryKey={key} render={r=><>
          <strong>{r.title}</strong><span>{r.completedOn}{r.odometerKm!=null&&" · "+numeric(r.odometerKm)+" km"}</span><span>{r.note}</span>
          <small>Recorded by account #{r.actorId} · {fmtDate(r.recordedAt)}</small></>}/>
      </section>
      <section className="vehicle-section panel"><header className="panel-head wrap"><h3>Permits and documents</h3>
        <button type="button" className="secondary" disabled={busy} onClick={()=>setDocuments(v=>!v)}>{documents?"Hide documents":"Manage documents"}</button></header>
        {documents&&<FleetRecordAdmin token={token} target={{scope:"vehicles",id:vehicleId,label:profile.vehicle.name}} close={()=>setDocuments(false)}/>}</section>
    </>}
  </div>;
}
