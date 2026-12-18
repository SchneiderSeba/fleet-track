import { FormEvent, useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";

type Stop = { ordinal: number; name: string; latitude: number; longitude: number;
  outcome: "VISITED" | "SKIPPED" | null; resolvedAt: string | null; reason: string | null; nearbyUntil: string | null };
type Draft = {name:string; latitude:string; longitude:string};
type Progress = { stops: Stop[]; routeEta: string | null; validUntil: string | null };
const format = (value: string) => new Date(value).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });

export function TripStops({ id, token, active, schedule, driver = false, version, onSaved }: {
  id: string; token: string; active: boolean; schedule: string | null; driver?: boolean;
  version?: number; onSaved?: () => Promise<unknown>;
}) {
  const path = `/${driver ? "phone" : "admin"}/trips/${id}/stops`;
  const client = useQueryClient();
  const key = ["trip-stops", driver, id, token];
  const query = useQuery({ queryKey:key, queryFn:()=>api<Progress>(path, token), refetchInterval:active ? 5000 : false });
  // Prevent a cached estimate/proximity indicator staying live when polling fails or the tab is offline.
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!active) return;
    const tick = () => setNow(Date.now());
    tick();
    const update = window.setInterval(tick, 1000);
    document.addEventListener("visibilitychange", tick);
    return () => { window.clearInterval(update); document.removeEventListener("visibilitychange", tick); };
  },[active]);
  const data = query.data;
  const next = data?.stops.find(stop=>!stop.outcome);
  const eta = active && !query.isError && data?.routeEta && data.validUntil &&
    now < Date.parse(data.validUntil) && now < Date.parse(data.routeEta) ? data.routeEta : null;
  const [edit, setEdit] = useState<{ version: number; rows: Draft[] } | null>(null);
  const [skip, setSkip] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const [error,setError] = useState("");
  async function save(suffix: string, method: "PUT" | "POST", payload: unknown) {
    setBusy(true); setError("");
    try {
      await api(path+suffix,token,{method,body:JSON.stringify(payload)});
      setEdit(null); setSkip(null);
      await Promise.all([
        client.invalidateQueries({queryKey:key}),
        client.invalidateQueries({queryKey:["assigned-trip-history", Boolean(driver), id, token]}),
      ]);
      if (method==="PUT") await onSaved?.();
    } catch (failure) { setError((failure as Error).message); }
    finally { setBusy(false); }
  }
  function handlePlan(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!edit) return;
    if (edit.rows.some(row=>!row.name.trim() || !row.latitude.trim() || !row.longitude.trim())) {
      setError("Enter a name and coordinates for every stop.");
      return;
    }
    void save("","PUT",{version:edit.version, stops:edit.rows.map(row=>({name:row.name.trim(),
      latitude:Number(row.latitude), longitude:Number(row.longitude)}))});
  }
  return <section className="trip-details trip-stops" aria-label="Trip stops and arrival estimate">
    {schedule && <p><strong>{eta ? "Route-based ETA to destination" : "Schedule-based estimate"}</strong> · {format(eta || schedule)}</p>}
    {active && <p><strong>Next stop</strong> · {data ? next?.name ?? (data.stops.length ? "No remaining stops" : "No located stops planned") : "Unavailable"}</p>}
    {query.isPending && <p role="status">Loading located stops…</p>}
    {(error || query.error) && <p className="error" role="alert">{error || query.error?.message}</p>}
    {!!data?.stops.length && <ol>{data.stops.map(stop => <li key={stop.ordinal}>
      <strong>{stop.name}</strong> <span>· {stop.outcome === "VISITED" ? "Visit confirmed" :
        stop.outcome === "SKIPPED" ? "Skipped" :
        active && !query.isError && stop.nearbyUntil && now < Date.parse(stop.nearbyUntil) ? "GPS nearby · Not confirmed" : "Pending"}</span>
      {stop.resolvedAt && <span> · {format(stop.resolvedAt)}</span>}
      {stop.reason && <p>{stop.reason}</p>}
      {driver && active && !stop.outcome && <div className="form-buttons">
        <button type="button" className="secondary" disabled={busy} onClick={()=>void save(`/${stop.ordinal}`,"POST",{outcome:"VISITED"})}>Confirm visit</button>
        <button type="button" className="secondary" disabled={busy} onClick={()=>setSkip(skip===stop.ordinal?null:stop.ordinal)}>Skip stop</button>
      </div>}
      {driver && active && !stop.outcome && skip===stop.ordinal && <form onSubmit={event=>{
        event.preventDefault();
        const reason=String(new FormData(event.currentTarget).get("reason")??"").trim();
        if (!reason) {setError("Enter a reason for skipping.");return;}
        void save(`/${stop.ordinal}`,"POST",{outcome:"SKIPPED",reason});
      }}>
        <label>Reason for skipping <input name="reason" required maxLength={500} /></label>
        <button type="submit" className="secondary" disabled={busy}>Confirm skip</button>
      </form>}
    </li>)}</ol>}
    {version!==undefined && data && !edit && <button type="button" className="secondary" onClick={()=>setEdit({
      version, rows: data.stops.map(s=>({name:s.name,latitude:String(s.latitude),longitude:String(s.longitude)}))
    })}>Edit located stops</button>}
    {version!==undefined && edit && <form onSubmit={handlePlan}>
      <p>Located stops in visit order</p>
      {edit.rows.map((row,index)=><fieldset key={index} disabled={busy}>
        <legend>Stop {index+1}</legend>
        {(["name","latitude","longitude"] as const).map(field=><label key={field}>
          {field === "name" ? "Name" : field === "latitude" ? "Latitude" : "Longitude"}
          <input required value={row[field]} type={field === "name" ? "text" : "number"}
            maxLength={field === "name" ? 250 : undefined} step={field === "name" ? undefined : "any"}
            min={field === "latitude" ? -90 : field === "longitude" ? -180 : undefined}
            max={field === "latitude" ? 90 : field === "longitude" ? 180 : undefined}
            onChange={event=>setEdit({...edit,rows:edit.rows.map((item,i)=>i===index ?
              {...item,[field]:event.target.value} : item)})} />
        </label>)}
        <div className="form-buttons">
          <button type="button" className="secondary" disabled={index===0} onClick={()=>{
            const rows=[...edit.rows];[rows[index-1],rows[index]]=[rows[index],rows[index-1]];setEdit({...edit,rows});
          }}>Move up</button>
          <button type="button" className="secondary" disabled={index===edit.rows.length-1} onClick={()=>{
            const rows=[...edit.rows];[rows[index+1],rows[index]]=[rows[index],rows[index+1]];setEdit({...edit,rows});
          }}>Move down</button>
          <button type="button" className="secondary" onClick={()=>setEdit({...edit,rows:edit.rows.filter((_,i)=>i!==index)})}>Remove stop</button>
        </div>
      </fieldset>)}
      <button type="button" className="secondary" disabled={busy || edit.rows.length>=25}
        onClick={()=>setEdit({...edit,rows:[...edit.rows,{name:"",latitude:"",longitude:""}]})}>Add stop</button>
      <div className="form-buttons">
        <button type="submit" className="primary" disabled={busy}>Save located stops</button>
        <button type="button" className="secondary" disabled={busy} onClick={()=>{setEdit(null);setError("");}}>Discard</button>
      </div>
    </form>}
  </section>;
}
