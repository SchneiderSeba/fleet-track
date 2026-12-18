import { useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "../api";
import type { FleetChange } from "../fleetLive";
import { RouteReplay } from "../RouteReplay";
import { vehicleTimeline } from "../routeReplay";
import { AttemptList } from "./Reconstruction";
import type { History, Vehicle } from "./types";

export function useRouteHistory(token: string, selected: Vehicle | undefined, connected: boolean, from = "", to = "") {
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

export function RouteStatus({ selected, route }: {selected?: Vehicle; route: ReturnType<typeof useRouteHistory>}) {
  if (!selected) return <p className="empty">Select a GPS device to view its route.</p>;
  if (!selected.device_id && !selected.has_phone_history) return <p className="empty">No GPS device is assigned to this vehicle.</p>;
  if (route.isError) return <p className="error empty" role="alert">{route.error.message}</p>;
  if (route.isPending) return <p className="empty" role="status">Loading route…</p>;
  const count = route.data?.positions.length ?? 0;
  return <p className="empty" role="status">{count === 0 ? "No recorded positions in this period." :
    count === 1 ? "One recorded position. A route needs at least two fixes." :
    `${count.toLocaleString()} recorded positions${route.data?.truncated ? " shown. Narrow the date range to view earlier fixes." : "."}`}</p>;
}

export function TripHistory({ token, vehicles, selected, select, connected }: {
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
