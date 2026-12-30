import { FormEvent, useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CircleMarker, MapContainer, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { api } from "./api";
import { useMapColors } from "./Theme";
import { TripStops } from "./TripStops";
import { TripHistoryPanel } from "./TripHistory";
import { useTripLive } from "./tripLive";

type Assignment = {
  id: string;
  vehicleName: string;
  origin: string;
  destination: string;
  stops: string[];
  instructions: string;
  plannedStart: string;
  plannedArrival: string;
  estimatedArrival: string;
  startedAt: string | null;
  arrivedAt: string | null;
  cancelledAt: string | null;
  interruptedAt: string | null;
  interruptionReason: string | null;
};
type Fix = { latitude: number; longitude: number; recordedAt: string };
type MonitoredTrip = { assignment: Assignment; driverUserId: number; driverEmail: string; lastFix: Fix | null; version: number };
type Plan = Pick<Assignment, "origin" | "destination" | "stops" | "instructions" | "plannedStart" | "plannedArrival"> & {
  vehicleId: string; driverUserId: number; vehicleProfile: string | null;
  plannedRoute: { latitude: number; longitude: number }[];
  complianceAcknowledgement?: string;
};
type PlanForEdit = { version: number; plan: Plan };
type Change = { id: number; actor: string; changedAt: string; action: "CREATED" | "UPDATED" | "CANCELLED" | "INTERRUPTED";
  previous: Record<string, unknown> | null; current: Record<string, unknown> };
const states = ["Scheduled", "In progress", "Arrived", "Cancelled", "Interrupted"] as const;
function status(trip: Assignment): typeof states[number] {
  return trip.interruptedAt ? "Interrupted" : trip.cancelledAt ? "Cancelled" : trip.arrivedAt ? "Arrived" : trip.startedAt ? "In progress" : "Scheduled";
}
function localDateTime(value?: string) {
  if (!value) return "";
  const time = new Date(value);
  return new Date(time.getTime() - time.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
}
type Cursor = {plannedStart: string; id: string};
type TripPage<T> = {items: T[]; next: Cursor | null};
function tripFilters(day: string,driver: string,status: string) {
  const params = new URLSearchParams();
  if (day) {
    const start = new Date(day+"T00:00:00");
    const end = new Date(start);
    end.setDate(end.getDate()+1);
    params.set("from",start.toISOString());
    params.set("to",end.toISOString());
  }
  if (driver) params.set("driver",driver);
  if (status) params.set("status",status);
  return params;
}
function withCursor(params: URLSearchParams,cursor?: Cursor) {
  if (cursor) {
    params.set("before",cursor.plannedStart);
    params.set("beforeId",cursor.id);
  }
  return params.toString();
}
function TripPager({page,next,busy,back,forward}:
  {page: number;next: Cursor | null | undefined;busy: boolean;back: ()=>void;forward: (cursor: Cursor)=>void}) {
  if (page === 1 && !next) return null;
  return <div className="form-buttons" aria-label="Trip pages">
    <button className="secondary" disabled={page === 1 || busy} onClick={back}>Previous page</button>
    <span>Page {page}</span>
    <button className="secondary" disabled={!next || busy} onClick={() => next && forward(next)}>Next page</button>
  </div>;
}
type VehicleOption = { id: string; name: string };
type DriverOption = { id: number; name: string | null; email: string };

function date(value: string) {
  return new Date(value).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
}

function TripDetails({ trip }: { trip: Assignment }) {
  return <div className="trip-details">
    <strong>{trip.origin} → {trip.destination}</strong>
    <span>{trip.vehicleName} · {status(trip)}</span>
    {trip.stops.length > 0 && <div>Stop notes<ol>{trip.stops.map((stop, index) => <li key={index}>{stop}</li>)}</ol></div>}
    {trip.instructions && <p className="trip-instructions">{trip.instructions}</p>}
    <dl>
      <dt>Planned departure</dt><dd>{date(trip.plannedStart)}</dd>
      <dt>Planned arrival</dt><dd>{date(trip.plannedArrival)}</dd>
      {trip.startedAt && <><dt>Actual departure</dt><dd>{date(trip.startedAt)}</dd></>}
      {trip.cancelledAt && <><dt>Cancelled at</dt><dd>{date(trip.cancelledAt)}</dd></>}
      {trip.interruptedAt && <><dt>Interrupted at</dt><dd>{date(trip.interruptedAt)}</dd><dt>Reason</dt><dd>{trip.interruptionReason}</dd></>}
      {trip.arrivedAt && <><dt>Actual arrival</dt><dd>{date(trip.arrivedAt)}</dd></>}
    </dl>
  </div>;
}

function FollowFix({ fix }: { fix: Fix }) {
  const map = useMap();
  useEffect(() => { map.panTo([fix.latitude, fix.longitude]); }, [map, fix.latitude, fix.longitude]);
  return null;
}

const changeLabels: Record<string, string> = {
  vehicle_id: "Vehicle ID", driver_user_id: "Driver ID", origin: "Origin", destination: "Destination",
  stops: "Stops", instructions: "Instructions", planned_start: "Planned departure", planned_arrival: "Planned arrival",
  vehicle_profile: "Road profile", planned_route: "Planned line", cancelled_at: "Cancellation time", interrupted_at: "Interruption time", interruption_reason: "Interruption reason",
};
function auditValue(key: string, value: unknown) {
  if (value == null || value === "") return "—";
  if (["planned_start", "planned_arrival", "cancelled_at", "interrupted_at"].includes(key)) return date(String(value));
  if (key === "planned_route") {
    const points = (value as {coordinates?: number[][]}).coordinates;
    return points?.map(([longitude, latitude]) => `${latitude}, ${longitude}`).join("; ") || "—";
  }
  return Array.isArray(value) ? value.join(" · ") || "—" : String(value);
}

function DispatchHistory({ token, id }: { token: string; id: string }) {
  const changes = useQuery({ queryKey: ["dispatch-changes", id], queryFn: () => api<Change[]>(`/admin/trips/${id}/changes`, token) });
  return <section className="dispatch-history" aria-label="Dispatch history">
    <h3>Dispatch history</h3>
    {changes.isPending && <p role="status">Loading changes…</p>}
    {changes.isError && <p role="alert" className="error">{changes.error.message}</p>}
    {changes.data?.length === 0 && <p>No changes recorded. Older trips may predate dispatch history.</p>}
    {changes.data?.map(change => {
      const fields = Object.keys(changeLabels).filter(key => change.previous
        ? JSON.stringify(change.previous[key]) !== JSON.stringify(change.current[key]) : change.current[key] != null);
      return <details key={change.id}><summary>{change.action === "CREATED" ? "Created" : change.action === "UPDATED" ? "Updated" : change.action === "INTERRUPTED" ? "Interrupted" : "Cancelled"} · {change.actor} · {date(change.changedAt)}</summary>
        {fields.length ? <dl>{fields.map(key => <div key={key}><dt>{changeLabels[key]}</dt>
          <dd>{change.previous && <><span>{auditValue(key, change.previous[key])}</span> → </>}{auditValue(key, change.current[key])}</dd>
        </div>)}</dl> : <p>No plan fields changed.</p>}
      </details>;
    })}
  </section>;
}

type ComplianceMode = "OFF" | "WARN" | "BLOCK";
type CompliancePolicy = {expired: ComplianceMode; unknown: ComplianceMode};
type ComplianceResult = {requiredThrough: string; acknowledgement: string | null;
  issues: {mode: ComplianceMode; state: string; subject: string; document: string | null; expiry: string | null}[]};
function complianceMessage(result: ComplianceResult) {
  return result.issues.map(issue => `${issue.mode}: ${issue.subject}${issue.document ? " · "+issue.document : ""} — ${({
    MISSING:"no record", UNKNOWN_EXPIRY:"expiry unknown", EXPIRES_BEFORE_REQUIRED_DATE:"expires "+issue.expiry
  } as Record<string,string>)[issue.state] ?? issue.state}`).join("\n");
}
function DispatchComplianceSettings({token}: {token:string}) {
  const client=useQueryClient();
  const policy=useQuery({queryKey:["dispatch-compliance",token],
    queryFn:()=>api<CompliancePolicy>("/admin/dispatch-compliance",token)});
  const [draft,setDraft]=useState<CompliancePolicy|null>(null);
  const [busy,setBusy]=useState(false);
  const [message,setMessage]=useState("");
  const values=draft ?? policy.data;
  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!values) return;
    setBusy(true);setMessage("");
    try {
      const confirmed=await api<CompliancePolicy>("/admin/dispatch-compliance",token,{method:"PUT",body:JSON.stringify(values)});
      client.setQueryData(["dispatch-compliance",token],confirmed);
      setDraft(null);setMessage("Dispatch compliance policy saved.");
    } catch (failure) {setMessage((failure as Error).message);}
    finally {setBusy(false);}
  }
  return <details className="settings"><summary>Licence and vehicle document policy</summary>
    <p>Checks all recorded driver licences and vehicle permits/documents through the planned arrival date (UTC, inclusive), or today if later.
      Missing records and missing expiry dates are treated separately from known expiry. Off preserves existing dispatch behavior.</p>
    {policy.error && <p role="alert" className="error">{policy.error.message}</p>}
    {values && <form className="form-grid" onSubmit={save}>
      {(["expired","unknown"] as const).map(key=><label key={key}>{key==="expired"?"Expired before required date":"Missing record or expiry"}
        <select value={values[key]} disabled={busy} onChange={event=>setDraft({...values,[key]:event.target.value as ComplianceMode})}>
          <option value="OFF">Off</option><option value="WARN">Warn and acknowledge</option><option value="BLOCK">Block assignment</option>
        </select></label>)}
      <button className="secondary" disabled={!draft || busy}>Save policy</button>
    </form>}
    {message && <p role="status">{message}</p>}
  </details>;
}

export function AdminTrips({token,vehicles,initialTripId="",liveConnected=false}:
  {token:string;vehicles:VehicleOption[];initialTripId?:string;liveConnected?:boolean}) {
  const palette = useMapColors();
  const client = useQueryClient();
  const drivers = useQuery({ queryKey: ["trip-drivers",token], queryFn: () => api<DriverOption[]>("/admin/drivers", token) });
  const historicalDrivers = useQuery({queryKey:["trip-historical-drivers",token],
    queryFn: () => api<DriverOption[]>("/admin/trips/drivers",token)});
  const [selectedId, setSelectedId] = useState(initialTripId);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [formError, setFormError] = useState(false);
  const [notice, setNotice] = useState("");
  const [day, setDay] = useState("");
  const [driver, setDriver] = useState("");
  const [filter,setFilter] = useState("");
  const [pages,setPages] = useState<Cursor[]>([]);
  const filterParams = tripFilters(day,driver,filter).toString();
  const cursorParams = withCursor(new URLSearchParams(filterParams),pages.at(-1));
  const trips = useQuery({queryKey:["trips","page",token,cursorParams],
    queryFn: () => api<TripPage<MonitoredTrip>>("/admin/trips/page?"+cursorParams,token),
    refetchInterval:liveConnected ? false : 45000});
  const activeTrips = useQuery({queryKey:["trips","active",token,filterParams],
    queryFn: () => api<MonitoredTrip[]>("/admin/trips/active?"+filterParams,token),refetchInterval:10000});
  const selectedTrip = useQuery({queryKey:["trip-selected",token,selectedId],enabled:Boolean(selectedId),
    queryFn: () => api<MonitoredTrip>("/admin/trips/"+selectedId,token),
    refetchInterval:query => query.state.data && status(query.state.data.assignment)==="In progress" ? 5000 : false});
  useTripLive(change => {
    if (!change || change.topics.includes("trips")) {
      void client.invalidateQueries({queryKey:["trips"]});
      void client.invalidateQueries({queryKey:["trip-selected",token]});
      void client.invalidateQueries({queryKey:["trip-historical-drivers",token]});
    }
  });
  const [editing, setEditing] = useState<(PlanForEdit & { id: string }) | null>(null);
  const [cancelling, setCancelling] = useState<{id: string; version: number} | null>(null);
  const [interrupting, setInterrupting] = useState<{id: string; version: number; reason: string} | null>(null);
  const [formKey, setFormKey] = useState(0);
  const cancelDialog = useRef<HTMLDialogElement>(null);
  const keepTrip = useRef<HTMLButtonElement>(null);
  const tripTrackingTitle = useRef<HTMLHeadingElement>(null);
  const selected = selectedTrip.data;
  const pinned=activeTrips.data ?? [];
  const visible=trips.data?.items.filter(t=>!pinned.some(row=>row.assignment.id===t.assignment.id)) ?? [];
  const driverLabel = (item: DriverOption) => item.name ? `${item.name} (${item.email})` : item.email;
  const initial = editing?.plan;
  const canEdit = selected && status(selected.assignment) === "Scheduled";

  useEffect(() => {
    if (editing) document.querySelector<HTMLElement>("#trip-plan [name=vehicleId]")?.focus();
  }, [editing]);

  useEffect(() => {
    const dialog = cancelDialog.current;
    if (cancelling && dialog && !dialog.open) {
      dialog.showModal();
      keepTrip.current?.focus();
    } else if (!cancelling && dialog?.open) {
      dialog.close();
    }
  }, [cancelling]);

  function select(id: string) {
    setSelectedId(id); setEditing(null); setCancelling(null); setInterrupting(null); setError(""); setNotice(""); setFormKey(key => key + 1);
  }

  async function refresh(id: string) {
    await Promise.all([
      client.invalidateQueries({ queryKey: ["trips"] }),
      client.invalidateQueries({queryKey:["trip-selected",token,id]}),
      client.invalidateQueries({ queryKey: ["dispatch-changes", id] }),
      client.invalidateQueries({ queryKey: ["assigned-trip-history", false, id] }),
    ]);
  }

  async function beginEdit() {
    setSaving(true); setError(""); setFormError(false); setNotice(""); setCancelling(null);
    try {
      const value = await api<PlanForEdit>(`/admin/trips/${selectedId}/plan`, token);
      setEditing({...value, id: selectedId}); setFormKey(key => key + 1);
    } catch (failure) { setError((failure as Error).message); }
    finally { setSaving(false); }
  }

  async function cancelTrip() {
    if (!cancelling) return;
    setSaving(true); setError(""); setFormError(false); setNotice("");
    try {
      await api(`/admin/trips/${cancelling.id}/cancel`, token, {method: "POST",
        body: JSON.stringify({version: cancelling.version})});
      setCancelling(null);
      setNotice("Trip cancelled. It remains in dispatch history.");
      await refresh(cancelling.id);
    } catch (failure) {
      setCancelling(null);
      setError((failure as Error).message);
      await refresh(cancelling.id);
    } finally { setSaving(false); }
  }

  async function interruptTrip(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!interrupting) return;
    setSaving(true); setError(""); setFormError(false); setNotice("");
    try {
      await api(`/admin/trips/${interrupting.id}/interrupt`, token, {method: "POST",
        body: JSON.stringify({version: interrupting.version, reason: interrupting.reason})});
      setInterrupting(null);
      setNotice("Trip interrupted. Its GPS evidence and unresolved stops remain in history.");
      await refresh(interrupting.id);
    } catch (failure) {
      setError((failure as Error).message);
      await refresh(interrupting.id);
    } finally { setSaving(false); }
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = new FormData(event.currentTarget);
    setSaving(true); setError(""); setFormError(true); setNotice("");
    try {
      const plannedRoute = String(fields.get("plannedRoute")).split(/\r?\n/).filter(line => line.trim()).map(line => {
        const values = line.split(",").map(value => value.trim());
        if (values.length !== 2 || values.some(value => !value || !Number.isFinite(Number(value)))) {
          throw new Error("Enter planned route coordinates as latitude, longitude, one pair per line.");
        }
        return { latitude: Number(values[0]), longitude: Number(values[1]) };
      });
      const time = (field: "plannedStart" | "plannedArrival") => {
        const old = initial?.[field];
        const value = String(fields.get(field));
        return old && value === localDateTime(old) ? old : new Date(value).toISOString();
      };
      const plan: Plan = {
        vehicleId: String(fields.get("vehicleId")), driverUserId: Number(fields.get("driverUserId")),
        origin: String(fields.get("origin")), destination: String(fields.get("destination")),
        stops: String(fields.get("stops")).split(/\r?\n/).map(stop => stop.trim()).filter(Boolean),
        instructions: String(fields.get("instructions")),
        vehicleProfile: String(fields.get("vehicleProfile")) || null, plannedRoute,
        plannedStart: time("plannedStart"), plannedArrival: time("plannedArrival"),
      };
      if (new Date(plan.plannedArrival) <= new Date(plan.plannedStart)) throw new Error("Arrival must be after departure.");
      const compliance=await api<ComplianceResult>("/admin/trips/compliance",token,{method:"POST",body:JSON.stringify(plan)});
      if (compliance.issues.some(issue=>issue.mode==="BLOCK"))
        throw new Error("Dispatch blocked (required through "+compliance.requiredThrough+"):\n"+complianceMessage(compliance));
      if (compliance.acknowledgement) {
        if (!window.confirm("Review dispatch warnings (required through "+compliance.requiredThrough+"):\n"+
          complianceMessage(compliance)+"\n\nAssign this trip despite the warnings?")) return;
        plan.complianceAcknowledgement=compliance.acknowledgement;
      }
      let id: string;
      if (editing) {
        id = editing.id;
        await api(`/admin/trips/${id}/plan`, token, {method: "PUT", body: JSON.stringify({version: editing.version, plan})});
      } else {
        ({id} = await api<{ id: string }>("/admin/trips", token, { method: "POST", body: JSON.stringify(plan) }));
      }
      setSelectedId(id); setEditing(null); setFormKey(key => key + 1);
      setNotice(editing ? "Trip changes saved." : "Trip assigned.");
      await refresh(id);
    } catch (failure) { setError((failure as Error).message); }
    finally { setSaving(false); }
  }

  return <div className="trip-panels">
    <section className="panel">
      <div className="panel-head"><h2>Dispatch board</h2></div>
      <DispatchComplianceSettings token={token}/>
      <div className="settings dispatch-filters">
        <label>Planned date<input type="date" value={day} onChange={event => {setDay(event.target.value);setPages([]);}} /></label>
        <label>Driver<select aria-label="Driver" value={driver} onChange={event => {setDriver(event.target.value);setPages([]);}}>
          <option value="">All drivers</option>
          {historicalDrivers.data?.map(item => <option value={item.id} key={item.id}>{driverLabel(item)}</option>)}
        </select></label>
        <label>Status<select aria-label="Status" value={filter} onChange={event => {setFilter(event.target.value);setPages([]);}}>
          <option value="">All statuses</option>
          {states.map(item => <option key={item}>{item}</option>)}
        </select></label>
        <div className="form-buttons"><button className="secondary" disabled={!day && !driver && !filter}
          onClick={() => {setDay(""); setDriver(""); setFilter(""); setPages([]);}}>Clear filters</button></div>
      </div>
      <div className="dispatch-list">
        {(trips.isPending || activeTrips.isPending) && <p role="status">Loading trips…</p>}
        {(trips.isError || activeTrips.isError) && <p role="alert">{trips.error?.message ?? activeTrips.error?.message}</p>}
        {trips.isSuccess && activeTrips.isSuccess && !pinned.length && !visible.length && <p>No trips match these filters.</p>}
        {[...pinned,...visible].map(({assignment, driverEmail}) => <button type="button" className="dispatch-row"
          key={assignment.id} disabled={saving || Boolean(editing)} aria-pressed={selectedId === assignment.id} onClick={() => select(assignment.id)}>
          <strong>{assignment.origin} → {assignment.destination}</strong>
          <span className="dispatch-status" data-status={status(assignment)}>{status(assignment)}</span>
          <span>{assignment.vehicleName} · {driverEmail}</span>
          <span>{date(assignment.plannedStart)} – {date(assignment.plannedArrival)}</span>
        </button>)}
      </div>
      <TripPager page={pages.length+1} next={trips.data?.next} busy={trips.isFetching}
        back={()=>setPages(old=>old.slice(0,-1))} forward={next=>setPages(old=>[...old,next])}/>
    </section>
    <section className="panel" id="trip-plan">
      <div className="panel-head"><h2>{editing ? "Edit trip plan" : "Assign a trip"}</h2></div>
      <form className="settings" onSubmit={save} key={formKey}>
        <label>Vehicle<select name="vehicleId" required defaultValue={initial?.vehicleId ?? ""}><option value="">Choose vehicle</option>
          {vehicles.map(vehicle => <option value={vehicle.id} key={vehicle.id}>{vehicle.name}</option>)}</select></label>
        <label>Driver<select name="driverUserId" required defaultValue={initial?.driverUserId ?? ""}><option value="">Choose driver</option>
          {initial && !drivers.data?.some(item => item.id === initial.driverUserId) &&
            <option value={initial.driverUserId} disabled>Current driver unavailable</option>}
          {drivers.data?.map(item => <option value={item.id} key={item.id}>{driverLabel(item)}</option>)}</select></label>
        <label>Origin<input name="origin" required maxLength={250} defaultValue={initial?.origin} /></label>
        <label>Destination<input name="destination" required maxLength={250} defaultValue={initial?.destination} /></label>
        <label>Planned departure<input type="datetime-local" name="plannedStart" required defaultValue={localDateTime(initial?.plannedStart)} /></label>
        <label>Planned arrival<input type="datetime-local" name="plannedArrival" required defaultValue={localDateTime(initial?.plannedArrival)} /></label>
        <label>Stop notes (one per line)<textarea name="stops" rows={3} maxLength={6274} defaultValue={initial?.stops.join("\n")} /></label>
        <label>Instructions<textarea name="instructions" rows={3} maxLength={4000} defaultValue={initial?.instructions} /></label>
        <label>Vehicle road profile<select name="vehicleProfile" required={!editing} defaultValue={initial?.vehicleProfile ?? ""}>
          <option value="">{editing ? "Unspecified" : "Choose profile"}</option>
          <option value="CAR">Car</option><option value="VAN">Light van</option><option value="TRUCK">Truck</option></select></label>
        <label>Planned line (optional)<textarea name="plannedRoute" rows={3} maxLength={90000} placeholder="Latitude, longitude — one pair per line"
          defaultValue={initial?.plannedRoute.map(point => `${point.latitude}, ${point.longitude}`).join("\n")} /></label>
        <div className="form-buttons">
          <button className="primary" disabled={saving || !drivers.data?.length || !vehicles.length}>{editing ? "Save changes" : "Assign trip"}</button>
          {editing && <button type="button" className="secondary" disabled={saving} onClick={() => {
            setEditing(null); setError(""); setFormKey(key => key + 1);
          }}>Discard changes</button>}
        </div>
      </form>
      {error && formError && <p role="alert" className="error empty" style={{whiteSpace:"pre-line"}}>{error}</p>}
      {drivers.error && <p role="alert" className="error empty">{drivers.error.message}</p>}
      {drivers.data?.length === 0 && <p className="empty">Create a driver account in Administration to assign trips.</p>}
    </section>
    <section className="panel">
      <div className="panel-head"><h2 tabIndex={-1} ref={tripTrackingTitle}>Trip tracking</h2></div>
      {error && !formError && <p role="alert" className="error empty">{error}</p>}
      {notice && <p role="status" className="empty">{notice}</p>}
      {selectedTrip.isError && <p className="error empty" role="alert">{selectedTrip.error.message}</p>}
      {selectedId && selectedTrip.isPending && <p role="status">Loading this trip…</p>}
      {!selected && <p className="empty">Choose a trip on the dispatch board to track it.</p>}
      {selected && <div className="trip-summary">
        <TripDetails trip={selected.assignment} /><p>Driver · {selected.driverEmail}</p>
        <TripStops key={selected.assignment.id} id={selected.assignment.id} token={token}
          active={status(selected.assignment)==="In progress"} arrived={Boolean(selected.assignment.arrivedAt)}
          schedule={selected.assignment.cancelledAt || selected.assignment.arrivedAt || selected.assignment.interruptedAt ? null : selected.assignment.estimatedArrival}
          version={canEdit && !editing ? selected.version : undefined} onSaved={()=>refresh(selected.assignment.id)} />
        {canEdit && !editing && <div className="form-buttons">
          <button type="button" className="secondary" disabled={saving} onClick={() => void beginEdit()}>Edit, reschedule or reassign</button>
          <button type="button" className="secondary" disabled={saving} onClick={() =>
            setCancelling({id: selected.assignment.id, version: selected.version})}>Cancel trip</button>
        </div>}
        {status(selected.assignment) === "In progress" && !interrupting && <button className="secondary danger" disabled={saving}
          onClick={()=>setInterrupting({id:selected.assignment.id,version:selected.version,reason:""})}>Interrupt active trip</button>}
        {interrupting && interrupting.id === selected.assignment.id && <form onSubmit={interruptTrip} className="form-grid">
          <p>Verify the vehicle is safe and arrange recovery. This records an interruption, not an arrival. Pending stops and equipment custody remain unchanged.</p>
          <label>Interruption reason<textarea required maxLength={500} value={interrupting.reason} disabled={saving}
            onChange={event=>setInterrupting({...interrupting,reason:event.target.value})}/></label>
          <div className="form-buttons">
            <button type="button" className="secondary" disabled={saving} onClick={()=>setInterrupting(null)}>Keep trip</button>
            <button className="primary danger" disabled={saving || !interrupting.reason.trim()}>Confirm interruption</button>
          </div>
        </form>}
        {selected.assignment.interruptedAt && <p>Interrupted without an arrival. Unresolved stops and equipment require separate follow-up.</p>}
        {!canEdit && <p>This trip's dispatch plan is read-only.</p>}
        {selected.lastFix
          ? <p>{(selected.assignment.arrivedAt || selected.assignment.interruptedAt) ? "Final GPS fix" : "Last GPS fix"} · {date(selected.lastFix.recordedAt)}</p>
          : <p>No GPS fix recorded for this trip yet.</p>}
      </div>}
      <dialog ref={cancelDialog} className="dispatch-confirm" role="alertdialog"
        aria-labelledby="cancel-trip-title" aria-describedby="cancel-trip-description" aria-busy={saving}
        onCancel={event => {
          event.preventDefault();
          if (!saving) setCancelling(null);
        }}
        onClose={() => {
          if (document.activeElement === document.body || (document.activeElement as HTMLButtonElement)?.disabled) {
            tripTrackingTitle.current?.focus();
          }
        }}>
        <h3 id="cancel-trip-title">Cancel this trip?</h3>
        <p id="cancel-trip-description">It will stay in history and the driver won't be able to start it.</p>
        <div className="form-buttons">
          <button ref={keepTrip} type="button" className="secondary" disabled={saving} onClick={() => setCancelling(null)}>Keep trip</button>
          <button type="button" className="primary danger" disabled={saving} onClick={() => void cancelTrip()}>
            {saving ? "Cancelling…" : "Confirm cancellation"}
          </button>
        </div>
      </dialog>
      {selected?.lastFix && <MapContainer key={selected.assignment.id} center={[selected.lastFix.latitude, selected.lastFix.longitude]} zoom={15} scrollWheelZoom={false} zoomControl={false}>
        <TileLayer attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors' url="https://tile.openstreetmap.org/{z}/{x}/{y}.png" />
        <ZoomControl position="bottomright" />
        <FollowFix fix={selected.lastFix} />
        <CircleMarker center={[selected.lastFix.latitude, selected.lastFix.longitude]} radius={9} pathOptions={{color:palette.outline,fillColor:palette.vehicle,fillOpacity:1}}>
          <Tooltip>{selected.assignment.vehicleName}</Tooltip>
        </CircleMarker>
      </MapContainer>}
      {selected && <DispatchHistory id={selected.assignment.id} token={token} />}
      {selected && !selected.assignment.cancelledAt && <TripHistoryPanel id={selected.assignment.id} token={token} closed={Boolean(selected.assignment.arrivedAt || selected.assignment.interruptedAt)} active={status(selected.assignment)==="In progress"} />}
    </section>
  </div>;
}

export function DriverTrips({ token, registerPhone }: { token: string; registerPhone: () => Promise<string> }) {
  const client = useQueryClient();
  const [selection,setSelection] = useState("");
  const [pages,setPages] = useState<Cursor[]>([]);
  const [saving,setSaving] = useState(false);
  const [error,setError] = useState("");
  const cursor=withCursor(new URLSearchParams(),pages.at(-1));
  const assignments = useQuery({queryKey:["driver-trips","page",token,cursor],
    queryFn:()=>api<TripPage<Assignment>>("/phone/trips/page?"+cursor,token),refetchInterval:30000});
  const active = useQuery({queryKey:["driver-trips","active",token],
    queryFn:()=>api<Assignment[]>("/phone/trips/active",token),refetchInterval:10000});
  const inProgress=Boolean(active.data?.length);
  const options = [...(active.data ?? []),...(assignments.data?.items ?? []).filter(
    item=>!active.data?.some(row=>row.id===item.id))];
  const id=selection || options[0]?.id || "";
  const selected = useQuery({queryKey:["driver-trips","selected",token,id],enabled:Boolean(id),
    queryFn:()=>api<Assignment>("/phone/trips/"+id,token),refetchInterval:10000});
  const trip=selected.data ?? options.find(item=>item.id===id);
  const choices=trip && !options.some(item=>item.id===trip.id) ? [trip,...options] : options;
  useTripLive(change=>{
    if (!change || change.topics.includes("trips")) void client.invalidateQueries({queryKey:["driver-trips"]});
  });

  async function update(id: string, action: "start" | "arrive") {
    setSaving(true);
    setError("");
    try {
      const body = action === "start" ? JSON.stringify({ browser: await registerPhone() }) : undefined;
      await api(`/phone/trips/${id}/${action}`, token, { method: "POST", body });
      setSelection(id);
      await client.invalidateQueries({ queryKey: ["driver-trips"] });
      await client.invalidateQueries({queryKey:["assigned-trip-history",true,id]});
      await client.invalidateQueries({queryKey:["trip-stops",true,id,token]});
    } catch (failure) { setError((failure as Error).message); }
    finally { setSaving(false); }
  }

  return <section className="driver-trips">
    <h2>My trips</h2>
    {(assignments.isPending || active.isPending) && <p role="status">Loading trips…</p>}
    {(error || assignments.error || active.error || selected.error) &&
      <p role="alert" className="error">{error || assignments.error?.message || active.error?.message || selected.error?.message}</p>}
    {assignments.isSuccess && active.isSuccess && !choices.length && <p>No trips assigned yet.</p>}
    <TripPager page={pages.length+1} next={assignments.data?.next} busy={assignments.isFetching}
      back={()=>{setSelection("");setPages(old=>old.slice(0,-1));}}
      forward={next=>{setSelection("");setPages(old=>[...old,next]);}}/>
    {trip && <>
      {choices.length > 1 && <select aria-label="My assigned trip" value={trip.id} onChange={event => setSelection(event.target.value)}>
        {choices.map(item => <option key={item.id} value={item.id}>{item.origin} → {item.destination} · {date(item.plannedStart)} · {status(item)}</option>)}
      </select>}
      <TripDetails trip={trip} />
      <TripStops key={trip.id} id={trip.id} token={token} driver active={status(trip)==="In progress"}
        arrived={Boolean(trip.arrivedAt)} arriving={saving} onArrive={()=>void update(trip.id,"arrive")}
        schedule={trip.cancelledAt || trip.arrivedAt || trip.interruptedAt ? null : trip.estimatedArrival} />
      {!trip.startedAt && !trip.cancelledAt && <button className="secondary" disabled={saving || active.isPending || inProgress} onClick={() => void update(trip.id, "start")}>Start trip</button>}
      {status(trip)==="In progress" && <p>Keep GPS sharing active during this trip.</p>}
      {!trip.cancelledAt && <TripHistoryPanel id={trip.id} token={token} driver closed={Boolean(trip.arrivedAt || trip.interruptedAt)} active={status(trip)==="In progress"} />}
    </>}
  </section>;
}
