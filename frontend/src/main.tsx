import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from "@tanstack/react-query";
import { CircleMarker, MapContainer, Marker, Polyline, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { divIcon } from "leaflet";
import { Bar, BarChart, CartesianGrid, Cell, ResponsiveContainer, Tooltip as ChartTooltip, XAxis, YAxis } from "recharts";
import { ApiError, api } from "./api";
import { WorkHours } from "./WorkHours";
import { Phone } from "./Phone";
import { Administration } from "./Administration";
import { AdminTrips } from "./Trips";
import { InventoryWorkspace } from "./InventoryWorkspace";
import { OperationalAlerts } from "./OperationalAlerts";
import { SimulationCleanup, useSimulationVehicles } from "./SimulationCleanup";
import { RouteReplay } from "./RouteReplay";
import { vehicleTimeline, type HistorySource } from "./routeReplay";
import { ageVehicle, nextVehicleTransition, parseFleetMessage, type FleetChange } from "./fleetLive";
import { Icon, type IconName } from "./Icon";
import { ThemeProvider, ThemeToggle, useMapColors } from "./Theme";
import "leaflet/dist/leaflet.css";
import "./style.css";

type Point = { latitude: number; longitude: number; recorded_at: string; provenance: string } & HistorySource;
type Vehicle = Point & { id: string; device_id: string | null; device_name?: string; heartbeat_age_ms?: number | null; archived_phone?: boolean; has_phone_history?: boolean; name: string; fleet: string | null; connectivity: string; gps: string; speed_kmh: number | null };
type Result = { positions: Point[]; qualityScore: number | null; processingTimeMs: number; warnings: string[] };
type Attempt = { id: number; start_at: string; end_at: string; status: string; active: boolean; result: string | null };
type History = { positions: Point[]; reconstructions: Attempt[]; signals: {recorded_at: string; gps_status: string}[]; truncated: boolean };
type Session = {email: string; token: string; role: "ADMIN" | "DRIVER"; organizationId: string; accountId: string};
const queryClient = new QueryClient();
const pages = ["Overview", "Trip history", "Reconstruction", "Simulation", "Administration", "Trips", "Work hours", "Alerts", "Inventory"];
const pageIcons: IconName[] = ["layout", "history", "route", "play", "settings", "navigation", "clock", "alert", "layers"];
const metricLabels = ["Total vehicles", "Vehicles online", "Vehicles offline", "GPS alerts"];
const metricIcons: IconName[] = ["truck", "wifi", "offline", "alert"];
const metricColors = ["total", "green", "slate", "amber"];
const dublin: [number, number] = [53.3498, -6.2603];
const positionCoordinates = (point: Pick<Point, "latitude" | "longitude">): [number, number] => [point.latitude, point.longitude];
const position = positionCoordinates;
const time = (stamp: string) => new Date(stamp).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
const displayStatus = (status: string) => status.charAt(0) + status.slice(1).toLowerCase();
// Keep marker markup static: vehicle names are rendered by React in tooltips, not interpolated here.
const truckMarker = '<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M3 5h11v12H7m-4 0H2V5h1m11 4h4l4 4v4h-3m-5 0h1"/><circle cx="6" cy="17" r="2"/><circle cx="17" cy="17" r="2"/></svg>';
const vehicleMarkers = {
  online:divIcon({className:"fleet-marker",html:truckMarker,iconSize:[31,31]}),
  offline:divIcon({className:"fleet-marker marker-offline",html:truckMarker,iconSize:[31,31]}),
  warning:divIcon({className:"fleet-marker marker-warning",html:truckMarker,iconSize:[31,31]}),
  selected:divIcon({className:"fleet-marker marker-selected",html:truckMarker,iconSize:[35,35]}),
};
const resultOf = (attempt: Attempt) => attempt.result ? JSON.parse(attempt.result) as Result : undefined;

function Login({ onLogin, phone, notice }: {onLogin: (session: Session) => void; phone: boolean; notice?: string}) {
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError("");
    try {
      const { token, role, organizationId, accountId } = await api<Omit<Session, "email">>("/login", undefined,
        { method: "POST", body: JSON.stringify({ email, password }) });
      if (role === "DRIVER" && (!organizationId || !/^[1-9][0-9]*$/.test(accountId))) {
        throw new Error("FleetTrack is updating. Reload this page and try again.");
      }
      onLogin({ email, token, role, organizationId, accountId });
    } catch (error) {
      setError((error as Error).message);
    } finally { setBusy(false); }
  }
  return <main className="phone-page"><form className="phone-card" onSubmit={submit}>
    <header className="phone-header"><span className="brand-mark"><Icon name="truck" /></span><strong>FleetTrack</strong>
      <div className="header-actions"><ThemeToggle /></div></header>
    <h1>{phone ? "Driver GPS" : "Fleet operations"}</h1>
    <p>{phone ? "Use your driver account to share your GPS." : "Use your fleet account to monitor vehicles."}</p>
    <label>Email<input type="email" autoComplete="username" required value={email} onChange={e => setEmail(e.target.value)} /></label>
    <label>Password<input type="password" autoComplete="current-password" required value={password} onChange={e => setPassword(e.target.value)} /></label>
    {notice && <p role="status">{notice}</p>}
    {error && <p className="error" role="alert">{error}</p>}
    <button className="primary" disabled={busy}>{busy ? "Signing in…" : "Sign in"}</button>
  </form></main>;
}

function Status({ value }: {value: string}) {
  return <span className={"status " + value.toLowerCase()}><i />{displayStatus(value)}</span>;
}

function MapFocus({ target, history, range = "", roadPoints = [] }: {target?: Vehicle; history?: History; range?: string; roadPoints?: [number, number][]}) {
  const map = useMap();
  const fitted = useRef("");
  const key = target ? target.id + range : "";
  useEffect(() => {
    if (!key) { fitted.current = ""; return; }
    if (fitted.current === key || !history) return;
    const points = [...history.positions.map(position), ...roadPoints];
    if (points.length) {
      map.fitBounds(points, { padding: [24, 24], maxZoom: 17, animate: false });
    } else if (target?.latitude != null && target.longitude != null) {
      map.setView(position(target), 15, { animate: false });
    }
    fitted.current = key;
  }, [map, key, target, history, roadPoints]);
  return null;
}

function FleetMap({ vehicles = [], selected, history, select, range }: {
  vehicles?: Vehicle[]; selected?: Vehicle; history?: History; select?: (id: string) => void; range?: string;
}) {
  const palette = useMapColors();
  const colors: Record<string,string> = {CONFIRMED:palette.confirmed,RECOVERED:palette.recovered,ESTIMATED:palette.estimated};
  const measured = history?.positions ?? [];
  const gaps = history?.reconstructions.filter(gap => gap.active) ?? [];
  const gapTimes = gaps.map(gap => [Date.parse(gap.start_at), Date.parse(gap.end_at)]);
  const signals = history?.signals ?? [];
  let signalIndex = 0;
  let lost = false;
  const simulation = useMemo(() => history?.positions.some(point =>
    point.simulated || /^sim-[0-9]{3}:/.test(point.source_window ?? "")) ? vehicleTimeline(
      history.positions.map(point => ({...point,time:point.recorded_at})), history.reconstructions, history.signals
    ) : undefined,[history]);
  const roads = new Map(simulation?.fixes.filter(fix => fix.road).map(fix => [fix.at, fix.road!.map(positionCoordinates)]));
  const lines: Record<string, [number, number][][]> = {};
  measured.slice(1).forEach((point, index) => {
    const previous = measured[index];
    const begin = Date.parse(previous.recorded_at);
    const end = Date.parse(point.recorded_at);
    while (signalIndex < signals.length && Date.parse(signals[signalIndex].recorded_at) <= begin) {
      lost = signals[signalIndex++].gps_status === "LOST";
    }
    let missing = lost;
    while (signalIndex < signals.length && Date.parse(signals[signalIndex].recorded_at) < end) {
      lost = signals[signalIndex++].gps_status === "LOST";
      missing ||= lost;
    }
    if (previous.source_window !== point.source_window || missing || end <= begin) return;
    const isSimulation = previous.simulated || point.simulated ||
      [previous,point].some(fix => /^sim-[0-9]{3}:/.test(fix.source_window ?? ""));
    if (!isSimulation && (end - begin > 600000 || gapTimes.some(([a, b]) => a < end && b > begin))) return;
    const road = isSimulation ? roads.get(end) : [position(previous),position(point)];
    if (!road) return;
    const style = end - begin > 20000 ? "BETWEEN" : point.provenance;
    const paths = (lines[style] ??= []);
    const last = paths.at(-1);
    const startPoint = road[0];
    const lastPoint = last?.at(-1);
    if (last && lastPoint?.[0] === startPoint[0] && lastPoint?.[1] === startPoint[1]) last.push(...road.slice(1));
    else paths.push([...road]);
  });
  return <MapContainer center={dublin} zoom={14} scrollWheelZoom={false} zoomControl={false}>
    <TileLayer attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors' url="https://tile.openstreetmap.org/{z}/{x}/{y}.png" />
    <ZoomControl position="bottomright" />
    <MapFocus target={selected} history={history} range={range} roadPoints={[...roads.values()].flat()} />
    {Object.entries(lines).map(([style, paths]) => <Polyline key={style} smoothFactor={0} positions={paths}
      pathOptions={{ color: colors[style] ?? palette.sparse, dashArray: style === "BETWEEN" ? "3 7" : undefined, weight: 5 }} />)}
    {measured.length > 0 && <>
      <CircleMarker center={position(measured[0])} radius={6} pathOptions={{ color: colors.CONFIRMED }}>
        <Tooltip>First fix · {time(measured[0].recorded_at)}</Tooltip>
      </CircleMarker>
      {measured.length > 1 && <CircleMarker center={position(measured[measured.length - 1])} radius={6}
        pathOptions={{ color: palette.finish }}><Tooltip>Last fix · {time(measured[measured.length - 1].recorded_at)}</Tooltip></CircleMarker>}
    </>}
    {simulation ? simulation.gaps.map(gap => gap.positions &&
      <Polyline key={gap.begin} smoothFactor={0} positions={gap.positions.map(position)}
        pathOptions={{color:colors.ESTIMATED,dashArray:"7 9",weight:5}} />) : gaps.map(attempt => {
      const result = resultOf(attempt);
      return result?.positions.length ? <Polyline key={attempt.id} smoothFactor={0} positions={result.positions.map(position)} pathOptions={{ color: colors.ESTIMATED, dashArray: "7 9", weight: 5 }} /> : null;
    })}
    {vehicles.filter(vehicle => vehicle.latitude != null && vehicle.longitude != null).map(vehicle => (
      <Marker key={vehicle.id} position={position(vehicle)} alt={vehicle.name} title={vehicle.name}
        icon={vehicleMarkers[selected?.id === vehicle.id ? "selected" :
          vehicle.connectivity === "OFFLINE" ? "offline" : vehicle.gps === "LOST" ? "warning" : "online"]}
        eventHandlers={{click:() => select?.(vehicle.id)}}>
        <Tooltip>{vehicle.name} · {vehicle.recorded_at ? time(vehicle.recorded_at) : "No fix"}</Tooltip>
      </Marker>
    ))}
  </MapContainer>;
}

function Dashboard({ vehicles, attempts, selected, select, token, openHistory, updatedAt, connected }: {
  vehicles: Vehicle[]; attempts: Attempt[]; selected?: Vehicle; select: (id: string) => void;
  token: string; openHistory: () => void; updatedAt: number; connected: boolean;
}) {
  const [search, setSearch] = useState("");
  const [fleet, setFleet] = useState("");
  const filtered = vehicles.filter(item => (!fleet || item.fleet === fleet) &&
    (item.name + item.id).toLowerCase().includes(search.toLowerCase()));
  const totals = [vehicles.length, vehicles.filter(item => item.connectivity === "ONLINE").length,
    vehicles.filter(item => item.connectivity === "OFFLINE").length,
    vehicles.filter(item => item.gps === "LOST").length];
  const route = useRouteHistory(token, selected, connected);
  return <>
    <section className="metrics" aria-label="Fleet totals">
      {metricLabels.map((label, index) => (
        <div className={`metric ${metricColors[index]}`} key={label}>
          <span className="metric-icon"><Icon name={metricIcons[index]} /></span>
          <div className="metric-value"><span>{label}</span><strong>{updatedAt ? totals[index] : "—"}</strong></div>
        </div>
      ))}
    </section>
    <div className="dashboard">
      <section className="panel map-panel"><div className="panel-head"><div className="map-heading"><h2>{selected ? selected.name : "Live map"}</h2>
        {selected && <RouteStatus selected={selected} route={route} />}</div>
        <span className="count-pill">GPS telemetry</span></div>
        <div className="map-frame">
          <FleetMap vehicles={filtered} selected={selected} select={select} history={route.data} />
          <div className="map-key" aria-label="Map route legend">
            <span className="key-measured">Measured</span><span className="key-recovered">Recovered</span><span className="key-estimated">Estimated</span>
          </div>
        </div>
      </section>
      <section className="panel roster"><div className="panel-head"><h2>Vehicles</h2><span className="count-pill">{filtered.length} shown</span></div>
        <div className="filters"><div className="search-field"><Icon name="search" /><input aria-label="Search vehicles" placeholder="Search vehicles" value={search} onChange={e => setSearch(e.target.value)} /></div>
          <select aria-label="Filter by fleet" value={fleet} onChange={e => setFleet(e.target.value)}>
            <option value="">All fleets</option>{[...new Set(vehicles.map(item => item.fleet))].map(item => item && <option key={item}>{item}</option>)}
          </select></div>
        <div className="vehicle-list">
          {!filtered.length && <p className="empty">No vehicles match these filters.</p>}
          {filtered.map(item => <button key={item.id} className={"vehicle " + (selected?.id === item.id ? "selected" : "")}
            aria-pressed={selected?.id === item.id} onClick={() => select(item.id)}>
            <span className="vehicle-icon"><Icon name="truck" /></span>
            <span className="vehicle-name"><strong>{item.name}</strong><small><Icon name="clock" />{item.recorded_at ? time(item.recorded_at) : "Awaiting GPS fix"}</small></span>
            <span className="vehicle-state"><Status value={item.connectivity} /><small>{item.gps} · {item.speed_kmh == null ? "—" : Math.round(item.speed_kmh) + " km/h"}</small></span>
          </button>)}
        </div>
        {selected && <div className="vehicle-detail">
          <div className="vehicle-detail-title"><h3>{selected.name}</h3><Status value={selected.connectivity} /></div>
          {selected.device_name && selected.device_name !== selected.name && <small>GPS · {selected.device_name}</small>}
          <div className="vehicle-fix"><Icon name="location" /><span>Last confirmed fix</span>
            <strong>{selected.recorded_at ? time(selected.recorded_at) : "No fix"}</strong></div>
          {selected.gps === "LOST" && <div className="vehicle-warning"><Icon name="alert" />GPS signal lost</div>}
          <button className="primary with-icon" disabled={!selected.device_id && !selected.has_phone_history} onClick={openHistory}><Icon name="history" />Route history</button>
        </div>}
      </section>
    </div>
    <section className="panel"><div className="panel-head"><h2>Recent GPS events</h2></div>
      {attempts.length ? <AttemptList attempts={attempts.slice(0, 5)} /> : <p className="empty">No reconstruction attempts yet.</p>}
    </section>
  </>;
}

function AttemptList({attempts}: {attempts: Attempt[]}) {
  return <div className="attempts">{attempts.map(item => {
    const result = resultOf(item);
    return <div className="attempt" key={item.id}>
      <strong>{time(item.start_at)} – {time(item.end_at)}</strong><Status value={item.status} />
      <span>{result?.qualityScore == null ? "—" : `Score ${result.qualityScore.toFixed(2)}`}</span>
      <span>{result?.processingTimeMs == null ? "" : `${result.processingTimeMs} ms`}</span>
    </div>;
  })}</div>;
}

function useRouteHistory(token: string, selected: Vehicle | undefined, connected: boolean, from = "", to = "") {
  const client = useQueryClient();
  const id = selected?.id, device = selected?.device_id;
  useEffect(() => {
    if (!id) return;
    const invalidate = () => { void client.invalidateQueries({queryKey:["history",id]},{cancelRefetch:false}); };
    function change(event: Event) {
      const detail = (event as CustomEvent<FleetChange>).detail;
      // Closed ranges may contain data from a device no longer assigned to the vehicle.
      if (detail.topics.includes("history") && (from || to || selected?.has_phone_history ||
          detail.devices === null || (device && detail.devices.includes(device)))) invalidate();
    }
    window.addEventListener("fleet:live-change",change);
    window.addEventListener("fleet:live-resync",invalidate);
    return () => {
      window.removeEventListener("fleet:live-change",change);
      window.removeEventListener("fleet:live-resync",invalidate);
    };
  },[client,id,device,selected?.has_phone_history,from,to]);
  return useQuery({ queryKey: ["history", id, from, to], enabled: Boolean(selected?.device_id || selected?.has_phone_history),
    queryFn: () => {
      const params = new URLSearchParams();
      if (from) params.set("from", new Date(from).toISOString());
      if (to) params.set("to", new Date(to).toISOString());
      return api<History>(`/vehicles/${encodeURIComponent(selected!.id)}/history?${params}`, token);
    }, refetchInterval: !connected && !to ? 15000 : false });
}

function RouteStatus({ selected, route }: {selected?: Vehicle; route: ReturnType<typeof useRouteHistory>}) {
  if (!selected) return <p className="empty">Select a GPS device to view its route.</p>;
  if (!selected.device_id && !selected.has_phone_history) return <p className="empty">No GPS device is assigned to this vehicle.</p>;
  if (route.isError) return <p className="error empty" role="alert">{route.error.message}</p>;
  if (route.isPending) return <p className="empty" role="status">Loading route…</p>;
  const count = route.data?.positions.length ?? 0;
  return <p className="empty" role="status">{count === 0 ? "No recorded positions in this period." :
    count === 1 ? "One recorded position. A route needs at least two fixes." :
    `${count.toLocaleString()} recorded positions${route.data?.truncated ? " shown. Narrow the date range to view earlier fixes." : "."}`}</p>;
}

function TripHistory({ token, vehicles, selected, select, connected }: {
  token: string; vehicles: Vehicle[]; selected?: Vehicle; select: (id: string) => void; connected: boolean;
}) {
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const query = useRouteHistory(token, selected, connected, from, to);
  const model=useMemo(() => query.data ? vehicleTimeline(query.data.positions.map(point => ({...point,time:point.recorded_at})),
    query.data.reconstructions,query.data.signals) : undefined,[query.data]);
  return <section className="panel">
    <div className="panel-head wrap"><h2>Route history</h2>
      <label>GPS device<select value={selected?.device_id || selected?.has_phone_history ? selected.id : ""} onChange={event => select(event.target.value)}><option value="">Choose vehicle or device</option>
        {vehicles.filter(item => item.device_id || item.has_phone_history).map(item => <option value={item.id} key={item.id}>{item.name}{item.archived_phone ? " (standalone history)" : ""}</option>)}</select></label>
      <label>From<input type="datetime-local" value={from} onChange={e => setFrom(e.target.value)} /></label>
      <label>To<input type="datetime-local" value={to} onChange={e => setTo(e.target.value)} /></label>
    </div>
    <RouteStatus selected={selected} route={query} />
    {model && <div className="vehicle-replay"><RouteReplay key={`${selected?.id}|${from}|${to}`} model={model} /></div>}
    <AttemptList attempts={query.data?.reconstructions ?? []} />
  </section>;
}

const simulationFields = [
  ["vehicles", "Vehicles", 3, 1, 100, 1], ["intervalSeconds", "GPS interval (seconds)", 4, 1, 60, 1],
  ["simulationSpeed", "Simulation speed", 1, .2, 5, .1], ["gpsFailureSeconds", "GPS outage (seconds)", 22, 1, 900, 1],
  ["internetFailureSeconds", "Internet outage (seconds)", 35, 1, 900, 1], ["failureProbability", "Failure probability", .025, 0, 1, .005],
  ["noiseMeters", "GPS noise along road (metres)", 4, 0, 200, 1], ["latencySeconds", "Delivery latency (seconds)", 0, 0, 60, 1],
  ["duplicateProbability", "Duplicate probability", 0, 0, 1, .05],
] as const;

function Simulation({ token }: { token: string }) {
  const settings = useQuery({queryKey: ["simulation"], queryFn: () => api<Record<string, number | string>>("/simulation", token)});
  const client = useQueryClient();
  const vehicles=useSimulationVehicles(token);
  const cleanupPending=Boolean(vehicles.data?.some(row => row.state==="PENDING"));
  const [values, setValues] = useState<Record<string, number>>({});
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  async function control(state: string) {
    setBusy(true);
    try {
      const options = Object.fromEntries(simulationFields.map(([key, , fallback]) => [key, values[key] ?? settings.data?.[key] ?? fallback]));
      await api("/simulation", token, {method: "PUT", body: JSON.stringify({...options, state})});
      await client.invalidateQueries({queryKey: ["simulation"]});
      setMessage(`Simulator command sent · ${state}`);
    } catch (error) { setMessage((error as Error).message); }
    finally { setBusy(false); }
  }
  return <section className="panel">
    <div className="panel-head"><h2>Simulation controls</h2><Status value={String(settings.data?.state ?? "running")} /></div>
    <div className="settings">{simulationFields.map(([key, label, fallback, min, max, step]) => <label key={key}>{label}
      <input type="number" min={min} max={max} step={step} value={values[key] ?? settings.data?.[key] ?? fallback}
        onChange={event => setValues({...values, [key]: Number(event.target.value)})} /></label>)}</div>
    <div className="legend">{[["running","Start"],["paused","Pause"],["stopped","Stop"],["reset","Reset"]].map(([value,label]) =>
      <button key={value} className={value === "running" ? "primary" : "secondary"} disabled={busy || (value==="running" && cleanupPending)} onClick={() => void control(value)}>{label}</button>)}</div>
    {cleanupPending && <p className="empty" role="status">Start is unavailable until simulator storage cleanup finishes.</p>}
    {message && <p className="empty" role="status">{message}</p>}
    <SimulationCleanup token={token} vehicles={vehicles} />
  </section>;
}

function App() {
  const mobile = window.location.pathname === "/driver" || window.location.pathname === "/driver/";
  const sessionKey = "fleettrack-session-v2";
  const [session, setSession] = useState<Session | null>(() => {
    const stored = JSON.parse(sessionStorage.getItem(sessionKey) || "null") as Session | null;
    return stored?.role === "ADMIN"
      || (stored?.role === "DRIVER" && stored.organizationId && /^[1-9][0-9]*$/.test(stored.accountId)) ? stored : null;
  });
  useEffect(() => {
    if (!session) return;
    if (session.role === "DRIVER" && !mobile) window.location.replace("/driver");
    if (session.role !== "DRIVER" && mobile) window.location.replace("/");
  }, [session, mobile]);
  const [notice,setNotice] = useState<string>();
  const signOut = useCallback((reason?: string) => {
    sessionStorage.removeItem(sessionKey); queryClient.clear(); setNotice(reason); setSession(null);
  },[sessionKey]);
  if (!session) return <Login phone={mobile} notice={notice} onLogin={value => {
    sessionStorage.setItem(sessionKey, JSON.stringify(value)); setSession(value);
  }} />;
  if ((session.role === "DRIVER") !== mobile) return null;
  if (mobile) return <Phone key={session.token} token={session.token} organizationId={session.organizationId} accountId={session.accountId} email={session.email} signOut={signOut} />;
  return <ControlRoom session={session} signOut={signOut} />;
}

const displayPage = (page: string) => page === "Overview" ? "Live fleet" : page;

function WorkspaceNavigation({page, session, navigate, signOut}: {
  page: string; session: Session; navigate: (page: string) => void; signOut: () => void;
}) {
  const drawer = useRef<HTMLDialogElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const [expanded, setExpanded] = useState(false);
  const close = () => drawer.current?.close();
  useEffect(() => {
    const small = window.matchMedia("(max-width: 768px)");
    const dismissOnResize = () => { if (!small.matches) drawer.current?.close(); };
    small.addEventListener("change", dismissOnResize);
    return () => small.removeEventListener("change", dismissOnResize);
  }, []);
  const brand = <div className="brand"><span className="brand-mark"><Icon name="truck" /></span><span>FleetTrack</span></div>;
  const contents = <><span className="nav-caption">Workspace</span>
    <nav aria-label="Main navigation">{pages.map((item, index) => (!["Trips","Inventory"].includes(item) || session.role === "ADMIN") &&
      <button key={item} type="button" aria-current={page === item ? "page" : undefined} onClick={() => {
        navigate(item); close();
      }}><Icon name={pageIcons[index]} />{displayPage(item)}</button>)}</nav>
    <div className="account">
      <span className="avatar" aria-hidden="true">{session.email.slice(0, 2).toUpperCase()}</span>
      <div className="account-details"><strong title={session.email}>{session.email.split("@")[0]}</strong><small>{displayStatus(session.role)}</small></div>
      <button className="quiet sign-out" type="button" title="Sign out" aria-label="Sign out" onClick={() => signOut()}><Icon name="logout" /></button>
    </div></>;
  return <>
    <aside className="desktop-nav">{brand}{contents}</aside>
    <header className="mobile-topbar">
      <button ref={trigger} className="quiet nav-icon" type="button" aria-label="Open navigation"
        aria-haspopup="dialog" aria-controls="mobile-navigation" aria-expanded={expanded}
        onClick={() => { drawer.current?.showModal(); setExpanded(true); }}><Icon name="menu" /></button>
      {brand}
      <ThemeToggle />
    </header>
    <dialog ref={drawer} id="mobile-navigation" className="mobile-drawer" aria-label="FleetTrack navigation"
      onClose={() => {
        setExpanded(false);
        if (trigger.current?.getClientRects().length) trigger.current.focus();
      }} onClick={event => { if (event.target === event.currentTarget) close(); }}>
      <div className="drawer-inner"><div className="drawer-head">{brand}
        <button className="quiet nav-icon" type="button" autoFocus aria-label="Close navigation" onClick={close}><Icon name="close" /></button>
      </div>{contents}</div>
    </dialog>
  </>;
}

const outcomeColors = ["var(--online)", "var(--warn)", "var(--danger)", "var(--muted)"];

function ControlRoom({session, signOut}: {session: Session; signOut: (reason?: string) => void}) {
  const [page, setPage] = useState(pages[0]);
  const [tripTarget,setTripTarget] = useState("");
  const [id, setId] = useState("");
  const [connected, setConnected] = useState(false);
  const client = useQueryClient();
  useEffect(() => {
    let active = true;
    let timer: number | undefined;
    let socket: WebSocket | undefined;
    function connect() {
      let ready = false;
      socket = new WebSocket(`${location.protocol === "https:" ? "wss:" : "ws:"}//${location.host}/ws`);
      socket.onopen = () => socket?.send(session.token);
      socket.onmessage = event => {
        if (!active) return;
        const message = parseFleetMessage(event.data);
        if (!message) return;
        if (!ready && message.type !== "change") {
          ready = true;
          setConnected(true);
          void client.invalidateQueries({queryKey:["vehicles"]},{cancelRefetch:false});
          void client.invalidateQueries({queryKey:["analytics"]},{cancelRefetch:false});
          window.dispatchEvent(new Event("fleet:live-resync"));
        }
        if (message.type === "change" || message.type === "legacy") {
          const detail: FleetChange = message.type === "change" ? message : {topics:["vehicles","history","trips","analytics"],devices:null};
          for (const topic of ["vehicles","analytics"]) if (detail.topics.includes(topic)) {
            void client.invalidateQueries({queryKey:[topic]},{cancelRefetch:false});
          }
          window.dispatchEvent(new CustomEvent<FleetChange>("fleet:live-change",{detail}));
        }
      };
      socket.onclose = event => {
        if (!active) return;
        if (event.code === 1008) { signOut("Your session ended. Sign in again."); return; }
        setConnected(false);
        window.dispatchEvent(new Event("fleet:live-offline"));
        timer = window.setTimeout(connect, 5000);
      };
    }
    connect();
    return () => { active = false; window.clearTimeout(timer); socket?.close(); };
  }, [session.token, client, signOut]);
  const vehiclesVisible = ["Overview","Trip history","Trips","Alerts"].includes(page);
  const vehiclesQuery = useQuery({queryKey:["vehicles"],queryFn:()=>api<Vehicle[]>("/vehicles",session.token),
    enabled:vehiclesVisible,refetchInterval:connected ? false : 4500,staleTime:connected ? Infinity : 0});
  useEffect(() => {
    if (vehiclesQuery.error instanceof ApiError && vehiclesQuery.error.status === 401) {
      signOut("Your session ended. Sign in again.");
    }
  },[vehiclesQuery.error,signOut]);
  const analytics = useQuery({queryKey:["analytics"],queryFn:()=>api<{attempts: Attempt[]}>("/analytics",session.token),
    enabled:page==="Overview" || page==="Reconstruction",refetchInterval:connected ? false : 8000,
    staleTime:connected ? Infinity : 0});
  const [clock,updateClock] = useState(Date.now);
  const observedAt = vehiclesQuery.dataUpdatedAt;
  const elapsed = Math.max(0,clock-observedAt);
  const nextTransition = nextVehicleTransition(vehiclesQuery.data ?? [],elapsed);
  const transitionAt = nextTransition == null ? undefined : observedAt+elapsed+nextTransition;
  useEffect(() => {
    const advance = () => updateClock(Date.now());
    window.addEventListener("focus",advance);
    document.addEventListener("visibilitychange",advance);
    const timer = transitionAt == null ? undefined : window.setTimeout(advance,Math.max(0,transitionAt-Date.now())+5);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener("focus",advance);
      document.removeEventListener("visibilitychange",advance);
    };
  },[transitionAt]);
  useEffect(() => updateClock(Date.now()),[observedAt]);
  const vehicles = (vehiclesQuery.data ?? []).map(item=>ageVehicle(item,elapsed));
  const attempts = analytics.data?.attempts ?? [];
  const selected = vehicles.find(item => item.id === id);
  const counts = ["RECONSTRUCTED","UNKNOWN","FAILED","SUPERSEDED"].map(status => ({status: displayStatus(status), count: attempts.filter(item => item.status === status).length}));
  return <div className="shell">
    <WorkspaceNavigation page={page} session={session} navigate={next=>{setTripTarget("");setPage(next);}} signOut={signOut} />
    <main className="workspace">
      <header className="workspace-head"><div className="workspace-title">
        <span className="workspace-context">Operations</span><span className="workspace-divider" aria-hidden="true">/</span>
        <h1>{displayPage(page)}</h1></div>
        <div className="header-actions">
          {page === "Overview" && vehiclesQuery.dataUpdatedAt > 0 && <span className={`connection-pill ${connected ? "connected" : ""}`}>
            <i />{vehiclesQuery.isError ? "Connection interrupted" : connected ? "Live" : "Polling"} · {time(new Date(vehiclesQuery.dataUpdatedAt).toISOString())}
          </span>}
          <span className="desktop-theme"><ThemeToggle /></span>
        </div></header>
      <div className="workspace-content">
        {vehiclesVisible && vehiclesQuery.isError && <p className="error" role="alert">{vehiclesQuery.error.message}</p>}
        {page === "Overview" && <Dashboard vehicles={vehicles.filter(item => !item.archived_phone)} attempts={attempts} selected={selected?.archived_phone ? undefined : selected} select={setId}
          token={session.token} connected={connected} updatedAt={vehiclesQuery.dataUpdatedAt} openHistory={() => setPage("Trip history")} />}
        {page === "Trip history" && <TripHistory token={session.token} connected={connected} vehicles={vehicles} selected={selected} select={setId} />}
        {page === "Reconstruction" && <section className="panel">
          <div className="panel-head"><h2>Reconstruction outcomes</h2><span>{attempts.length} recent attempts</span></div>
          <div className="chart"><ResponsiveContainer width="100%" height={240}><BarChart data={counts}>
            <defs>{outcomeColors.map((color, index) => <pattern key={color} id={`outcome-${index}`}
              width="5" height="5" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
              <rect width="5" height="5" fill={color} fillOpacity=".15" />
              <path d="M0 0v5" stroke={color} strokeWidth="2" />
            </pattern>)}</defs>
            <CartesianGrid stroke="var(--border)" strokeDasharray="3 3" vertical={false} />
            <XAxis dataKey="status" tick={{fill:"var(--muted)",fontSize:12}} stroke="var(--border)" />
            <YAxis allowDecimals={false} tick={{fill:"var(--muted)",fontSize:12}} stroke="var(--border)" />
            <ChartTooltip cursor={{fill:"var(--hover)"}} contentStyle={{background:"var(--surface)", borderColor:"var(--border)",
              borderRadius:6, color:"var(--text)"}} itemStyle={{color:"var(--muted)"}} />
            <Bar dataKey="count" name="Attempts" maxBarSize={62} isAnimationActive={false}>
              {counts.map((entry, index) => <Cell key={entry.status} fill={`url(#outcome-${index})`} stroke={outcomeColors[index]} />)}
            </Bar>
          </BarChart></ResponsiveContainer></div>
          <ul className="outcome-legend" aria-label="Reconstruction totals">{counts.map(item =>
            <li key={item.status}><span>{item.status}</span><strong>{analytics.data ? item.count : "—"}</strong></li>)}</ul>
          <AttemptList attempts={attempts} />
        </section>}
        {page === "Simulation" && <Simulation token={session.token} />}
        {page === "Inventory" && <InventoryWorkspace token={session.token} />}
        {page === "Administration" && <Administration token={session.token} />}
        {page === "Alerts" && <OperationalAlerts token={session.token}
          hasVehicle={vehicleId=>vehicles.some(item=>item.id===vehicleId&&!item.archived_phone)}
          openVehicle={vehicleId=>{setId(vehicleId);setPage("Overview");}}
          openTrip={tripId=>{setTripTarget(tripId);setPage("Trips");}} />}
        {page === "Work hours" && <WorkHours token={session.token} admin />}
        {page === "Trips" && <AdminTrips liveConnected={connected} token={session.token} vehicles={vehicles} initialTripId={tripTarget} />}
      </div>
    </main>
  </div>;
}

createRoot(document.getElementById("root")!).render(<QueryClientProvider client={queryClient}><ThemeProvider><App /></ThemeProvider></QueryClientProvider>);
