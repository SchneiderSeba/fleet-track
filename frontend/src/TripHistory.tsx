import { useMemo } from "react";
import { useQuery } from "@tanstack/react-query";
import { api } from "./api";
import { Efficiency, TripEfficiencyPanel } from "./TripEfficiency";
import { RouteReplay } from "./RouteReplay";
import { timelineOf, type ReplayFix, type ReplayGap, type ReplacedEstimate } from "./routeReplay";

type History = {
  points: (ReplayFix & {simulated?: boolean; simulationTrace?: string | null})[];
  gaps: ReplayGap[];
  replacedEstimates?: ReplacedEstimate[];
  stops: { start: string; end: string; seconds: number }[];
  plannedRoute: { coordinates: [number, number][] } | null;
  vehicleProfile: string | null;
  elapsedSeconds: number;
  movingSeconds: number;
  unknownSeconds: number;
  motion?: {movingSeconds: number; stoppedSeconds: number; transitionSeconds: number; unknownSpeedSeconds: number};
  truncated: boolean;
  efficiency?: Efficiency;
};

const clock = (at: string) => new Date(at).toLocaleTimeString();

function duration(seconds: number) {
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor(seconds / 60) % 60;
  return [hours && `${hours}h`, minutes && `${minutes}m`, `${seconds % 60}s`].filter(Boolean).join(" ");
}

function AssignedReplay({history}: {history:History}) {
  const timeline=useMemo(() => timelineOf(history.points.map(point => ({...point,simulation_trace:point.simulationTrace})),history.gaps,history.replacedEstimates),[history]);
  const planned=useMemo(() => history.plannedRoute?.coordinates.map(([lon,lat]): [number,number] => [lat,lon]),[history.plannedRoute]);
  return <RouteReplay model={timeline} planned={planned} />;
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
      {history.motion && <>
        <div><dt>Observed stopped time</dt><dd>{duration(history.motion.stoppedSeconds) || "0s"}</dd></div>
        <div><dt>Starting or stopping</dt><dd>{duration(history.motion.transitionSeconds) || "0s"}</dd></div>
        <div><dt>Time with unmeasured speed</dt><dd>{duration(history.motion.unknownSpeedSeconds) || "0s"}</dd></div>
      </>}
      <div><dt>GPS time without a route</dt><dd>{duration(history.unknownSeconds)}</dd></div>
      <div><dt>GPS stops</dt><dd>{history.efficiency?.observedStops ?? "Not available"}</dd></div>
    </dl>
    <p>{history.plannedRoute ? `${deviations} off-route GPS fixes${deviations > 200 ? " (first 200 shown on the map)" : ""}.`
      : "Off-route comparison requires a planned line."}</p>
    {!history.vehicleProfile && <p>Unavailable vehicle profile. Unobserved sections stay unknown.</p>}
    {history.truncated && <p role="status">Showing the first 20,000 fixes. Observed statistics cover those fixes.</p>}
    {!history.points.length && <p>No GPS fixes recorded for this trip yet.</p>}
    <AssignedReplay key={id} history={history} />
    {history.stops.length > 0 && <details><summary>GPS stops</summary><ul>
      {history.stops.map(stop => <li key={stop.start}>{clock(stop.start)} – {clock(stop.end)} · {duration(stop.seconds)}</li>)}
    </ul></details>}
    {history.gaps.length > 0 && <details><summary>GPS gaps</summary><ul>
      {history.gaps.map(gap => <li key={gap.start}>{clock(gap.start)} – {clock(gap.end)} · {gap.status === "UNKNOWN" ? "Unknown" : "Estimated"} · {gap.reason}</li>)}
    </ul></details>}
  </section>;
}
