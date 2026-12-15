import { FormEvent, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";

type Asset = { id: string | number; name?: string; fleet_id?: string; driver_user_id?: number;
  legacy_driver_name?: string; email?: string; role?: "ADMIN" | "DRIVER"; vehicle_id?: string; enabled?: boolean };
const tabs = ["fleets", "vehicles", "devices", "users"] as const;
const labels = {fleets: "Fleets", vehicles: "Vehicles", devices: "Devices", users: "Users"};
type Tab = typeof tabs[number];

export function Administration({token}: {token: string}) {
  const [tab, setTab] = useState<Tab>("fleets");
  const [editing, setEditing] = useState<Asset>();
  const [formOpen, setFormOpen] = useState(false);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const client = useQueryClient();
  const list = useQuery({queryKey: ["admin", tab], queryFn: () => api<Asset[]>("/admin/" + tab, token), retry: false});
  const fleets = useQuery({queryKey: ["admin", "fleets"], queryFn: () => api<Asset[]>("/admin/fleets", token), enabled: formOpen && tab === "vehicles"});
  const drivers = useQuery({queryKey: ["admin", "drivers"], queryFn: () => api<Asset[]>("/admin/drivers", token), enabled: formOpen && tab === "vehicles"});
  const vehicles = useQuery({queryKey: ["admin", "vehicles"], queryFn: () => api<Asset[]>("/admin/vehicles", token), enabled: formOpen && tab === "devices"});

  function show(item?: Asset) { setEditing(item); setFormOpen(true); setMessage(""); }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = Object.fromEntries(new FormData(event.currentTarget).entries());
    const body = {
      ...fields,
      ...(tab === "vehicles" && { driverUserId: fields.driverUserId ? Number(fields.driverUserId) : null }),
      ...(tab === "users" && { enabled: fields.enabled === "true" }),
    };
    const id = editing?.id ?? (tab === "users" ? "new" : fields.id);
    setBusy(true);
    try {
      await api(`/admin/${tab}/${encodeURIComponent(String(id))}`, token, {method: "PUT", body: JSON.stringify(body)});
      await client.invalidateQueries({queryKey: ["admin"]});
      await client.invalidateQueries({queryKey: ["vehicles"]});
      await client.invalidateQueries({queryKey: ["trip-drivers"]});
      setFormOpen(false);
      setMessage("Saved.");
    } catch (error) { setMessage((error as Error).message); }
    finally { setBusy(false); }
  }

  async function remove(item: Asset) {
    if (!window.confirm(`Delete ${item.name || item.email || item.id}?`)) return;
    try {
      await api(`/admin/${tab}/${encodeURIComponent(String(item.id))}`, token, {method: "DELETE"});
      await client.invalidateQueries({queryKey: ["admin"]});
      await client.invalidateQueries({queryKey: ["vehicles"]});
      await client.invalidateQueries({queryKey: ["trip-drivers"]});
      setMessage("Deleted.");
    } catch (error) { setMessage((error as Error).message); }
  }

  return <section className="panel">
    <div className="panel-head wrap"><h2>{labels[tab]}</h2><button className="primary" onClick={() => show()}>Add</button></div>
    <div className="legend" aria-label="Administration resources">{tabs.map(item =>
      <button key={item} className={tab === item ? "primary" : "secondary"} onClick={() => {
        setTab(item); setFormOpen(false); setMessage("");
      }}>{labels[item]}</button>)}</div>
    {formOpen && <form key={String(editing?.id ?? "new")} className="settings" onSubmit={submit}>
      {tab !== "users" && !editing && <label>Identifier<input name="id" required pattern="[A-Za-z0-9][A-Za-z0-9_-]{0,79}" /></label>}
      {tab !== "users" && tab !== "devices" && <label>Name<input name="name" required maxLength={100} defaultValue={editing?.name} /></label>}
      {tab === "vehicles" && <>
        <label>Fleet<select name="fleetId" defaultValue={editing?.fleet_id ?? ""}><option value="">Unassigned</option>
          {fleets.data?.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
        <label>Driver account<select name="driverUserId" defaultValue={editing?.driver_user_id ?? ""}><option value="">Unassigned</option>
          {editing?.driver_user_id && !drivers.data?.some(item => item.id === editing.driver_user_id) &&
            <option value={editing.driver_user_id}>Currently assigned driver</option>}
          {drivers.data?.map(item => <option key={item.id} value={item.id}>{item.name || item.email}</option>)}</select>
          {editing?.legacy_driver_name && !editing.driver_user_id && <small>Previous driver record · {editing.legacy_driver_name}</small>}
        </label>
      </>}
      {tab === "devices" && <label>Vehicle<select name="vehicleId" required defaultValue={editing?.vehicle_id ?? ""}><option value="">Choose vehicle</option>
        {vehicles.data?.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>}
      {tab === "users" && <>
        <label>Name<input name="name" maxLength={100} defaultValue={editing?.name} /></label>
        <label>Email<input name="email" type="email" required defaultValue={editing?.email} /></label>
        <label>User type<select name="role" defaultValue={editing?.role ?? "DRIVER"}><option value="DRIVER">Driver</option><option value="ADMIN">Admin</option></select></label>
        <label>Account status<select name="enabled" defaultValue={editing?.enabled === false ? "false" : "true"}>
          <option value="true">Active</option><option value="false">Disabled</option></select></label>
        <label>Password<input name="password" type="password" autoComplete="new-password" required={!editing} minLength={10} /></label>
      </>}
      <div className="form-buttons"><button className="primary" disabled={busy}>Save</button>
        <button type="button" className="secondary" onClick={() => setFormOpen(false)}>Cancel</button></div>
    </form>}
    {message && <p className="empty" role="status">{message}</p>}
    {list.isError && <p className="empty error">{list.error.message}</p>}
    {!list.data?.length && !list.isError && <p className="empty">{list.isPending ? "Loading…" : "No records yet."}</p>}
    {list.data?.map(item => <div key={item.id} className="attempt">
      <strong>{item.name || item.email || item.id}</strong><span>{item.role || item.vehicle_id || item.fleet_id || ""}</span>
      {tab === "users" && item.name && <span>{item.email}</span>}
      {item.enabled === false && <span className="status offline">Disabled</span>}
      <button className="secondary" onClick={() => show(item)}>Edit</button><button className="secondary" onClick={() => void remove(item)}>Delete</button>
    </div>)}
  </section>;
}
