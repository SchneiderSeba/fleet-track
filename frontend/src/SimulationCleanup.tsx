import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, ApiError } from "./api";

type Slot = { id: string; name: string | null; state: "ACTIVE" | "PENDING"; blocked_reason: string | null };
type Target = Slot | "all";

export function useSimulationVehicles(token: string) {
  return useQuery({
    queryKey: ["simulation-vehicles",token],
    queryFn: () => api<Slot[]>("/simulation/vehicles",token),
    retry: (count,error) => !(error instanceof ApiError && error.status === 403) && count<2,
    refetchInterval: query => query.state.data?.some(row => row.state==="PENDING") ? 2000 : 10000,
  });
}

export function SimulationCleanup({token,vehicles}: {
  token: string; vehicles: ReturnType<typeof useSimulationVehicles>;
}) {
  const client=useQueryClient();
  const panelTitle=useRef<HTMLHeadingElement>(null);
  const dialog=useRef<HTMLDialogElement>(null);
  const keep=useRef<HTMLButtonElement>(null);
  const [target,setTarget]=useState<Target|null>(null);
  const [busy,setBusy]=useState(false);
  const [notice,setNotice]=useState("");
  const [failure,setFailure]=useState("");

  useEffect(() => {
    const modal=dialog.current;
    if (target && modal && !modal.open) {
      modal.showModal();
      keep.current?.focus();
    } else if (!target && modal?.open) {
      modal.close();
    }
  },[target]);

  async function remove() {
    if (!target || busy) return;
    setBusy(true);
    setFailure("");
    try {
      const suffix=target==="all" ? "" : `/${encodeURIComponent(target.id)}`;
      const result=await api<{deleted:string[];protectedIds:string[]}>(`/simulation/vehicles${suffix}?confirm=true`,token,{method:"DELETE"});
      const count=result.deleted.length, protectedCount=result.protectedIds.length;
      const kept=protectedCount ? ` ${protectedCount} protected ${protectedCount===1 ? "vehicle was" : "vehicles were"} kept.` : "";
      setNotice(count
        ? `${count} simulated ${count===1 ? "vehicle" : "vehicles"} and recorded routes removed from FleetTrack. The simulator is stopped.${kept}`
        : protectedCount ? `No vehicles deleted.${kept}`
        : "No additional simulation data to delete.");
      setTarget(null);
      await Promise.all(["simulation-vehicles","simulation","vehicles","history","analytics","admin"]
        .map(key => client.invalidateQueries({queryKey:[key]})));
    } catch (error) {
      setFailure((error as Error).message);
    } finally { setBusy(false); }
  }

  if (vehicles.error instanceof ApiError && vehicles.error.status===403) return null;
  const rows=vehicles.data ?? [];
  const eligible=rows.filter(row => row.state==="ACTIVE" && !row.blocked_reason);

  function choose(value:Target) {
    setFailure("");
    setNotice("");
    setTarget(value);
  }

  return <section className="simulation-cleanup" aria-labelledby="simulation-cleanup-title">
    <div className="panel-head wrap">
      <div>
        <h3 id="simulation-cleanup-title" ref={panelTitle} tabIndex={-1}>Simulated vehicles and routes</h3>
        <p>Delete generated vehicles, GPS history and reconstructions. Real vehicles and assigned trips are protected.</p>
      </div>
      <button type="button" className="secondary danger" disabled={!eligible.length || busy || vehicles.isError}
        onClick={() => choose("all")}>Delete all simulated vehicles</button>
    </div>
    {vehicles.isPending && <p className="empty" role="status">Loading simulated vehicles…</p>}
    {vehicles.isError && <p className="empty error" role="alert">{vehicles.error.message}</p>}
    {!vehicles.isPending && !vehicles.isError && rows.length===0 &&
      <p className="empty">No simulator-generated vehicles to delete.</p>}
    {rows.length>0 && <ul className="simulation-cleanup-list">
      {rows.map(row => <li key={row.id}>
        <div>
          <strong>{row.name ?? row.id}</strong>
          <span>{row.state==="PENDING" ? "Cleaning up simulator and Traccar…"
            : row.blocked_reason ? `Protected · ${row.blocked_reason}` : row.id}</span>
        </div>
        {row.state==="ACTIVE" && <button type="button" className="secondary danger"
          aria-label={`Delete ${row.name ?? row.id}`} disabled={Boolean(row.blocked_reason) || busy || vehicles.isError}
          onClick={() => choose(row)}>Delete</button>}
      </li>)}
    </ul>}
    {notice && <p className="empty" role="status">{notice}</p>}
    <dialog ref={dialog} className="dispatch-confirm" role="alertdialog" aria-labelledby="simulation-delete-title"
      aria-describedby="simulation-delete-description" aria-busy={busy}
      onCancel={event => {event.preventDefault(); if (!busy) setTarget(null);}}
      onClose={() => {
        if (document.activeElement===document.body || (document.activeElement as HTMLButtonElement)?.disabled) {
          panelTitle.current?.focus();
        }
      }}>
      <h3 id="simulation-delete-title">{target==="all" ? "Delete all unprotected simulation data?"
        : `Delete ${target?.name ?? target?.id ?? "this simulated vehicle"}?`}</h3>
      <p id="simulation-delete-description">This stops the simulator and permanently deletes the selected simulated vehicles and their recorded routes. Protected vehicles, real GPS data and assigned trips are kept.</p>
      {failure && <p className="error" role="alert">{failure}</p>}
      <div className="form-buttons">
        <button ref={keep} type="button" className="secondary" disabled={busy} onClick={() => setTarget(null)}>Keep data</button>
        <button type="button" className="primary danger" disabled={busy} onClick={() => void remove()}>
          {busy ? "Deleting…" : "Confirm deletion"}
        </button>
      </div>
    </dialog>
  </section>;
}
