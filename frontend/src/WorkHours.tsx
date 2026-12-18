import { useState } from "react";
import { WorkHoursForm, type ShiftEditor } from "./WorkHoursForm";
import { WorkHoursRow } from "./WorkHoursRow";
import { useWorkHoursAction, useWorkHoursPage } from "./useWorkHours";
import type { ShiftCursor,WorkHoursScope } from "./workHoursApi";

export function WorkHours({token,admin=false}: {token: string; admin?: boolean}) {
  return <WorkHoursView key={`${admin}:${token}`} token={token} admin={admin}/>;
}

function WorkHoursView(scope: WorkHoursScope) {
  const [pages,setPages]=useState<ShiftCursor[]>([]);
  const [editor,setEditor]=useState<ShiftEditor>();
  const query=useWorkHoursPage(scope,pages.at(-1));
  const action=useWorkHoursAction(scope,()=>setEditor(undefined));
  const busy=action.isPending;
  return <section className="panel"><div className="panel-head"><h2>{scope.admin?"Driver work hours":"My work hours"}</h2></div>
    <p className="empty">Starting GPS sharing opens a declared shift even if location permission is denied. Signal interruptions do not reduce work hours. Reviewing a shift or recording a payment does not send money. Shows 25 shifts per page, newest first.</p>
    {query.isPending && <p className="empty">Loading work hours…</p>}
    {(query.isError || action.error) && <p className="error" role="alert">{action.error?.message || query.error?.message}</p>}
    {query.data?.items.length === 0 && <p className="empty">{pages.length ? "No more shifts on this page." : "No shifts recorded yet."}</p>}
    {query.data?.items.map(shift=><WorkHoursRow key={shift.id} shift={shift} scope={scope} busy={busy}
      onCorrect={()=>setEditor({shift,kind:"correction"})}
      onReview={endedAt=>action.mutate({kind:"review",id:shift.id,startedAt:shift.started_at,endedAt})}
      onPay={reviewedAt=>setEditor({shift,kind:"payment",reviewedAt})}/>)}
    {(pages.length > 0 || query.data?.next) && <nav className="form-buttons" aria-label="Work hours pages">
      <button type="button" className="secondary" disabled={!pages.length || busy}
        onClick={()=>setPages(previous=>previous.slice(0,-1))}>Newer shifts</button>
      <span aria-live="polite">Page {pages.length + 1}</span>
      <button type="button" className="secondary" disabled={!query.data?.next || query.isFetching || busy}
        onClick={()=>{const next=query.data?.next;if(next) setPages(previous=>[...previous,next]);}}>Older shifts</button>
    </nav>}
    {editor && <WorkHoursForm key={editor.shift.id+editor.kind} editor={editor} busy={busy}
      onSave={action.mutate} onCancel={()=>setEditor(undefined)}/>}
  </section>;
}
