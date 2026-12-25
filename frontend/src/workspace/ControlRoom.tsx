import { useEffect, useState } from "react";
import { WorkHours } from "../WorkHours";
import { Administration } from "../Administration";
import { AdminTrips } from "../Trips";
import { InventoryWorkspace } from "../InventoryWorkspace";
import { OperationalAlerts } from "../OperationalAlerts";
import { ThemeToggle } from "../Theme";
import type { Session, SignOut } from "../session";
import { Dashboard } from "./Dashboard";
import { TripHistory } from "./RouteHistory";
import { Simulation } from "./Simulation";
import { Reconstruction } from "./Reconstruction";
import { WorkspaceNavigation, displayPage, pages, type Page } from "./WorkspaceNavigation";
import { time } from "./presentation";
import { useFleetConnection } from "./useFleetConnection";
import { useFleetOverview } from "./useFleetOverview";

const vehiclesHash="#administration/vehicles";
type VehicleRoute={id?:string};
function vehicleLocation():VehicleRoute|undefined {
  const hash=window.location.hash;
  if(hash===vehiclesHash) return {};
  if(hash.startsWith(vehiclesHash+"/")) {
    try {
      const id=decodeURIComponent(hash.slice(vehiclesHash.length+1));
      if(/^[A-Za-z0-9][A-Za-z0-9_-]{0,79}$/.test(id)) return {id};
    } catch { /* Invalid bookmarks fall back to the workspace. */ }
  }
}

export function ControlRoom({session, signOut}: {session: Session; signOut: SignOut}) {
  const [vehicleRoute,setVehicleRoute]=useState(vehicleLocation);
  const [page,setPage]=useState<Page>(()=>vehicleLocation()?"Administration":pages[0]);
  useEffect(()=>{
    function sync(){
      const route=vehicleLocation();setVehicleRoute(route);
      if(route)setPage("Administration");
    }
    window.addEventListener("popstate",sync);
    window.addEventListener("hashchange",sync);
    return()=>{window.removeEventListener("popstate",sync);window.removeEventListener("hashchange",sync);};
  },[]);
  function openVehicle(id?:string) {
    const hash=id?vehiclesHash+"/"+encodeURIComponent(id):vehiclesHash;
    if(window.location.hash!==hash)window.history.pushState({fleetVehicleFromList:!!id&&window.location.hash===vehiclesHash},"",hash);
    setVehicleRoute(id?{id}:{});setPage("Administration");
  }
  function closeVehicle() {
    if(window.history.state?.fleetVehicleFromList){window.history.back();return;}
    window.history.replaceState(null,"",vehiclesHash);
    setVehicleRoute({});
  }
  function clearVehicleRoute() {
    if(vehicleLocation())window.history.replaceState(null,"",window.location.pathname+window.location.search);
    setVehicleRoute(undefined);
  }
  function navigate(next:Page) {
    if(next!=="Administration")clearVehicleRoute();
    setTripTarget("");setPage(next);
  }
  const [tripTarget,setTripTarget] = useState("");
  const [id, setId] = useState("");
  const connected = useFleetConnection(session.token,signOut);
  const {vehicles,vehiclesQuery,vehiclesVisible,attempts,analyticsLoaded} = useFleetOverview(page,session.token,connected,signOut);
  const selected = vehicles.find(item => item.id === id);
  return <div className="shell">
    <WorkspaceNavigation page={page} session={session} navigate={navigate} signOut={signOut} />
    <main className="workspace">
      <header className="workspace-head"><div className="workspace-title">
        <span className="workspace-context">Operations</span><span className="workspace-divider" aria-hidden="true">/</span>
        <h1>{displayPage(page)}</h1></div>
        <div className="header-actions">
          {page === "Overview" && vehiclesQuery.dataUpdatedAt > 0 && <span className={`connection-pill ${connected ? "connected" : ""}`}>
            <i />{vehiclesQuery.isError ? "Connection interrupted" : connected ? "Live" : "Polling"} · {time(new Date(vehiclesQuery.dataUpdatedAt).toISOString())}
          </span>}
          <span className="desktop-theme"><ThemeToggle /></span>
        </div></header>
      <div className="workspace-content">
        {vehiclesVisible && vehiclesQuery.isError && <p className="error" role="alert">{vehiclesQuery.error.message}</p>}
        {page === "Overview" && <Dashboard vehicles={vehicles.filter(item => !item.archived_phone)} attempts={attempts} selected={selected?.archived_phone ? undefined : selected} select={setId}
          token={session.token} connected={connected} updatedAt={vehiclesQuery.dataUpdatedAt} openHistory={() => setPage("Trip history")} />}
        {page === "Trip history" && <TripHistory token={session.token} connected={connected} vehicles={vehicles} selected={selected} select={setId} />}
        {page === "Reconstruction" && <Reconstruction attempts={attempts} loaded={analyticsLoaded} />}
        {page === "Simulation" && <Simulation token={session.token} />}
        {page === "Inventory" && <InventoryWorkspace token={session.token} scope={JSON.stringify([session.organizationId,session.accountId])} />}
        {page === "Administration" && <Administration token={session.token} scope={JSON.stringify([session.organizationId,session.accountId])}
          vehicleRoute={vehicleRoute} openVehicle={openVehicle} closeVehicle={closeVehicle} clearVehicleRoute={clearVehicleRoute} />}
        {page === "Alerts" && <OperationalAlerts token={session.token}
          hasVehicle={vehicleId=>vehicles.some(item=>item.id===vehicleId&&!item.archived_phone)}
          openVehicle={vehicleId=>{setId(vehicleId);setPage("Overview");}}
          openTrip={tripId=>{setTripTarget(tripId);setPage("Trips");}} />}
        {page === "Work hours" && <WorkHours token={session.token} admin />}
        {page === "Trips" && <AdminTrips liveConnected={connected} token={session.token} vehicles={vehicles} initialTripId={tripTarget} />}
      </div>
    </main>
  </div>;
}
