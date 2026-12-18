import { api } from "./api";

export type WorkHoursScope = {token: string; admin: boolean};
export type Shift = {
  id: string; organization_id: string; user_id: number; driver_name: string;
  started_at: string; ended_at: string | null; closure_received_at: string | null; seconds: number;
  declared_started_at: string; declared_ended_at: string | null;
  reviewed_at: string | null; reviewed_by: number | null;
  paid_at: string | null; paid_by: number | null; payment_reference: string | null;
  gps_permission_denied: boolean; late_closure: boolean; unusual_duration: boolean; has_corrections: boolean;
};
export type ShiftDetails = {
  interruptions: {last_signal: string; resumed_at: string; seconds: number}[];
  corrections: {id: number; shift_id: string; actor_id: number; reason: string; created_at: string;
    old_start: string; old_end: string | null; new_start: string; new_end: string}[];
};

export type ShiftCursor = {startedAt: string; id: string};
type ShiftPage = {items: Shift[]; next: ShiftCursor | null};
export type ShiftAction =
  | {kind: "correction"; id: string; startedAt: string; endedAt: string; reason: string}
  | {kind: "review"; id: string; startedAt: string; endedAt: string}
  | {kind: "payment"; id: string; reviewedAt: string; reference: string};

function path({admin}: WorkHoursScope) {
  return admin ? "/admin/work-hours" : "/phone/work-hours";
}

export function fetchShiftPage(scope: WorkHoursScope,cursor: ShiftCursor | undefined) {
  const params=new URLSearchParams({limit:"25"});
  if (cursor) {
    params.set("beforeAt",cursor.startedAt);
    params.set("beforeId",cursor.id);
  }
  return api<ShiftPage>(`${path(scope)}/page?${params}`,scope.token);
}

export function fetchShiftDetails(scope: WorkHoursScope,id: string) {
  return api<ShiftDetails>(`${path(scope)}/${id}/details`,scope.token);
}

export function saveShiftAction(scope: WorkHoursScope,{kind,id,...payload}: ShiftAction) {
  const endpoint=kind==="correction" ? `/${id}` : `/${id}/${kind}`;
  return api<void>(path(scope)+endpoint,scope.token,{
    method:kind==="correction" ? "PUT" : "POST",body:JSON.stringify(payload),
  });
}
