import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { ApiError, api } from "../api";
import { ageVehicle, nextVehicleTransition } from "../fleetLive";
import type { SignOut } from "../session";
import type { Attempt, Vehicle } from "./types";
import type { Page } from "./WorkspaceNavigation";

export function useFleetOverview(page: Page, token: string, connected: boolean, signOut: SignOut) {
  const vehiclesVisible = ["Overview","Trip history","Trips","Alerts"].includes(page);
  const vehiclesQuery = useQuery({queryKey:["vehicles"],queryFn:()=>api<Vehicle[]>("/vehicles",token),
    enabled:vehiclesVisible,refetchInterval:connected ? false : 4500,staleTime:connected ? Infinity : 0});
  useEffect(() => {
    if (vehiclesQuery.error instanceof ApiError && vehiclesQuery.error.status === 401) {
      signOut("Your session ended. Sign in again.");
    }
  },[vehiclesQuery.error,signOut]);
  const analytics = useQuery({queryKey:["analytics"],queryFn:()=>api<{attempts: Attempt[]}>("/analytics",token),
    enabled:page==="Overview" || page==="Reconstruction",refetchInterval:connected ? false : 8000,
    staleTime:connected ? Infinity : 0});
  const [clock,updateClock] = useState(Date.now);
  const observedAt = vehiclesQuery.dataUpdatedAt;
  const elapsed = Math.max(0,clock-observedAt);
  const nextTransition = nextVehicleTransition(vehiclesQuery.data ?? [],elapsed);
  const transitionAt = nextTransition == null ? undefined : observedAt+elapsed+nextTransition;
  useEffect(() => {
    const advance = () => updateClock(Date.now());
    window.addEventListener("focus",advance);
    document.addEventListener("visibilitychange",advance);
    const timer = transitionAt == null ? undefined : window.setTimeout(advance,Math.max(0,transitionAt-Date.now())+5);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener("focus",advance);
      document.removeEventListener("visibilitychange",advance);
    };
  },[transitionAt]);
  useEffect(() => updateClock(Date.now()),[observedAt]);
  const vehicles = (vehiclesQuery.data ?? []).map(item=>ageVehicle(item,elapsed));
  const attempts = analytics.data?.attempts ?? [];
  return {vehicles, vehiclesQuery, vehiclesVisible, attempts, analyticsLoaded:Boolean(analytics.data)};
}
