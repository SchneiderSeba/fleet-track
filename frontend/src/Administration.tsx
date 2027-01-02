import { FormEvent, useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, ApiError } from "./api";
import { AdminPhoto } from "./AdminPhoto";
import { FleetRecordAdmin } from "./FleetRecords";
import { VehicleProfile } from "./VehicleProfile";

type Asset = { card_photo_revision?: string; id: string | number; name?: string; fleet_id?: string; driver_user_id?: number;
  legacy_driver_name?: string; registration?: string; make?: string; model?: string; email?: string; role?: "ADMIN" | "DRIVER"; vehicle_id?: string; vehicle_name?: string; automatic_link?: boolean; phone_tracker?: boolean; tracker_revoked_at?: string; enabled?: boolean; account_revision?: number };
const tabs = ["fleets", "vehicles", "devices", "users"] as const;
const labels = {fleets: "Fleets", vehicles: "Vehicles", devices: "Devices", users: "Users"};
type Tab = typeof tabs[number];

export function Administration({token,scope,vehicleRoute,openVehicle,closeVehicle,clearVehicleRoute}: {
  token:string;scope:string;vehicleRoute?:{id?:string};openVehicle:(id?:string)=>void;closeVehicle:()=>void;clearVehicleRoute:()=>void;
}) {
  const [tab,setTab]=useState<Tab>(vehicleRoute?"vehicles":"fleets");
  const isVehicleRoute=!!vehicleRoute;
  const profileId=vehicleRoute?.id;
  const [recordTarget, setRecordTarget] = useState<Asset>();
  const [photoTarget,setPhotoTarget] = useState<Asset>();
  const [editing, setEditing] = useState<Asset>();
  const [formOpen, setFormOpen] = useState(false);
  const [selectedDriverId, setSelectedDriverId] = useState("");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const client = useQueryClient();
  useEffect(()=>{
    if(isVehicleRoute){setTab("vehicles");setFormOpen(false);setPhotoTarget(undefined);setRecordTarget(undefined);setMessage("");}
  },[isVehicleRoute,profileId]);
  const list = useQuery({queryKey: ["admin", tab], queryFn: () => api<Asset[]>("/admin/" + tab, token), retry: false, enabled: !profileId, refetchInterval: tab === "devices" ? 8000 : false});
  const fleets = useQuery({queryKey: ["admin", "fleets"], queryFn: () => api<Asset[]>("/admin/fleets", token), enabled: formOpen && tab === "vehicles"});
  const drivers = useQuery({queryKey: ["admin", "drivers"], queryFn: () => api<Asset[]>("/admin/drivers", token), enabled: formOpen && tab === "vehicles"});
  const vehicles = useQuery({queryKey: ["admin", "vehicles"], queryFn: () => api<Asset[]>("/admin/vehicles", token), enabled: formOpen && tab === "devices"});

  function photoPath(item: Asset) { return `/admin/${tab}/${encodeURIComponent(String(item.id))}/photo`; }
  async function savePhoto(item: Asset, file?: File) {
    if (busy) return;
    if (file && (!["image/jpeg","image/png"].includes(file.type) || file.size > 2 * 1024 * 1024)) {
      setMessage("Choose a JPEG or PNG up to 2 MB.");
      return;
    }
    const body = new FormData();
    if (file) body.set("photo",file);
    setBusy(true); setMessage("");
    try {
      await api(photoPath(item), token, file ? {method:"PUT",body} : {method:"DELETE"});
      await client.invalidateQueries({queryKey:["admin",tab]});
      setPhotoTarget(undefined);
      setMessage(file ? "Photo saved." : "Photo removed.");
    } catch (error) { setMessage((error as Error).message); }
    finally { setBusy(false); }
  }

  function show(item?: Asset) {
    if (tab === "users" && item && !userEditable(item)) {
      setMessage("Refresh Users to load the account revision before editing.");
      return;
    }
    setPhotoTarget(undefined); setRecordTarget(undefined); setEditing(item);
    setSelectedDriverId(String(item?.driver_user_id ?? "")); setFormOpen(true); setMessage("");
  }

  // Never send a newer query-cache version with fields from an older form.
  function userEditable(item: Asset) {
    return list.isSuccess && !list.isFetching && Number.isInteger(item.account_revision) && item.account_revision! >= 0;
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || (tab === "vehicles" && !vehicleOptionsReady)) return;
    const fields = Object.fromEntries(new FormData(event.currentTarget).entries());
    const body = {
      ...fields,
      ...(tab === "vehicles" && { driverUserId: fields.driverUserId ? Number(fields.driverUserId) : null }),
      ...(tab === "users" && {
        enabled: fields.enabled === "true",
        ...(editing && { accountRevision: editing.account_revision }),
      }),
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
    } catch (error) {
      if (tab === "users" && editing && error instanceof ApiError && error.status === 409) {
        // A conflict must not be retried with a refreshed revision and stale
        // values. Discard the edit (including any password) and require review.
        setFormOpen(false);
        setEditing(undefined);
        const refreshed = await list.refetch();
        setMessage(refreshed.isSuccess
          ? `${error.message} Reopen the account to review its current fields.`
          : `${error.message} Refresh failed; retry the user list before editing.`);
      } else {
        setMessage((error as Error).message);
        if (tab === "vehicles" && error instanceof ApiError && [400, 409].includes(error.status)) {
          // Refresh stale choices but don't silently reset the driver's selection.
          await client.invalidateQueries({queryKey: ["admin", "drivers"]});
        }
      }
    }
    finally { setBusy(false); }
  }

  async function remove(item: Asset) {
    if (busy) return;
    const users = tab === "users";
    if (users && !userEditable(item)) {
      setMessage("Refresh Users to load the account revision before deleting.");
      return;
    }
    setBusy(true); setMessage("");
    try {
      let reviewed = item;
      if (users) {
        // Refresh before asking for destructive confirmation. Never silently
        // approve deletion of a different version than the card that was clicked.
        const refreshed = await list.refetch();
        if (!refreshed.isSuccess) {
          setMessage("Refresh failed; retry the user list before deleting.");
          return;
        }
        const current = refreshed.data?.find(row => row.id === item.id);
        if (!current) { setMessage("This account no longer exists."); return; }
        if (!Number.isInteger(current.account_revision) || current.account_revision !== item.account_revision) {
          if (editing?.id === item.id) { setFormOpen(false); setEditing(undefined); }
          setMessage("This account changed. Review its current fields and select Delete again.");
          return;
        }
        reviewed = current;
      }
      const description = users
        ? `${reviewed.name || reviewed.email || reviewed.id} (${reviewed.email}, ${reviewed.role}, ${reviewed.enabled === false ? "Disabled" : "Active"})`
        : reviewed.name || reviewed.email || reviewed.id;
      if (!window.confirm(`Delete ${description}?`)) return;
      const revision = users ? `?accountRevision=${reviewed.account_revision}` : "";
      await api(`/admin/${tab}/${encodeURIComponent(String(reviewed.id))}${revision}`, token, {method: "DELETE"});
      if (editing?.id === item.id) { setFormOpen(false); setEditing(undefined); }
      if (photoTarget?.id === item.id) setPhotoTarget(undefined);
      if (recordTarget?.id === item.id) setRecordTarget(undefined);
      await client.invalidateQueries({queryKey: ["admin"]});
      await client.invalidateQueries({queryKey: ["vehicles"]});
      await client.invalidateQueries({queryKey: ["trip-drivers"]});
      setMessage("Deleted.");
    } catch (error) {
      if (users && error instanceof ApiError && [404, 409].includes(error.status)) {
        if (editing?.id === item.id) { setFormOpen(false); setEditing(undefined); }
        const refreshed = await list.refetch();
        setMessage(refreshed.isSuccess
          ? `${error.message} Review the current user list before deleting again.`
          : `${error.message} Refresh failed; retry the user list before deleting.`);
      } else setMessage((error as Error).message);
    } finally { setBusy(false); }
  }

  async function revokeSessions(item: Asset) {
    if (busy || !window.confirm(`End all sessions for ${item.name || item.email || item.id}? They will need to sign in again.`)) return;
    setBusy(true); setMessage("");
    try {
      await api(`/admin/users/${encodeURIComponent(String(item.id))}/revoke-sessions`,token,{method:"POST"});
      if (editing?.id === item.id) { setFormOpen(false); setEditing(undefined); }
      await client.invalidateQueries({queryKey:["admin","users"]});
      setMessage("Sessions revoked.");
    } catch (error) { setMessage((error as Error).message); }
    finally { setBusy(false); }
  }

  async function revokeTracker(item: Asset) {
    if (busy || !window.confirm(`Revoke ${item.name || item.id}? It will stop sharing GPS. Route history is kept.`)) return;
    setBusy(true); setMessage("");
    try {
      await api(`/admin/devices/${encodeURIComponent(String(item.id))}/revoke-tracker`,token,{method:"POST"});
      await client.invalidateQueries({queryKey:["admin","devices"]});
      await client.invalidateQueries({queryKey:["vehicles"]});
      setMessage("Tracker revoked. Route history was kept.");
    } catch (error) { setMessage((error as Error).message); }
    finally { setBusy(false); }
  }

  const vehicleFields = () => <>
    <label>Name<input name="name" required maxLength={100} defaultValue={editing?.name} /></label>
    <label>Registration<input name="registration" maxLength={32} defaultValue={editing?.registration ?? ""} /></label>
    <label>Make<input name="make" maxLength={80} defaultValue={editing?.make ?? ""} /></label>
    <label>Model<input name="model" maxLength={80} defaultValue={editing?.model ?? ""} /></label>
    <label>Fleet<select name="fleetId" defaultValue={editing?.fleet_id ?? ""}><option value="">Unassigned</option>
      {fleets.data?.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
    <label>Driver account<select name="driverUserId" value={selectedDriverId}
      onChange={event => setSelectedDriverId(event.target.value)}><option value="">Unassigned</option>
      {editing?.driver_user_id && !drivers.data?.some(item => String(item.id) === String(editing.driver_user_id)) &&
        <option value={editing.driver_user_id}>Currently assigned driver (not active)</option>}
      {selectedDriverId && !driverSelectionValid &&
        <option value={selectedDriverId} disabled>Selected driver is no longer available</option>}
      {drivers.data?.map(item => <option key={item.id} value={item.id}>{item.name || item.email}</option>)}</select>
      {!driverSelectionValid && <small role="status">Choose an active driver or Unassigned before saving.</small>}
      {editing?.legacy_driver_name && !editing.driver_user_id && <small>Previous driver record · {editing.legacy_driver_name}</small>}
    </label>
  </>;
  const driverSelectionValid = selectedDriverId === "" || selectedDriverId === String(editing?.driver_user_id ?? "") ||
    !!drivers.data?.some(item => String(item.id) === selectedDriverId);
  const vehicleChoicesLoaded = fleets.isSuccess && drivers.isSuccess && !fleets.isFetching && !drivers.isFetching;
  const vehicleOptionsReady = vehicleChoicesLoaded && driverSelectionValid;
  const vehicleOptions = () => <>
    {fleets.data&&drivers.data&&vehicleFields()}
    {!vehicleChoicesLoaded&&<p role="status">{fleets.isError || drivers.isError ? <>Unable to load fleet or driver choices. <button type="button" className="secondary"
      onClick={() => {void fleets.refetch();void drivers.refetch();}}>Retry</button></> : "Loading fleet and driver choices…"}</p>}
  </>;

  if(profileId)return <VehicleProfile key={profileId} token={token} scope={scope}
    vehicleId={profileId} close={closeVehicle} />;
  return <section className="panel">
    <div className="panel-head wrap"><h2>{labels[tab]}</h2><button className="primary" disabled={busy} onClick={() => show()}>Add</button></div>
    <div className="legend" aria-label="Administration resources">{tabs.map(item =>
      <button key={item} className={tab === item ? "primary" : "secondary"} aria-pressed={tab === item} disabled={busy} onClick={() => {
        setPhotoTarget(undefined); setTab(item); setFormOpen(false); setMessage(""); setRecordTarget(undefined);
        if(item==="vehicles")openVehicle();else clearVehicleRoute();
      }}>{labels[item]}</button>)}</div>
    {formOpen && !(tab === "vehicles" && editing) && <form key={tab === "users" ? `${editing?.id ?? "new"}:${editing?.account_revision ?? "new"}` : String(editing?.id ?? "new")} className="settings" onSubmit={submit}>
      {tab !== "users" && !editing && <label>Identifier<input name="id" required pattern="[A-Za-z0-9][A-Za-z0-9_-]{0,79}" /></label>}
      {tab === "fleets" && <label>Name<input name="name" required maxLength={100} defaultValue={editing?.name} /></label>}
      {tab === "vehicles" && vehicleOptions()}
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
      <div className="form-buttons"><button className="primary" disabled={busy || (tab === "vehicles" && !vehicleOptionsReady)}>Save</button>
        <button type="button" className="secondary" onClick={() => setFormOpen(false)}>Cancel</button></div>
    </form>}
    {recordTarget && <FleetRecordAdmin key={String(recordTarget.id)} token={token}
      target={{scope:tab === "users" ? "employees" : "vehicles",id:recordTarget.id,
        label:recordTarget.name || recordTarget.email || String(recordTarget.id)}}
      close={() => setRecordTarget(undefined)} />}
    {message && <p className="empty" role="status">{message}</p>}
    {list.isError && <p className="empty error">{list.error.message}{tab === "users" && <>
      {" "}<button type="button" className="secondary" disabled={list.isFetching || busy} onClick={() => void list.refetch()}>Retry users</button>
    </>}</p>}
    {!list.data?.length && !list.isError && <p className="empty">{list.isPending ? "Loading…" : "No records yet."}</p>}
    {photoTarget && <form className="settings" onSubmit={event => {
      event.preventDefault();
      const photo = new FormData(event.currentTarget).get("photo");
      if (photo instanceof File && photo.size) void savePhoto(photoTarget,photo);
    }}>
      <label>Photo for {photoTarget.name || photoTarget.email || photoTarget.id}
        <input type="file" name="photo" accept="image/jpeg,image/png" required />
        <small>JPEG or PNG · up to 2 MB</small>
      </label>
      <div className="form-buttons">
        <button className="primary" disabled={busy}>Save photo</button>
        {photoTarget.card_photo_revision && <button type="button" className="secondary" disabled={busy}
          onClick={() => void savePhoto(photoTarget)}>Remove photo</button>}
        <button type="button" className="secondary" disabled={busy} onClick={() => setPhotoTarget(undefined)}>Cancel</button>
      </div>
    </form>}
    <div className="admin-card-grid">{list.data?.map(item => {
      const title = item.name || item.email || item.id;
      const subtitle = tab === "devices"
        ? (item.vehicle_id !== item.id ? item.vehicle_name || item.vehicle_id : "Standalone device")
        : tab === "vehicles" ? ([item.make,item.model].filter(Boolean).join(" ") || item.fleet_id || "No fleet assigned")
        : tab === "users" ? (item.role === "ADMIN" ? "Administrator" : "Driver") : "Fleet";
      return <article className="admin-card" key={item.id}>
        <AdminPhoto path={photoPath(item)} revision={item.card_photo_revision} token={token}
          icon={{fleets:"layers",vehicles:"truck",devices:"signal",users:"settings"}[tab] as "layers"|"truck"|"signal"|"settings"} />
        <div className="admin-card-body">
          <h3>{title}</h3>
          <span>{subtitle}</span>
          {item.automatic_link && <span>Linked from Driver GPS</span>}
          {item.tracker_revoked_at && <span className="status offline">Tracker revoked</span>}
          {tab === "users" && item.name && <span>{item.email}</span>}
          {tab === "vehicles" && item.registration && <span>{item.registration}</span>}
          {tab === "devices" && item.name !== item.id &&
            <details><summary>Device ID</summary><code>{item.id}</code></details>}
          {item.enabled === false && <span className="status offline">Disabled</span>}
        </div>
        {tab === "vehicles" && formOpen && editing?.id === item.id ? <form className="vehicle-inline-form" onSubmit={submit}
          aria-label={`Edit ${title}`}>
          {vehicleOptions()}
          <div className="form-buttons"><button className="primary" disabled={busy || !vehicleOptionsReady}>Save</button>
            <button type="button" className="secondary" disabled={busy} onClick={() => {setFormOpen(false);setMessage("");}}>Cancel</button></div>
          {message && <p role="status" className="error">{message}</p>}
        </form> :         <div className="admin-card-actions">
          <button type="button" className="secondary" disabled={busy || item.automatic_link || item.phone_tracker || (tab === "users" && !userEditable(item))} onClick={() => show(item)}
            title={item.automatic_link ? "Managed by the driver’s vehicle assignment" :
              tab === "users" && !userEditable(item) ? "A current account revision is required" : undefined}>Edit</button>
          <button type="button" className="secondary" disabled={busy} onClick={() => {
            setFormOpen(false); setRecordTarget(undefined); setMessage(""); setPhotoTarget(item);
          }}>{item.card_photo_revision ? "Change photo" : "Add photo"}</button>
          {tab === "vehicles" && <button type="button" className="primary" disabled={busy} onClick={() => {
            setFormOpen(false);setPhotoTarget(undefined);setRecordTarget(undefined);setMessage("");openVehicle(String(item.id));
          }}>Vehicle profile</button>}
          {tab === "users" && item.role === "DRIVER" &&
            <button type="button" className="secondary" disabled={busy} onClick={() => {
              setFormOpen(false); setPhotoTarget(undefined); setRecordTarget(item); setMessage("");
            }}>Employee profile</button>}
          {tab === "users" && <button type="button" className="secondary" disabled={busy}
            onClick={() => void revokeSessions(item)}>Revoke sessions</button>}
          {item.phone_tracker
            ? <button type="button" className="secondary" disabled={busy || !!item.tracker_revoked_at}
                onClick={() => void revokeTracker(item)}>Revoke tracker</button>
            : <button type="button" className="secondary" disabled={busy || item.automatic_link || (tab === "users" && !userEditable(item))}
                title={tab === "users" && !userEditable(item) ? "A current account revision is required" : undefined}
                onClick={() => void remove(item)}>Delete</button>}
        </div>}
      </article>;
    })}</div>
  </section>;
}
