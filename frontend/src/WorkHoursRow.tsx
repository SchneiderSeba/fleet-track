import { useState } from "react";
import { useWorkHoursDetails } from "./useWorkHours";
import { duration,stamp } from "./workHoursFormat";
import type { Shift,WorkHoursScope } from "./workHoursApi";

type Props = {
  shift: Shift; scope: WorkHoursScope; busy: boolean;
  onCorrect: () => void; onReview: (endedAt: string) => void; onPay: (reviewedAt: string) => void;
};

function ShiftDetails({shift,scope}: Pick<Props,"shift" | "scope">) {
  const [open,setOpen]=useState(false);
  const query=useWorkHoursDetails(scope,shift.id,open,!shift.ended_at);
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

export function WorkHoursRow({shift:s,scope,busy,onCorrect,onReview,onPay}: Props) {
  const flags=[s.gps_permission_denied && "GPS permission denied",s.late_closure && "Closure received over 15 minutes late",
    s.unusual_duration && "Declared shift over 16 hours"].filter(Boolean);
  return <div className="work-shift">
    <strong>{s.driver_name} · {duration(s.seconds)} · {s.paid_at ? "Payment recorded" : s.reviewed_at ? "Reviewed" : s.ended_at ? "Awaiting review" : "Open · declared"}</strong>
    <p>Declared: {stamp(s.declared_started_at)} to {stamp(s.declared_ended_at)}</p>
    {s.has_corrections && <p>Corrected: {stamp(s.started_at)} to {stamp(s.ended_at)}</p>}
    {s.reviewed_at && <p>Reviewed: {stamp(s.reviewed_at)} · {duration(s.seconds)}</p>}
    {s.paid_at && <p>Payment recorded: {stamp(s.paid_at)} · {duration(s.seconds)} · Ref. {s.payment_reference}</p>}
    {flags.length > 0 && <p>Review flags: {flags.join(" · ")}</p>}
    <ShiftDetails shift={s} scope={scope}/>
    {scope.admin && !s.paid_at && <div className="form-buttons">
      <button className="secondary" disabled={busy} onClick={onCorrect}>Correct hours</button>
      {s.ended_at && !s.reviewed_at && <button className="secondary" disabled={busy} onClick={()=>s.ended_at && onReview(s.ended_at)}>Mark reviewed</button>}
      {s.reviewed_at && <button className="secondary" disabled={busy} onClick={()=>s.reviewed_at && onPay(s.reviewed_at)}>Record completed payment</button>}
    </div>}
  </div>;
}
