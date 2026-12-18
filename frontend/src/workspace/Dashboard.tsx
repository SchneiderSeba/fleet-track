import { useState } from "react";
import { Icon, type IconName } from "../Icon";
import { FleetMap } from "./FleetMap";
import { AttemptList } from "./Reconstruction";
import { RouteStatus, useRouteHistory } from "./RouteHistory";
import { Status, time } from "./presentation";
import type { Attempt, Vehicle } from "./types";

const metricLabels = ["Total vehicles", "Vehicles online", "Vehicles offline", "GPS alerts"];
const metricIcons: IconName[] = ["truck", "wifi", "offline", "alert"];
const metricColors = ["total", "green", "slate", "amber"];

export function Dashboard({ vehicles, attempts, selected, select, token, openHistory, updatedAt, connected }: {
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
