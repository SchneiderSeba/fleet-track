import { useCallback, useEffect, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Login } from "./Login";
import { Phone } from "./Phone";
import { ControlRoom } from "./workspace/ControlRoom";
import type { Session } from "./session";

export function App() {
  const queryClient = useQueryClient();
  const mobile = window.location.pathname === "/driver" || window.location.pathname === "/driver/";
  const sessionKey = "fleettrack-session-v2";
  const [session, setSession] = useState<Session | null>(() => {
    const stored = JSON.parse(sessionStorage.getItem(sessionKey) || "null") as Session | null;
    return stored?.role === "ADMIN"
      || (stored?.role === "DRIVER" && stored.organizationId && /^[1-9][0-9]*$/.test(stored.accountId)) ? stored : null;
  });
  useEffect(() => {
    if (!session) return;
    if (session.role === "DRIVER" && !mobile) window.location.replace("/driver");
    if (session.role !== "DRIVER" && mobile) window.location.replace("/");
  }, [session, mobile]);
  const [notice,setNotice] = useState<string>();
  const signOut = useCallback((reason?: string) => {
    sessionStorage.removeItem(sessionKey); queryClient.clear(); setNotice(reason); setSession(null);
  },[queryClient,sessionKey]);
  if (!session) return <Login phone={mobile} notice={notice} onLogin={value => {
    sessionStorage.setItem(sessionKey, JSON.stringify(value)); setSession(value);
  }} />;
  if ((session.role === "DRIVER") !== mobile) return null;
  if (mobile) return <Phone key={session.token} token={session.token} organizationId={session.organizationId} accountId={session.accountId} email={session.email} signOut={signOut} />;
  return <ControlRoom session={session} signOut={signOut} />;
}
