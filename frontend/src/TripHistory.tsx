import { useEffect, useRef } from "react";
import { useQuery } from "@tanstack/react-query";
import { CircleMarker, MapContainer, Polyline, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { api } from "./api";
import { useMapColors } from "./Theme";
import { Efficiency, TripEfficiencyPanel } from "./TripEfficiency";

type Coordinate = { latitude: number; longitude: number };
type Point = Coordinate & { time: string; provenance: string; offRoute: boolean; signalGap: boolean };
type Gap = { start: string; end: string; status: "UNKNOWN" | "ESTIMATED"; positions: Coordinate[] | null };
type History = {
  points: Point[];
  gaps: Gap[];
  stops: { start: string; end: string; seconds: number }[];
  plannedRoute: { coordinates: [number, number][] } | null;
  vehicleProfile: string | null;
  elapsedSeconds: number;
  movingSeconds: number;
  unknownSeconds: number;
  truncated: boolean;
  efficiency?: Efficiency;
};
type LatLng = [number, number];

const position = (point: Coordinate): LatLng => [point.latitude, point.longitude];
const clock = (at: string) => new Date(at).toLocaleTimeString();

function duration(seconds: number) {
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor(seconds / 60) % 60;
  return [hours && `${hours}h`, minutes && `${minutes}m`, `${seconds % 60}s`].filter(Boolean).join(" ");
}

function FitHistory({ points }: { points: LatLng[] }) {
  const map = useMap();
  const fitted = useRef(false);
  useEffect(() => {
    if (!points.length || fitted.current) return;
    map.fitBounds(points, { padding: [24,24], maxZoom: 17 });
    fitted.current = true;
  }, [map,points]);
  return null;
}

function HistoryMap({ history }: { history: History }) {
  const palette = useMapColors();
  const planned = history.plannedRoute?.coordinates.map(([lon,lat]): LatLng => [lat,lon]) ?? [];
  const measured: Record<string,LatLng[][]> = { CONFIRMED: [], RECOVERED: [] };
  const isolated = new Set(history.points);
  const cuts = new Set(history.gaps.map(gap => `${gap.start}|${gap.end}`));
  let running: LatLng[] | undefined;
  let previousType: string | undefined;
  for (let index=1;index<history.points.length;index++) {
    const a=history.points[index-1], b=history.points[index];
    if (cuts.has(`${a.time}|${b.time}`)) { running=undefined; continue; }
    if (!running || previousType !== b.provenance) {
      running = [position(a)];
      (measured[b.provenance] ??= []).push(running);
    }
    running.push(position(b));
    previousType = b.provenance;
    isolated.delete(a);
    isolated.delete(b);
  }
  const estimates=history.gaps.flatMap(gap => gap.positions ? [gap.positions.map(position)] : []);
  const bounds=[...planned,...history.points.map(position),...estimates.flat()];
  if (!bounds.length) return null;
  return <MapContainer center={bounds[0]} zoom={14} scrollWheelZoom={false} zoomControl={false} preferCanvas>
    <TileLayer attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors' url="https://tile.openstreetmap.org/{z}/{x}/{y}.png" />
    <ZoomControl position="bottomright" />
    <FitHistory points={bounds} />
    {planned.length > 0 && <Polyline positions={planned} pathOptions={{ color:palette.planned, dashArray:"6 7", weight:3 }} />}
    <Polyline positions={measured.CONFIRMED} pathOptions={{ color:palette.confirmed, weight:5 }} />
    <Polyline positions={measured.RECOVERED} pathOptions={{ color:palette.recovered, weight:5 }} />
    <Polyline positions={estimates} pathOptions={{ color:palette.estimated, dashArray:"8 8", weight:5 }} />
    {[...isolated].map((point,index) => <CircleMarker key={index} center={position(point)} radius={4}
      pathOptions={{ color:point.provenance === "RECOVERED" ? palette.recovered : palette.confirmed }} />)}
    {history.points.filter(point => point.offRoute).slice(0,200).map((point,index) => <CircleMarker key={index}
      center={position(point)} radius={5} pathOptions={{ color:palette.warning, fillOpacity:.6 }}><Tooltip>Off route · {clock(point.time)}</Tooltip></CircleMarker>)}
  </MapContainer>;
}

export function TripHistoryPanel({ id, token, driver }: { id: string; token: string; driver?: boolean }) {
  const query = useQuery({ queryKey: ["assigned-trip-history", Boolean(driver), id, token],
    queryFn: () => api<History>(`/${driver ? "phone" : "admin"}/trips/${id}/history`, token), refetchInterval: 10000 });
  if (query.isPending) return <p className="empty" role="status">Loading route history…</p>;
  if (query.isError) return <p className="empty error" role="alert">{query.error.message}</p>;
  const history=query.data;
  const deviations=history.points.filter(point => point.offRoute).length;
  return <section className="assigned-history">
    {history.efficiency && <TripEfficiencyPanel key={id} id={id} token={token} stats={history.efficiency} driver={driver} />}
    <h2>Route history</h2>
    <dl className="history-totals">
      <div><dt>Elapsed</dt><dd>{duration(history.elapsedSeconds)}</dd></div>
      <div><dt>Observed moving time</dt><dd>{duration(history.movingSeconds)}</dd></div>
      <div><dt>GPS time without a route</dt><dd>{duration(history.unknownSeconds)}</dd></div>
      <div><dt>Observed stops</dt><dd>{history.stops.length}</dd></div>
    </dl>
    <p>{history.plannedRoute ? `${deviations} off-route GPS fixes${deviations > 200 ? " (first 200 shown on the map)" : ""}.`
      : "Off-route comparison requires a planned line."}</p>
    {!history.vehicleProfile && <p>Unavailable vehicle profile. Unobserved sections stay unknown.</p>}
    {history.truncated && <p role="status">Showing the first 20,000 fixes. Observed statistics cover those fixes.</p>}
    {!history.points.length && <p>No GPS fixes recorded for this trip yet.</p>}
    <HistoryMap key={id} history={history} />
    <div className="legend" aria-label="Route legend">
      <span className="status confirmed">Confirmed GPS</span><span className="status recovered">Recovered GPS</span>
      <span className="status estimated">Estimated road path</span><span className="status unknown">Unknown</span>
      {history.plannedRoute && <><span className="status">Planned line</span><span className="status offline">Off-route fix</span></>}
    </div>
    {history.stops.length > 0 && <details><summary>Observed stops</summary><ul>
      {history.stops.map(stop => <li key={stop.start}>{clock(stop.start)} – {clock(stop.end)} · {duration(stop.seconds)}</li>)}
    </ul></details>}
    {history.gaps.length > 0 && <details><summary>GPS gaps</summary><ul>
      {history.gaps.map(gap => <li key={gap.start}>{clock(gap.start)} – {clock(gap.end)} · {gap.status === "UNKNOWN" ? "Unknown" : "Estimated"}</li>)}
    </ul></details>}
  </section>;
}
