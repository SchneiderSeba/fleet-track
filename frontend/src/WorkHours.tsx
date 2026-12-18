import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";

type Shift = {
  id: string; driver_name: string; started_at: string; ended_at: string | null; seconds: number;
  declared_started_at: string; declared_ended_at: string | null;
  reviewed_at: string | null; paid_at: string | null; payment_reference: string | null;
  gps_permission_denied: boolean; late_closure: boolean; unusual_duration: boolean; has_corrections: boolean;
};
type Details = {
  interruptions: {last_signal: string; resumed_at: string; seconds: number}[];
  corrections: {id: number; reason: string; created_at: string; old_start: string; old_end: string | null; new_start: string; new_end: string}[];
};

type Cursor = {startedAt: string; id: string};
type ShiftPage = {items: Shift[]; next: Cursor | null};

const stamp = (value: string | null) => value ? new Date(value).toLocaleString() : "Open";
const duration = (seconds: number) => `${Math.floor(seconds / 3600)}h ${Math.floor(seconds % 3600 / 60)}m`;

function ShiftDetails({shift,path,token,admin}: {shift: Shift; path: string; token: string; admin: boolean}) {
  const [open,setOpen] = useState(false);
  const query = useQuery({
    queryKey:["work-hours",admin,token,"details",shift.id],
    queryFn:()=>api<Details>(`${path}/${shift.id}/details`,token),
    enabled:open,
    refetchInterval:open && !shift.ended_at ? 15000 : false,
  });
  return <details onToggle={event=>setOpen(event.currentTarget.open)}>
    <summary>Signal interruptions and corrections</summary>
    {open && <>
      {query.isPending && <p role="status">Loading shift details…</p>}
      {query.isError && <p className="error" role="alert">{query.error.message} <button type="button" className="secondary" onClick={()=>void query.refetch()}>Retry</button></p>}
      {query.data && <>
        <h4>Signal interruptions (over 60 seconds)</h4>
        {!query.data.interruptions.length && <p>No interruptions recorded.</p>}
        {query.data.interruptions.map(gap=><p key={gap.last_signal}>{stamp(gap.last_signal)} to {stamp(gap.resumed_at)} · {duration(gap.seconds)}</p>)}
        <h4>Correction history</h4>
        {!query.data.corrections.length && <p>No corrections recorded.</p>}
        {query.data.corrections.map(c=><p key={c.id}>{stamp(c.created_at)} · {c.reason}<br/>{stamp(c.old_start)} to {stamp(c.old_end)} → {stamp(c.new_start)} to {stamp(c.new_end)}</p>)}
      </>}
    </>}
  </details>;
}

export function WorkHours({token,admin=false}: {token: string; admin?: boolean}) {
  return <WorkHoursView key={`${admin}:${token}`} token={token} admin={admin}/>;
}

function WorkHoursView({token,admin}: {token: string; admin: boolean}) {
  const path = admin ? "/admin/work-hours" : "/phone/work-hours";
  const [pages,setPages] = useState<Cursor[]>([]);
  const cursor = pages.at(-1);
  const params = new URLSearchParams({limit:"25"});
  if (cursor) {
    params.set("beforeAt",cursor.startedAt);
    params.set("beforeId",cursor.id);
  }
  const query = useQuery({
    queryKey:["work-hours",admin,token,"page",cursor],
    queryFn:()=>api<ShiftPage>(`${path}/page?${params}`,token),
    refetchInterval:pages.length === 0 ? 15000 : false,
  });
  const client = useQueryClient();
  const [form,setForm] = useState<{shift: Shift; kind: "correction" | "payment"}>();
  const [error,setError] = useState("");
  const [busy,setBusy] = useState(false);

  async function save(suffix: string, method: "PUT" | "POST", body: object) {
    setBusy(true);setError("");
    try {
      await api(path+suffix,token,{method,body:JSON.stringify(body)});
      setForm(undefined);
      await Promise.all([client.invalidateQueries({queryKey:["work-hours",admin,token]}),
        client.invalidateQueries({queryKey:["assigned-trip-history",false]})]);
    } catch (failure) {setError((failure as Error).message);}
    finally {setBusy(false);}
  }
  return <section className="panel"><div className="panel-head"><h2>{admin?"Driver work hours":"My work hours"}</h2></div>
    <p className="empty">Starting GPS sharing opens a declared shift even if location permission is denied. Signal interruptions do not reduce work hours. Reviewing a shift or recording a payment does not send money. Shows 25 shifts per page, newest first.</p>
    {query.isPending && <p className="empty">Loading work hours…</p>}
    {(query.isError || error) && <p className="error" role="alert">{error || query.error?.message}</p>}
    {query.data?.items.length === 0 && <p className="empty">{pages.length ? "No more shifts on this page." : "No shifts recorded yet."}</p>}
    {query.data?.items.map(s => {
      const flags = [s.gps_permission_denied && "GPS permission denied",s.late_closure && "Closure received over 15 minutes late",
        s.unusual_duration && "Declared shift over 16 hours"].filter(Boolean);
      return <div className="work-shift" key={s.id}>
        <strong>{s.driver_name} · {duration(s.seconds)} · {s.paid_at ? "Payment recorded" : s.reviewed_at ? "Reviewed" : s.ended_at ? "Awaiting review" : "Open · declared"}</strong>
        <p>Declared: {stamp(s.declared_started_at)} to {stamp(s.declared_ended_at)}</p>
        {s.has_corrections && <p>Corrected: {stamp(s.started_at)} to {stamp(s.ended_at)}</p>}
        {s.reviewed_at && <p>Reviewed: {stamp(s.reviewed_at)} · {duration(s.seconds)}</p>}
        {s.paid_at && <p>Payment recorded: {stamp(s.paid_at)} · {duration(s.seconds)} · Ref. {s.payment_reference}</p>}
        {flags.length > 0 && <p>Review flags: {flags.join(" · ")}</p>}
        <ShiftDetails shift={s} path={path} token={token} admin={admin}/>
        {admin && !s.paid_at && <div className="form-buttons">
          <button className="secondary" disabled={busy} onClick={()=>setForm({shift:s,kind:"correction"})}>Correct hours</button>
          {s.ended_at && !s.reviewed_at && <button className="secondary" disabled={busy} onClick={()=>void save(`/${s.id}/review`,"POST",
            {startedAt:s.started_at,endedAt:s.ended_at})}>Mark reviewed</button>}
          {s.reviewed_at && <button className="secondary" disabled={busy} onClick={()=>setForm({shift:s,kind:"payment"})}>Record completed payment</button>}
        </div>}
      </div>;
    })}
    {(pages.length > 0 || query.data?.next) && <nav className="form-buttons" aria-label="Work hours pages">
      <button type="button" className="secondary" disabled={!pages.length || busy}
        onClick={()=>setPages(previous=>previous.slice(0,-1))}>Newer shifts</button>
      <span aria-live="polite">Page {pages.length + 1}</span>
      <button type="button" className="secondary" disabled={!query.data?.next || query.isFetching || busy}
        onClick={()=>{const next=query.data?.next;if(next) setPages(previous=>[...previous,next]);}}>Older shifts</button>
    </nav>}
    {form && <form className="settings" key={form.shift.id+form.kind} onSubmit={e=>{
      e.preventDefault();
      const f = new FormData(e.currentTarget);
      if (form.kind === "payment") {
        void save(`/${form.shift.id}/payment`,"POST",{reviewedAt:form.shift.reviewed_at,reference:f.get("reference")});
      } else {
        void save(`/${form.shift.id}`,"PUT",{startedAt:new Date(String(f.get("start"))).toISOString(),
          endedAt:new Date(String(f.get("end"))).toISOString(),reason:f.get("reason")});
      }
    }}>
      {form.kind === "payment" ? <>
        <p>Record a payment that has already been made for {form.shift.driver_name}. This does not initiate a payment. Use an internal reference, not bank details.</p>
        <label>Payment reference<input name="reference" required maxLength={160}/></label>
      </> : <>
        <label>Start (local time)<input name="start" type="datetime-local" required defaultValue={local(form.shift.started_at)}/></label>
        <label>End (local time)<input name="end" type="datetime-local" required defaultValue={local(form.shift.ended_at ?? new Date().toISOString())}/></label>
        <label>Reason<input name="reason" required maxLength={2000}/></label>
      </>}
      <button className="primary" disabled={busy}>{form.kind==="payment"?"Save payment record":"Save correction"}</button>
      <button type="button" className="secondary" disabled={busy} onClick={()=>setForm(undefined)}>Cancel</button>
    </form>}
  </section>;
}

function local(value: string) {
  const date = new Date(value);
  return new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,16);
}
