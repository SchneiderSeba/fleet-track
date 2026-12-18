import { useEffect, useMemo, useRef } from "react";
import { CircleMarker, MapContainer, Marker, Polyline, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { divIcon } from "leaflet";
import { useMapColors } from "../Theme";
import { vehicleTimeline } from "../routeReplay";
import { position, positionCoordinates, resultOf, time } from "./presentation";
import type { History, Vehicle } from "./types";

const dublin: [number, number] = [53.3498, -6.2603];

// Keep marker markup static: vehicle names are rendered by React in tooltips, not interpolated here.
const truckMarker = '<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M3 5h11v12H7m-4 0H2V5h1m11 4h4l4 4v4h-3m-5 0h1"/><circle cx="6" cy="17" r="2"/><circle cx="17" cy="17" r="2"/></svg>';
const vehicleMarkers = {
  online:divIcon({className:"fleet-marker",html:truckMarker,iconSize:[31,31]}),
  offline:divIcon({className:"fleet-marker marker-offline",html:truckMarker,iconSize:[31,31]}),
  warning:divIcon({className:"fleet-marker marker-warning",html:truckMarker,iconSize:[31,31]}),
  selected:divIcon({className:"fleet-marker marker-selected",html:truckMarker,iconSize:[35,35]}),
};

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

export function FleetMap({ vehicles = [], selected, history, select, range }: {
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
