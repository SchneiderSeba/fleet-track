import { FormEvent, useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CircleMarker, MapContainer, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { api } from "./api";
import { useMapColors } from "./Theme";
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
};
type Fix = { latitude: number; longitude: number; recordedAt: string };
type MonitoredTrip = { assignment: Assignment; driverEmail: string; lastFix: Fix | null };
type VehicleOption = { id: string; name: string };
type DriverOption = { id: number; name: string | null; email: string };

function date(value: string) {
  return new Date(value).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
}

function TripDetails({ trip }: { trip: Assignment }) {
  return <div className="trip-details">
    <strong>{trip.origin} → {trip.destination}</strong>
    <span>{trip.vehicleName} · {trip.arrivedAt ? "Arrived" : trip.startedAt ? "In progress" : "Scheduled"}</span>
    {trip.stops.length > 0 && <div>Stops<ol>{trip.stops.map((stop, index) => <li key={index}>{stop}</li>)}</ol></div>}
    {trip.instructions && <p className="trip-instructions">{trip.instructions}</p>}
    <dl>
      <dt>Planned departure</dt><dd>{date(trip.plannedStart)}</dd>
      <dt>Planned arrival</dt><dd>{date(trip.plannedArrival)}</dd>
      {trip.startedAt && <><dt>Actual departure</dt><dd>{date(trip.startedAt)}</dd></>}
      <dt>Schedule-based estimate</dt><dd>{date(trip.estimatedArrival)}</dd>
      {trip.arrivedAt && <><dt>Actual arrival</dt><dd>{date(trip.arrivedAt)}</dd></>}
    </dl>
  </div>;
}

function FollowFix({ fix }: { fix: Fix }) {
  const map = useMap();
  useEffect(() => { map.panTo([fix.latitude, fix.longitude]); }, [map, fix.latitude, fix.longitude]);
  return null;
}

export function AdminTrips({ token, vehicles }: { token: string; vehicles: VehicleOption[] }) {
  const palette = useMapColors();
  const client = useQueryClient();
  const drivers = useQuery({ queryKey: ["trip-drivers"], queryFn: () => api<DriverOption[]>("/admin/drivers", token) });
  const trips = useQuery({ queryKey: ["trips"], queryFn: () => api<MonitoredTrip[]>("/admin/trips", token), refetchInterval: 5000 });
  const [selectedId, setSelectedId] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const selected = trips.data?.find(trip => trip.assignment.id === selectedId);

  async function create(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const fields = new FormData(form);
    setSaving(true);
    setError("");
    try {
      const plannedRoute = String(fields.get("plannedRoute")).split(/\r?\n/).filter(line => line.trim()).map(line => {
        const values = line.split(",").map(value => value.trim());
        if (values.length !== 2 || values.some(value => !value || !Number.isFinite(Number(value)))) {
          throw new Error("Enter planned route coordinates as latitude, longitude, one pair per line.");
        }
        return { latitude: Number(values[0]), longitude: Number(values[1]) };
      });
      const { id } = await api<{ id: string }>("/admin/trips", token, { method: "POST", body: JSON.stringify({
        vehicleId: fields.get("vehicleId"), driverUserId: Number(fields.get("driverUserId")),
        origin: fields.get("origin"), destination: fields.get("destination"),
        stops: String(fields.get("stops")).split(/\r?\n/).map(stop => stop.trim()).filter(Boolean),
        instructions: fields.get("instructions"),
        vehicleProfile: fields.get("vehicleProfile"), plannedRoute,
        plannedStart: new Date(String(fields.get("plannedStart"))).toISOString(),
        plannedArrival: new Date(String(fields.get("plannedArrival"))).toISOString(),
      }) });
      form.reset();
      setSelectedId(id);
      await client.invalidateQueries({ queryKey: ["trips"] });
    } catch (failure) { setError((failure as Error).message); }
    finally { setSaving(false); }
  }

  return <div className="trip-panels">
    <section className="panel">
      <div className="panel-head"><h2>Assign a trip</h2></div>
      <form className="settings" onSubmit={create}>
        <label>Vehicle<select name="vehicleId" required defaultValue=""><option value="">Choose vehicle</option>
          {vehicles.map(vehicle => <option value={vehicle.id} key={vehicle.id}>{vehicle.name}</option>)}</select></label>
        <label>Driver<select name="driverUserId" required defaultValue=""><option value="">Choose driver</option>
          {drivers.data?.map(driver => <option value={driver.id} key={driver.id}>{driver.name ? `${driver.name} (${driver.email})` : driver.email}</option>)}</select></label>
        <label>Origin<input name="origin" required maxLength={250} /></label>
        <label>Destination<input name="destination" required maxLength={250} /></label>
        <label>Planned departure<input type="datetime-local" name="plannedStart" required /></label>
        <label>Planned arrival<input type="datetime-local" name="plannedArrival" required /></label>
        <label>Stops (one per line)<textarea name="stops" rows={3} maxLength={6274} /></label>
        <label>Instructions<textarea name="instructions" rows={3} maxLength={4000} /></label>
        <label>Vehicle road profile<select name="vehicleProfile" required defaultValue=""><option value="">Choose profile</option>
          <option value="CAR">Car</option><option value="VAN">Light van</option><option value="TRUCK">Truck</option></select></label>
        <label>Planned line (optional)<textarea name="plannedRoute" rows={3} maxLength={90000} placeholder="Latitude, longitude — one pair per line" /></label>
        <div className="form-buttons"><button className="primary" disabled={saving || !drivers.data?.length || !vehicles.length}>Assign trip</button></div>
      </form>
      {(error || drivers.error) && <p role="alert" className="error empty">{error || drivers.error?.message}</p>}
      {drivers.data?.length === 0 && <p className="empty">Create a driver account in Administration to assign trips.</p>}
    </section>
    <section className="panel">
      <div className="panel-head"><h2>Trip tracking</h2>
        <select aria-label="Trip to track" value={selectedId} onChange={event => setSelectedId(event.target.value)}>
          <option value="">Choose trip</option>
          {trips.data?.map(({ assignment }) => <option value={assignment.id} key={assignment.id}>
            {assignment.origin} → {assignment.destination} · {date(assignment.plannedStart)}
          </option>)}
        </select>
      </div>
      {trips.isError && <p className="error empty" role="alert">{trips.error.message}</p>}
      {selected && <div className="trip-summary">
        <TripDetails trip={selected.assignment} /><p>Driver · {selected.driverEmail}</p>
        {selected.lastFix
          ? <p>{selected.assignment.arrivedAt ? "Final GPS fix" : "Last GPS fix"} · {date(selected.lastFix.recordedAt)}</p>
          : <p>No GPS fix recorded for this trip yet.</p>}
      </div>}
      {selected?.lastFix && <MapContainer key={selected.assignment.id} center={[selected.lastFix.latitude, selected.lastFix.longitude]} zoom={15} scrollWheelZoom={false} zoomControl={false}>
        <TileLayer attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors' url="https://tile.openstreetmap.org/{z}/{x}/{y}.png" />
        <ZoomControl position="bottomright" />
        <FollowFix fix={selected.lastFix} />
        <CircleMarker center={[selected.lastFix.latitude, selected.lastFix.longitude]} radius={9} pathOptions={{color:palette.outline,fillColor:palette.vehicle,fillOpacity:1}}>
          <Tooltip>{selected.assignment.vehicleName}</Tooltip>
        </CircleMarker>
      </MapContainer>}
      {selected && <TripHistoryPanel id={selected.assignment.id} token={token} />}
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
        {assignments.data.map(item => <option key={item.id} value={item.id}>{item.origin} → {item.destination} · {date(item.plannedStart)}</option>)}
      </select>}
      <TripDetails trip={trip} />
      {!trip.startedAt && <button className="secondary" disabled={saving || inProgress} onClick={() => void update(trip.id, "start")}>Start trip</button>}
      {trip.startedAt && !trip.arrivedAt && <button className="secondary" disabled={saving} onClick={() => void update(trip.id, "arrive")}>Mark arrival</button>}
      {trip.startedAt && !trip.arrivedAt && <p>Keep GPS sharing active during this trip.</p>}
      <TripHistoryPanel id={trip.id} token={token} driver />
    </>}
  </section>;
}
