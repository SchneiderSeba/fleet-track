import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "../api";
import { SimulationCleanup, useSimulationVehicles } from "../SimulationCleanup";
import { Status } from "./presentation";

const simulationFields = [
  ["vehicles", "Vehicles", 3, 1, 100, 1], ["intervalSeconds", "GPS interval (seconds)", 4, 1, 60, 1],
  ["simulationSpeed", "Simulation speed", 1, .2, 5, .1], ["gpsFailureSeconds", "GPS outage (seconds)", 22, 1, 900, 1],
  ["internetFailureSeconds", "Internet outage (seconds)", 35, 1, 900, 1], ["failureProbability", "Failure probability", .025, 0, 1, .005],
  ["noiseMeters", "GPS noise along road (metres)", 4, 0, 200, 1], ["latencySeconds", "Delivery latency (seconds)", 0, 0, 60, 1],
  ["duplicateProbability", "Duplicate probability", 0, 0, 1, .05],
] as const;

export function Simulation({ token }: { token: string }) {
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
