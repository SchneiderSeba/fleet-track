import { useState } from "react";
import { InventoryStock } from "./Inventory";
import { EquipmentPanel } from "./EquipmentPanel";
import { PurchasingPanel } from "./PurchasingPanel";

const tabs=["Stock","Equipment","Purchasing"] as const;
export function InventoryWorkspace({token}:{token:string}) {
  const [view,setView]=useState<typeof tabs[number]>("Stock");
  return <section className="inventory-layout" aria-label="Inventory workspace">
    <nav className="inventory-nav" aria-label="Inventory sections">{tabs.map(tab=>
      <button key={tab} type="button" aria-pressed={tab===view} className={tab===view?"primary":""}
        onClick={()=>setView(tab)}>{tab}</button>
    )}</nav>
    {view==="Stock" && <InventoryStock token={token}/>}
    {view==="Equipment" && <EquipmentPanel token={token} admin/>}
    {view==="Purchasing" && <PurchasingPanel token={token}/>}
  </section>;
}
