import { FormEvent, useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CircleMarker, MapContainer, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { api } from "./api";
import { useMapColors } from "./Theme";
import { TripStops } from "./TripStops";
import { TripHistoryPanel } from "./TripHistory";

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
};
type Fix = { latitude: number; longitude: number; recordedAt: string };
type MonitoredTrip = { assignment: Assignment; driverUserId: number; driverEmail: string; lastFix: Fix | null; version: number };
type Plan = Pick<Assignment, "origin" | "destination" | "stops" | "instructions" | "plannedStart" | "plannedArrival"> & {
  vehicleId: string; driverUserId: number; vehicleProfile: string | null;
  plannedRoute: { latitude: number; longitude: number }[];
};
type PlanForEdit = { version: number; plan: Plan };
type Change = { id: number; actor: string; changedAt: string; action: "CREATED" | "UPDATED" | "CANCELLED";
  previous: Record<string, unknown> | null; current: Record<string, unknown> };
const states = ["Scheduled", "In progress", "Arrived", "Cancelled"] as const;
function status(trip: Assignment): typeof states[number] {
  return trip.cancelledAt ? "Cancelled" : trip.arrivedAt ? "Arrived" : trip.startedAt ? "In progress" : "Scheduled";
}
function localDateTime(value?: string) {
  if (!value) return "";
  const time = new Date(value);
  return new Date(time.getTime() - time.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
}
function onDay(trip: Assignment, day: string) {
  if (!day) return true;
  const start = new Date(day + "T00:00:00");
  const end = new Date(start);
  end.setDate(end.getDate() + 1);
  return new Date(trip.plannedStart) < end && new Date(trip.plannedArrival) > start;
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
  vehicle_profile: "Road profile", planned_route: "Planned line", cancelled_at: "Cancellation time",
};
function auditValue(key: string, value: unknown) {
  if (value == null || value === "") return "—";
  if (["planned_start", "planned_arrival", "cancelled_at"].includes(key)) return date(String(value));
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
      return <details key={change.id}><summary>{change.action === "CREATED" ? "Created" : change.action === "UPDATED" ? "Updated" : "Cancelled"} · {change.actor} · {date(change.changedAt)}</summary>
        {fields.length ? <dl>{fields.map(key => <div key={key}><dt>{changeLabels[key]}</dt>
          <dd>{change.previous && <><span>{auditValue(key, change.previous[key])}</span> → </>}{auditValue(key, change.current[key])}</dd>
        </div>)}</dl> : <p>No plan fields changed.</p>}
      </details>;
    })}
  </section>;
}

export function AdminTrips({ token, vehicles, initialTripId = "" }: { token: string; vehicles: VehicleOption[]; initialTripId?: string }) {
  const palette = useMapColors();
  const client = useQueryClient();
  const drivers = useQuery({ queryKey: ["trip-drivers"], queryFn: () => api<DriverOption[]>("/admin/drivers", token) });
  const trips = useQuery({ queryKey: ["trips"], queryFn: () => api<MonitoredTrip[]>("/admin/trips", token), refetchInterval: 5000 });
  const [selectedId, setSelectedId] = useState(initialTripId);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [formError, setFormError] = useState(false);
  const [notice, setNotice] = useState("");
  const [day, setDay] = useState("");
  const [driver, setDriver] = useState("");
  const [filter, setFilter] = useState("");
  const [editing, setEditing] = useState<(PlanForEdit & { id: string }) | null>(null);
  const [cancelling, setCancelling] = useState<{id: string; version: number} | null>(null);
  const [formKey, setFormKey] = useState(0);
  const cancelDialog = useRef<HTMLDialogElement>(null);
  const keepTrip = useRef<HTMLButtonElement>(null);
  const tripTrackingTitle = useRef<HTMLHeadingElement>(null);
  const selected = trips.data?.find(trip => trip.assignment.id === selectedId);
  const visible = trips.data?.filter(t => onDay(t.assignment, day) &&
    (!driver || String(t.driverUserId) === driver) && (!filter || status(t.assignment) === filter));
  const historicalDrivers = new Map(trips.data?.map(trip => [trip.driverUserId, trip.driverEmail]));
  drivers.data?.forEach(item => historicalDrivers.set(item.id, item.name ? `${item.name} (${item.email})` : item.email));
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
    setSelectedId(id); setEditing(null); setCancelling(null); setError(""); setNotice(""); setFormKey(key => key + 1);
  }

  async function refresh(id: string) {
    await Promise.all([
      client.invalidateQueries({ queryKey: ["trips"] }),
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
      <div className="settings dispatch-filters">
        <label>Planned date<input type="date" value={day} onChange={event => setDay(event.target.value)} /></label>
        <label>Driver<select aria-label="Driver" value={driver} onChange={event => setDriver(event.target.value)}>
          <option value="">All drivers</option>
          {[...historicalDrivers].map(([id, name]) => <option value={id} key={id}>{name}</option>)}
        </select></label>
        <label>Status<select aria-label="Status" value={filter} onChange={event => setFilter(event.target.value)}>
          <option value="">All statuses</option>
          {states.map(item => <option key={item}>{item}</option>)}
        </select></label>
        <div className="form-buttons"><button className="secondary" disabled={!day && !driver && !filter}
          onClick={() => {setDay(""); setDriver(""); setFilter("");}}>Clear filters</button></div>
      </div>
      <div className="dispatch-list">
        {trips.isPending && <p role="status">Loading trips…</p>}
        {visible?.length === 0 && <p>No trips match these filters.</p>}
        {visible?.map(({assignment, driverEmail}) => <button type="button" className="dispatch-row"
          key={assignment.id} disabled={saving || Boolean(editing)} aria-pressed={selectedId === assignment.id} onClick={() => select(assignment.id)}>
          <strong>{assignment.origin} → {assignment.destination}</strong>
          <span className="dispatch-status" data-status={status(assignment)}>{status(assignment)}</span>
          <span>{assignment.vehicleName} · {driverEmail}</span>
          <span>{date(assignment.plannedStart)} – {date(assignment.plannedArrival)}</span>
        </button>)}
      </div>
    </section>
    <section className="panel" id="trip-plan">
      <div className="panel-head"><h2>{editing ? "Edit trip plan" : "Assign a trip"}</h2></div>
      <form className="settings" onSubmit={save} key={formKey}>
        <label>Vehicle<select name="vehicleId" required defaultValue={initial?.vehicleId ?? ""}><option value="">Choose vehicle</option>
          {vehicles.map(vehicle => <option value={vehicle.id} key={vehicle.id}>{vehicle.name}</option>)}</select></label>
        <label>Driver<select name="driverUserId" required defaultValue={initial?.driverUserId ?? ""}><option value="">Choose driver</option>
          {initial && !drivers.data?.some(item => item.id === initial.driverUserId) &&
            <option value={initial.driverUserId} disabled>Current driver unavailable</option>}
          {drivers.data?.map(item => <option value={item.id} key={item.id}>{historicalDrivers.get(item.id)}</option>)}</select></label>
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
      {error && formError && <p role="alert" className="error empty">{error}</p>}
      {drivers.error && <p role="alert" className="error empty">{drivers.error.message}</p>}
      {drivers.data?.length === 0 && <p className="empty">Create a driver account in Administration to assign trips.</p>}
    </section>
    <section className="panel">
      <div className="panel-head"><h2 tabIndex={-1} ref={tripTrackingTitle}>Trip tracking</h2></div>
      {error && !formError && <p role="alert" className="error empty">{error}</p>}
      {notice && <p role="status" className="empty">{notice}</p>}
      {trips.isError && <p className="error empty" role="alert">{trips.error.message}</p>}
      {!selected && <p className="empty">Choose a trip on the dispatch board to track it.</p>}
      {selected && <div className="trip-summary">
        <TripDetails trip={selected.assignment} /><p>Driver · {selected.driverEmail}</p>
        <TripStops key={selected.assignment.id} id={selected.assignment.id} token={token}
          active={status(selected.assignment)==="In progress"}
          schedule={selected.assignment.cancelledAt || selected.assignment.arrivedAt ? null : selected.assignment.estimatedArrival}
          version={canEdit && !editing ? selected.version : undefined} onSaved={()=>refresh(selected.assignment.id)} />
        {canEdit && !editing && <div className="form-buttons">
          <button type="button" className="secondary" disabled={saving} onClick={() => void beginEdit()}>Edit, reschedule or reassign</button>
          <button type="button" className="secondary" disabled={saving} onClick={() =>
            setCancelling({id: selected.assignment.id, version: selected.version})}>Cancel trip</button>
        </div>}
        {!canEdit && <p>This trip's dispatch plan is read-only.</p>}
        {selected.lastFix
          ? <p>{selected.assignment.arrivedAt ? "Final GPS fix" : "Last GPS fix"} · {date(selected.lastFix.recordedAt)}</p>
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
      {selected && !selected.assignment.cancelledAt && <TripHistoryPanel id={selected.assignment.id} token={token} />}
    </section>
  </div>;
}

export function DriverTrips({ token, registerPhone }: { token: string; registerPhone: () => Promise<string> }) {
  const client = useQueryClient();
  const assignments = useQuery({ queryKey: ["driver-trips"], queryFn: () => api<Assignment[]>("/phone/trips", token), refetchInterval: 10000 });
  const [selection, setSelection] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const trip = assignments.data?.find(item => item.id === selection) ?? assignments.data?.[0];
  const inProgress = assignments.data?.some(item => item.startedAt && !item.arrivedAt);

  async function update(id: string, action: "start" | "arrive") {
    setSaving(true);
    setError("");
    try {
      const body = action === "start" ? JSON.stringify({ browser: await registerPhone() }) : undefined;
      await api(`/phone/trips/${id}/${action}`, token, { method: "POST", body });
      await client.invalidateQueries({ queryKey: ["driver-trips"] });
      await client.invalidateQueries({queryKey:["assigned-trip-history",true,id]});
    } catch (failure) { setError((failure as Error).message); }
    finally { setSaving(false); }
  }

  return <section className="driver-trips">
    <h2>My trips</h2>
    {assignments.isPending && <p role="status">Loading trips…</p>}
    {(error || assignments.error) && <p role="alert" className="error">{error || assignments.error?.message}</p>}
    {assignments.data?.length === 0 && <p>No trips assigned yet.</p>}
    {trip && <>
      {assignments.data && assignments.data.length > 1 && <select aria-label="My assigned trip" value={trip.id} onChange={event => setSelection(event.target.value)}>
        {assignments.data.map(item => <option key={item.id} value={item.id}>{item.origin} → {item.destination} · {date(item.plannedStart)} · {status(item)}</option>)}
      </select>}
      <TripDetails trip={trip} />
      <TripStops key={trip.id} id={trip.id} token={token} driver active={status(trip)==="In progress"}
        schedule={trip.cancelledAt || trip.arrivedAt ? null : trip.estimatedArrival} />
      {!trip.startedAt && !trip.cancelledAt && <button className="secondary" disabled={saving || inProgress} onClick={() => void update(trip.id, "start")}>Start trip</button>}
      {trip.startedAt && !trip.arrivedAt && <button className="secondary" disabled={saving} onClick={() => void update(trip.id, "arrive")}>Mark arrival</button>}
      {trip.startedAt && !trip.arrivedAt && <p>Keep GPS sharing active during this trip.</p>}
      {!trip.cancelledAt && <TripHistoryPanel id={trip.id} token={token} driver />}
    </>}
  </section>;
}
