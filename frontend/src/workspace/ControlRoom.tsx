import { useState } from "react";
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

export function ControlRoom({session, signOut}: {session: Session; signOut: SignOut}) {
  const [page, setPage] = useState<Page>(pages[0]);
  const [tripTarget,setTripTarget] = useState("");
  const [id, setId] = useState("");
  const connected = useFleetConnection(session.token,signOut);
  const {vehicles,vehiclesQuery,vehiclesVisible,attempts,analyticsLoaded} = useFleetOverview(page,session.token,connected,signOut);
  const selected = vehicles.find(item => item.id === id);
  return <div className="shell">
    <WorkspaceNavigation page={page} session={session} navigate={next=>{setTripTarget("");setPage(next);}} signOut={signOut} />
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
        {page === "Administration" && <Administration token={session.token} scope={JSON.stringify([session.organizationId,session.accountId])} />}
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
