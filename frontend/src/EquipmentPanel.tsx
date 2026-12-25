import { useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, downloadFile } from "./api";

type Option = {id:number;name:string};
type Unit = {id:number;serial:string;name:string;location:string;available:boolean;condition:string};
type Assignment = {id:number;equipmentId:number;serial:string;name:string;driver:string;issuedAt:string;issueReason:string;
  receivedAt:string|null;receiptCondition:string|null;receiptNote:string|null;receiptPhoto:boolean;
  returnedAt:string|null;returnCondition:string|null;returnNote:string|null;returnPhoto:boolean;recoveredBy:number|null;recoveryReason:string|null};
type AdminView = {items:Option[];locations:Option[];drivers:Option[];equipment:Unit[];assignments:Assignment[]};
const formatted = (at:string) => new Date(at).toLocaleString();

export function EquipmentPanel({token,admin=false}:{token:string;admin?:boolean}) {
  const client=useQueryClient();
  const root=admin?"/admin/equipment":"/phone/equipment";
  const key=["equipment",root,token];
  const query=useQuery({queryKey:key,queryFn:()=>api<AdminView|Assignment[]>(root,token)});
  const [busy,setBusy]=useState(false);
  const [feedback,setFeedback]=useState<{message:string;error:boolean}>();
  const view=!Array.isArray(query.data)?query.data:undefined;
  const assignments=Array.isArray(query.data)?query.data:view?.assignments??[];
  async function submit(event:FormEvent<HTMLFormElement>,path:string,build?:(data:FormData)=>unknown) {
    event.preventDefault();
    const form=event.currentTarget, values=new FormData(form);
    setBusy(true);setFeedback(undefined);
    try {
      await api(path,token,{method:"POST",body:build?JSON.stringify(build(values)):values});
      form.reset();
      await client.invalidateQueries({queryKey:["equipment"]});
      await client.invalidateQueries({queryKey:["inventory"]});
      setFeedback({message:"Saved.",error:false});
    } catch (error) {setFeedback({message:(error as Error).message,error:true});}
    finally {setBusy(false);}
  }
  async function evidence(id:number,stage:string) {
    try {await downloadFile(root+"/"+id+"/evidence/"+stage,token,"equipment-"+stage+".jpg");}
    catch (error) {setFeedback({message:(error as Error).message,error:true});}
  }
  function select(name:string,label:string,options:Option[]) {
    return <label>{label}<select name={name} defaultValue="" required>
      <option value="" disabled>Choose {label.toLowerCase()}</option>
      {options.map(o=><option key={o.id} value={o.id}>{o.name}</option>)}
    </select></label>;
  }
  const inStock=view?.equipment.filter(e=>e.available)??[];
  return <section className="panel inventory-body equipment-panel" aria-label="Equipment">
    <h2>{admin?"Equipment inventory":"My equipment"}</h2>
    {feedback&&<p className={feedback.error?"error":""} role={feedback.error?"alert":"status"}>{feedback.message}</p>}
    {query.isPending&&<p>Loading equipment…</p>}
    {query.isError&&<p role="alert">{query.error.message}</p>}
    {view&&<>
      <details>
        <summary>Register equipment</summary>
        <p>Register each physical unit by serial number under a serialized catalog item and a depot.</p>
        <form className="inventory-form" onSubmit={e=>void submit(e,root,d=>({itemId:Number(d.get("item")),locationId:Number(d.get("depot")),serial:d.get("serial")}))}>
          {select("item","Catalog item",view.items)}{select("depot","Depot",view.locations)}
          <label>Serial number<input name="serial" maxLength={120} required /></label>
          <button className="primary" disabled={busy||!view.items.length||!view.locations.length}>Register serial</button>
        </form>
      </details>
      <details>
        <summary>Assign equipment</summary>
        <form className="inventory-form" onSubmit={e=>void submit(e,root+"/assignments",d=>({equipmentId:Number(d.get("equipment")),driverId:Number(d.get("driver")),reason:d.get("reason")}))}>
          {select("equipment","Equipment",inStock.map(e=>({id:e.id,name:e.name+" · "+e.serial})))}
          {select("driver","Driver",view.drivers)}
          <label>Reason<input name="reason" maxLength={500} required /></label>
          <button className="primary" disabled={busy||!inStock.length||!view.drivers.length}>Assign equipment</button>
        </form>
      </details>
      <h3>Registered serials</h3>
      {!view.equipment.length&&<p>No serials registered yet.</p>}
      <ul>{view.equipment.map(e=><li key={e.id}>
        <strong>{e.name} · {e.serial}</strong> · {e.location} · {e.available?"Available":e.condition==="DAMAGED"?"Unavailable (damaged)":"Assigned"} · {e.condition.toLowerCase()}
      </li>)}</ul>
    </>}
    <h3>Assignments</h3>
    {query.isSuccess&&!assignments.length&&<p>No equipment assignments yet.</p>}
    {assignments.map(a=><details key={a.id} className="inventory-card">
      <summary><strong>{a.name} · {a.serial}</strong> · {a.returnedAt?"Returned":a.receivedAt?"Received":"Awaiting receipt"}</summary>
      {admin&&<p>Driver: {a.driver}</p>}
      <p>Issued {formatted(a.issuedAt)} · {a.issueReason}</p>
      {a.receivedAt&&<p>Received {formatted(a.receivedAt)} · {a.receiptCondition?.toLowerCase()} {a.receiptNote}</p>}
      {a.receiptPhoto&&<button type="button" onClick={()=>void evidence(a.id,"receipt")}>Download receipt evidence</button>}
      {a.returnedAt&&<p>Returned {formatted(a.returnedAt)} · {a.returnCondition?.toLowerCase()} {a.returnNote}</p>}
      {a.recoveredBy!=null&&<p>Administrative recovery · Administrator #{a.recoveredBy} · {a.recoveryReason}{!a.receivedAt?" · No driver receipt recorded":""}</p>}
      {a.returnPhoto&&<button type="button" onClick={()=>void evidence(a.id,"return")}>Download return evidence</button>}
      {admin&&!a.returnedAt&&<form className="inventory-form" onSubmit={e=>void submit(e,root+"/"+a.id+"/recover",
          d=>({condition:d.get("condition"),reason:String(d.get("reason")??"").trim()}))}>
        <p>Use only when the physical serial has been returned. The original issue and receipt history will be preserved.</p>
        <label>Return condition<select name="condition" defaultValue="" required>
          <option value="" disabled>Choose condition</option><option value="GOOD">Good</option>
          <option value="WORN">Worn</option><option value="DAMAGED">Damaged</option>
        </select></label>
        <label>Recovery reason<input name="reason" maxLength={500} required /></label>
        <button className="primary" disabled={busy}>Record administrative return</button>
      </form>}
      {!admin&&!a.returnedAt&&<form key={a.receivedAt?"return":"receipt"} className="inventory-form"
          onSubmit={e=>void submit(e,root+"/"+a.id+(a.receivedAt?"/return":"/receipt"))}>
        <label>Condition<select name="condition" defaultValue="GOOD"><option value="GOOD">Good</option><option value="WORN">Worn</option><option value="DAMAGED">Damaged</option></select></label>
        <label>Notes<input name="note" maxLength={500} /></label>
        <label>Damage photo (JPEG/PNG, optional)<input type="file" name="photo" accept="image/jpeg,image/png" /></label>
        <button className="primary" disabled={busy}>{a.receivedAt?"Confirm return":"Confirm receipt"}</button>
      </form>}
    </details>)}
  </section>;
}
