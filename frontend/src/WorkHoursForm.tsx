import type { FormEvent } from "react";
import { local } from "./workHoursFormat";
import type { Shift,ShiftAction } from "./workHoursApi";

export type ShiftEditor =
  | {shift: Shift; kind: "correction"}
  | {shift: Shift; kind: "payment"; reviewedAt: string};

export function WorkHoursForm({editor,busy,onSave,onCancel}: {
  editor: ShiftEditor; busy: boolean; onSave: (action: ShiftAction) => void; onCancel: () => void;
}) {
  const {shift,kind}=editor;
  function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const fields=new FormData(e.currentTarget);
    if (editor.kind==="payment") {
      onSave({kind:"payment",id:shift.id,reviewedAt:editor.reviewedAt,reference:String(fields.get("reference"))});
    } else {
      onSave({kind:"correction",id:shift.id,startedAt:new Date(String(fields.get("start"))).toISOString(),
        endedAt:new Date(String(fields.get("end"))).toISOString(),reason:String(fields.get("reason"))});
    }
  }
  return <form className="settings" onSubmit={submit}>
    {kind === "payment" ? <>
      <p>Record a payment that has already been made for {shift.driver_name}. This does not initiate a payment. Use an internal reference, not bank details.</p>
      <label>Payment reference<input name="reference" required maxLength={160}/></label>
    </> : <>
      <label>Start (local time)<input name="start" type="datetime-local" required defaultValue={local(shift.started_at)}/></label>
      <label>End (local time)<input name="end" type="datetime-local" required defaultValue={local(shift.ended_at ?? new Date().toISOString())}/></label>
      <label>Reason<input name="reason" required maxLength={2000}/></label>
    </>}
    <button className="primary" disabled={busy}>{kind==="payment"?"Save payment record":"Save correction"}</button>
    <button type="button" className="secondary" disabled={busy} onClick={onCancel}>Cancel</button>
  </form>;
}
