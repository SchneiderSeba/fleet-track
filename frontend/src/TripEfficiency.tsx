import { FormEvent, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { api } from "./api";

type CostsInput = {
  plannedKm: number | null;
  estimatedFuelEur: number | null; estimatedTollsEur: number | null; estimatedHourlyEur: number | null;
  recordedFuelEur: number | null; recordedTollsEur: number | null; recordedHourlyEur: number | null;
};
type Cost = {
  fuelEur: number | null; tollsEur: number | null; hourlyEur: number | null; workSeconds: number | null;
  labourEur: number | null; totalEur: number | null; perKmEur: number | null;
};
export type Efficiency = {
  plannedKm: number | null; measuredKm: number | null; reconstructedKm: number | null; distancePartial: boolean;
  plannedSeconds: number; actualSeconds: number | null; observedStops: number | null;
  visits: {planned: number; visited: number; skipped: number; pending: number} | null;
  scheduleProgressPercent: number; costs?: {inputs: CostsInput; estimated: Cost; recorded: Cost};
};

const euros = new Intl.NumberFormat("en-IE",{style:"currency",currency:"EUR"});
const decimal = new Intl.NumberFormat("en-IE",{maximumFractionDigits:3});
const unknown = "Not available";
const currency = (value: number | null) => value === null ? unknown : euros.format(value);
const kilometres = (value: number | null) => value === null ? unknown : `${decimal.format(value)} km`;
const count = (value: number | null) => value === null ? unknown : String(value);

function duration(seconds: number | null) {
  if (seconds === null) return unknown;
  const minutes = Math.floor(seconds/60);
  const hours = Math.floor(minutes/60);
  if (!hours && !minutes) return `${seconds}s`;
  return [hours > 0 && `${hours}h`,minutes % 60 > 0 && `${minutes % 60}m`].filter(Boolean).join(" ");
}

const costFields: [keyof CostsInput,string][] = [
  ["estimatedFuelEur","Estimated fuel (€)"],["estimatedTollsEur","Estimated tolls (€)"],
  ["estimatedHourlyEur","Estimated labour rate (€/h)"],
  ["recordedFuelEur","Recorded fuel (€)"],["recordedTollsEur","Recorded tolls (€)"],
  ["recordedHourlyEur","Recorded labour rate (€/h)"],
];
const costRows: [string,keyof Cost,(value: number | null) => string][] = [
  ["Fuel","fuelEur",currency],["Tolls","tollsEur",currency],["Hourly rate","hourlyEur",currency],
  ["Work time attributed to trip","workSeconds",duration],["Labour","labourEur",currency],["Trip total","totalEur",currency],
  ["Cost per km","perKmEur",currency],
];

function TripCosts({ id, token, costs }: {id: string; token: string; costs: NonNullable<Efficiency["costs"]>}) {
  const client = useQueryClient();
  const [editing,setEditing] = useState(false);
  const [busy,setBusy] = useState(false);
  const [note,setNote] = useState("");
  const [error,setError] = useState("");
  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const values = Object.fromEntries([...new FormData(event.currentTarget)].map(([key,value]) => [key,String(value) || null]));
    setBusy(true);setError("");setNote("");
    try {
      await api(`/admin/trips/${id}/efficiency`,token,{method:"PUT",body:JSON.stringify(values)});
      await client.invalidateQueries({queryKey:["assigned-trip-history",false,id]});
      setEditing(false);setNote("Cost inputs saved.");
    } catch (failure) { setError((failure as Error).message); }
    finally { setBusy(false); }
  }
  return <section className="trip-efficiency-costs">
    <div className="panel-head wrap"><h3>Trip costs</h3>
      {!editing && <button className="secondary" onClick={() => {setEditing(true);setNote("");}}>Edit plan and costs</button>}</div>
    <div className="trip-comparison-wrapper">
      <table className="trip-comparison">
        <thead><tr><th scope="col">Cost or input</th><th scope="col">Estimated</th><th scope="col">Recorded</th></tr></thead>
        <tbody>{costRows.map(([label,field,format]) => <tr key={field}><th scope="row">{label}</th>
          <td>{format(costs.estimated[field])}</td><td>{format(costs.recorded[field])}</td></tr>)}</tbody>
      </table>
    </div>
    <p>Estimated work uses the schedule. The recorded trip cost only uses closed shift time overlapping this trip, whether or not reviewed. It is not a payroll total. Preparation and waiting outside this trip remain in Work hours. A total needs fuel, tolls and labour; enter 0 when an item costs nothing. Recorded cost per km stays unavailable if GPS coverage is incomplete.</p>
    {editing && <form className="settings" onSubmit={save}>
      <label>Planned distance override (km)
        <input type="number" name="plannedKm" min="0" max="999999.999" step="0.001" defaultValue={costs.inputs.plannedKm ?? ""}/>
        <small>Leave blank to use the planned line, if available.</small>
      </label>
      {costFields.map(([name,label]) => <label key={name}>{label}
        <input type="number" name={name} min="0" max="999999.99" step="0.01" defaultValue={costs.inputs[name] ?? ""}/>
      </label>)}
      <div className="form-buttons"><button className="primary" disabled={busy}>Save costs</button>
        <button className="secondary" type="button" disabled={busy} onClick={() => {setEditing(false);setError("");}}>Cancel</button></div>
    </form>}
    {error && <p className="empty error" role="alert">{error}</p>}
    {note && <p className="empty" role="status">{note}</p>}
  </section>;
}

export function TripEfficiencyPanel({ id, token, stats, driver }: {id: string;token: string;stats: Efficiency;driver?: boolean}) {
  const visits = stats.visits;
  return <section className="trip-efficiency">
    <h3>{driver ? "Trip progress" : "Trip efficiency"}</h3>
    <label className="trip-progress">Schedule progress <strong>{stats.scheduleProgressPercent}%</strong>
      <progress value={stats.scheduleProgressPercent} max={100}/></label>
    <p>Based on elapsed time, not distance. The trip reaches 100% when arrival is recorded.</p>
    <div className="trip-comparison-wrapper"><table className="trip-comparison">
      <thead><tr><th scope="col">Metric</th><th scope="col">Planned</th><th scope="col">Actual / observed</th></tr></thead>
      <tbody>
        <tr><th scope="row">Distance</th><td>{kilometres(stats.plannedKm)}</td>
          <td>{kilometres(stats.measuredKm)}{stats.distancePartial && stats.measuredKm !== null && " (partial)"}</td></tr>
        <tr><th scope="row">Duration</th><td>{duration(stats.plannedSeconds)}</td><td>{duration(stats.actualSeconds)}</td></tr>
        <tr><th scope="row">Planned visits</th><td>{visits ? count(visits.planned) : unknown}</td>
          <td>{visits ? `${visits.visited} of ${visits.planned} confirmed` : unknown}</td></tr>
        <tr><th scope="row">GPS stops</th><td>—</td><td>{count(stats.observedStops)}</td></tr>
      </tbody>
    </table></div>
    {stats.reconstructedKm !== null && <p>Estimated distance in GPS gaps: {kilometres(stats.reconstructedKm)}. Not included above.</p>}
    {stats.distancePartial && <p>GPS gaps or unmeasured speed leave part of this trip unmeasured.</p>}
    {visits ? <p>{visits.skipped} skipped · {visits.pending} pending</p>
      : <p>No structured visit details are recorded for this trip.</p>}
    {stats.observedStops !== null && <p>GPS stops do not confirm planned visits.</p>}
    {!driver && stats.costs && <TripCosts id={id} token={token} costs={stats.costs}/>}
  </section>;
}
