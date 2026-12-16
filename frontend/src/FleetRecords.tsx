import { FormEvent, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, downloadFile } from "./api";

type Employee = {
  id: number; name?: string; email: string; employee_number?: string; phone?: string;
  job_title?: string; employment_start?: string;
};
type RecordKind = "LICENSE" | "PERMIT" | "DOCUMENT";
type FleetRecord = {
  id: string; kind: RecordKind; title: string; reference?: string; expires_on?: string; file_name?: string;
};
type Assigned = {
  vehicle: { id: string; name: string; registration?: string; make?: string; model?: string; fleet_name?: string; device_id?: string; device_name?: string };
  permits: FleetRecord[];
};
type DriverData = { employee: Employee; records: FleetRecord[]; vehicles: Assigned[] };
type Target = { scope: "employees" | "vehicles"; id: string | number; label: string };
const kinds: Record<RecordKind, string> = { LICENSE: "Licence", PERMIT: "Permit", DOCUMENT: "Document" };

function Details({rows}: {rows: [string, string | undefined][]}) {
  return <dl className="fleet-details">{rows.map(([name,value]) =>
    <div key={name}><dt>{name}</dt><dd>{value || "Not set"}</dd></div>)}</dl>;
}

function RecordList({records, download, edit, remove}: {
  records: FleetRecord[]; download?: (record: FleetRecord) => void; edit?: (record: FleetRecord) => void;
  remove?: (record: FleetRecord) => void;
}) {
  const now = new Date();
  const date = new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0, 10);
  return records.length === 0 ? <p className="empty">No records yet.</p> :
    <ul className="fleet-records">{records.map(record => <li key={record.id}>
      <strong>{record.title}</strong>
      <span>{kinds[record.kind]}{record.reference && " · " + record.reference}</span>
      {record.expires_on && <span className={record.expires_on < date ? "error" : ""}>
        {record.expires_on < date ? "Expired" : "Expires"}: <time dateTime={record.expires_on}>{record.expires_on}</time>
      </span>}
      <div className="form-buttons">
        {record.file_name && download && <button className="secondary" onClick={() => download(record)}>Download</button>}
        {edit && <button className="secondary" onClick={() => edit(record)}>Edit</button>}
        {remove && <button className="secondary" onClick={() => remove(record)}>Delete</button>}
      </div>
    </li>)}</ul>;
}

export function FleetRecordAdmin({token, target, close}: {token: string; target: Target; close: () => void}) {
  const client = useQueryClient();
  const [editing, setEditing] = useState<FleetRecord | "new">();
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const employee = target.scope === "employees";
  const path = `/admin/fleet-records/${target.scope}/${encodeURIComponent(target.id)}`;
  const profilePath = "/admin/employee-profiles/" + target.id;
  const records = useQuery({queryKey: [path,token], queryFn: () => api<FleetRecord[]>(path,token), retry: false});
  const profile = useQuery({queryKey: [profilePath,token], queryFn: () =>
    api<Employee>(profilePath,token), enabled: employee, retry: false});

  async function act(work: () => Promise<void>, success = "") {
    setBusy(true); setMessage("");
    try { await work(); setMessage(success); }
    catch (error) { setMessage((error as Error).message); }
    finally { setBusy(false); }
  }

  function saveProfile(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const values = Object.fromEntries(new FormData(event.currentTarget).entries());
    return act(async () => {
      await api(profilePath,token,{method:"PUT",body:JSON.stringify({...values,employmentStart: values.employmentStart || null})});
      await client.invalidateQueries({queryKey:[profilePath,token]});
    },"Employee profile saved.");
  }

  function saveRecord(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = new FormData(event.currentTarget);
    const file = fields.get("file");
    const id = typeof editing === "object" ? editing.id : crypto.randomUUID();
    if (file instanceof File && file.size > 4 * 1024 * 1024) { setMessage("The attachment must be 4 MB or smaller."); return; }
    const body = new FormData();
    body.append("record",new Blob([JSON.stringify({
      kind:fields.get("kind"),title:fields.get("title"),reference:fields.get("reference"),expiresOn:fields.get("expiresOn") || null
    })],{type:"application/json"}));
    if (file instanceof File && file.size > 0) body.append("file",file);
    return act(async () => {
      await api(path + "/" + id,token,{method:"PUT",body});
      await client.invalidateQueries({queryKey:[path,token]});
      setEditing(undefined);
    },"Record saved.");
  }

  function remove(record: FleetRecord) {
    if (!window.confirm(`Delete “${record.title}” and its attachment?`)) return;
    return act(async () => {
      await api(path + "/" + record.id,token,{method:"DELETE"});
      await client.invalidateQueries({queryKey:[path,token]});
      setEditing(undefined);
    },"Record deleted.");
  }

  const record = typeof editing === "object" ? editing : undefined;
  return <section className="fleet-profile">
    <div className="panel-head wrap"><h3>{employee ? "Employee profile" : "Vehicle records"} · {target.label}</h3>
      <button className="secondary" disabled={busy} onClick={close}>Close</button></div>
    {employee && profile.isPending && <p className="empty">Loading profile…</p>}
    {employee && profile.isError && <p className="empty error">{profile.error.message}</p>}
    {employee && profile.data && <form className="settings" onSubmit={saveProfile}>
      <label>Employee number<input name="employeeNumber" maxLength={80} defaultValue={profile.data.employee_number ?? ""} /></label>
      <label>Contact phone<input name="phone" type="tel" maxLength={40} defaultValue={profile.data.phone ?? ""} /></label>
      <label>Job title<input name="jobTitle" maxLength={100} defaultValue={profile.data.job_title ?? ""} /></label>
      <label>Employment start<input name="employmentStart" type="date" defaultValue={profile.data.employment_start ?? ""} /></label>
      <button className="primary" disabled={busy}>Save profile</button>
    </form>}
    <div className="panel-head wrap"><h3>{employee ? "Licences, permits and documents" : "Permits and documents"}</h3>
      <button className="secondary" disabled={busy} onClick={() => setEditing("new")}>Add record</button></div>
    {editing && <form className="settings" key={record?.id ?? "new"} onSubmit={saveRecord}>
      <label>Record type<select name="kind" defaultValue={record?.kind ?? (employee ? "LICENSE" : "PERMIT")}>
        {employee && <option value="LICENSE">Licence</option>}<option value="PERMIT">Permit</option>
        <option value="DOCUMENT">Document</option></select></label>
      <label>Title<input name="title" required maxLength={120} defaultValue={record?.title} /></label>
      <label>Reference<input name="reference" maxLength={100} defaultValue={record?.reference ?? ""} /></label>
      <label>Expiry date<input name="expiresOn" type="date" defaultValue={record?.expires_on ?? ""} /></label>
      <label>{record?.file_name ? "Replace attachment" : "Attach file"}
        <input type="file" name="file" accept=".pdf,.png,.jpg,.jpeg" />
        <small>PDF, PNG or JPEG, up to 4 MB.{record?.file_name && " Current: " + record.file_name}</small></label>
      <div className="form-buttons"><button className="primary" disabled={busy}>Save record</button>
        <button type="button" className="secondary" disabled={busy} onClick={() => setEditing(undefined)}>Cancel</button></div>
    </form>}
    {message && <p className="empty" role="status">{message}</p>}
    {records.isPending && <p className="empty">Loading records…</p>}
    {records.isError && <p className="empty error">{records.error.message}</p>}
    {records.data && <RecordList records={records.data} edit={busy ? undefined : setEditing}
      remove={busy ? undefined : item => void remove(item)} download={busy ? undefined : item => void act(() =>
      downloadFile(`${path}/${item.id}/file`,token,item.file_name!))} />}
  </section>;
}

export function MyFleetProfile({token}: {token: string}) {
  const [error,setError] = useState("");
  const profile = useQuery({queryKey:["my-fleet-profile",token], queryFn: () =>
    api<DriverData>("/phone/my-profile",token),retry:false});
  const data = profile.data;
  return <details className="fleet-profile my-fleet-profile">
    <summary>My profile and vehicles</summary>
    {profile.isPending && <p className="empty">Loading profile…</p>}
    {profile.isError && <p className="empty error">{profile.error.message} <button className="secondary"
      onClick={() => void profile.refetch()}>Retry</button></p>}
    {data && <>
      <Details rows={[["Name",data.employee.name],["Email",data.employee.email],["Employee number",data.employee.employee_number],
        ["Contact phone",data.employee.phone],["Job title",data.employee.job_title],["Employment start",data.employee.employment_start]]} />
      <h3>My licences, permits and documents</h3>
      <RecordList records={data.records} download={item => {setError(""); void
        downloadFile(`/phone/my-profile/records/${item.id}/file`,token,item.file_name!).catch(e => setError(e.message));}} />
      {error && <p className="empty error" role="alert">{error}</p>}
      <h3>Assigned vehicles</h3>
      {data.vehicles.length === 0 && <p className="empty">No vehicle is currently assigned to you.</p>}
      {data.vehicles.map(({vehicle,permits}) => <section key={vehicle.id}>
        <h4>{vehicle.name}</h4>
        <Details rows={[["Registration",vehicle.registration],["Make",vehicle.make],["Model",vehicle.model],
          ["Fleet",vehicle.fleet_name],["GPS device",vehicle.device_name ?? vehicle.device_id]]} />
        {permits.length > 0 && <RecordList records={permits} />}
      </section>)}
    </>}
  </details>;
}
