/// <reference types="vite/client" />
import { useEffect, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { ApiError } from "./api";
import { DriverTrips } from "./Trips";
import { EquipmentPanel } from "./EquipmentPanel";
import { WorkHours } from "./WorkHours";
import { Icon } from "./Icon";
import { ThemeToggle } from "./Theme";
import { MyFleetProfile } from "./FleetRecords";
import { legacyBrowser, openPhoneDatabase, PhoneOutbox } from "./phoneOutbox";
import type { GpsFix, Snapshot } from "./phoneOutbox";
import { phoneDevice, pulseDevice, pulseShift, registerPhone as enrollPhone, startShift, syncOutbox, type PhoneDevice } from "./phoneSync";

type Gps = "Paused" | "Waiting for GPS" | "GPS fix available" | "No GPS signal" | "GPS fix stale" | "Location permission denied";
type Connection = "Offline" | "Network available" | "FleetTrack unavailable" | "Sign-in required";
const errorText = (error: unknown) => error instanceof Error ? error.message : "Something went wrong.";

export function Phone({ token, organizationId, accountId, email, signOut }:
  {token: string; organizationId: string; accountId: string; email: string; signOut: (reason?: string) => void}) {
  const query = useQueryClient();
  const outbox = useRef<PhoneOutbox>();
  const watch = useRef<number>();
  const enrolling = useRef<Promise<string>>();
  const registered = useRef(false);
  const legacyHint = useRef<string>();
  const revoked = useRef(false);
  const mounted = useRef(false);
  const lastTimestamp = useRef(0);
  const kick = useRef<() => void>(() => {});
  const stopTime = useRef<string>();
  const operation = useRef(false);
  const [snapshot,setSnapshot] = useState<Snapshot>();
  const [active,setActive] = useState(false);
  const [busy,setBusy] = useState(false);
  const [device,setDevice] = useState<PhoneDevice>();
  const [gps,setGps] = useState<Gps>("Paused");
  const [network,setNetwork] = useState<Connection>(navigator.onLine ? "Network available" : "Offline");
  const [message,setMessage] = useState("");
  const [syncIssue,setSyncIssue] = useState("");
  const [storageFailed,setStorageFailed] = useState(false);
  const [shellReady,setShellReady] = useState(false);
  const [last,setLast] = useState<GpsFix>();

  function showAuthRequired() {
    setNetwork("Sign-in required");
    setSyncIssue("Sign in again on this phone to sync its saved records.");
  }

  function showRevocation() {
    revoked.current = true;
    clearWatch();
    setActive(false);
    setGps("Paused");
    setSyncIssue("This tracker was revoked. Saved readings remain on this phone. Contact your fleet administrator.");
  }

  function clearWatch() {
    if (watch.current !== undefined) navigator.geolocation.clearWatch(watch.current);
    watch.current = undefined;
  }

  async function refresh() {
    const current = await outbox.current?.snapshot();
    if (mounted.current && current) setSnapshot(current);
    return current;
  }

  async function registerPhone(attach=false): Promise<string> {
    const current = await outbox.current?.snapshot();
    if (revoked.current) throw new Error("This tracker was revoked. Contact your fleet administrator.");
    if (!current) throw new Error("Open this page over HTTPS and enable browser storage.");
    if (enrolling.current) {
      if (!attach) return enrolling.current;
      await enrolling.current;
    }
    if (!attach && registered.current) return current.browser;
    enrolling.current = enrollPhone(token,current.browser,attach,legacyHint.current).then(info => {
      registered.current = true;
      legacyHint.current = undefined;
      if (mounted.current) setDevice(info);
      return current.browser;
    }).finally(() => { enrolling.current = undefined; });
    return enrolling.current;
  }

  useEffect(() => {
    mounted.current = true;
    if (!window.isSecureContext || !window.indexedDB) {
      setStorageFailed(true);
      setMessage("Open this page over HTTPS in a browser with IndexedDB storage.");
      return () => { mounted.current = false; };
    }
    let disposed = false;
    let db: IDBDatabase | undefined;
    let running = false;
    let retryAt = 0;
    let failures = 0;
    let nextPulse = 0;

    function issue(error: unknown) {
      if (disposed) return;
      if (error instanceof ApiError && error.status === 410) {
        showRevocation();
        return;
      }
      if (error instanceof ApiError && [401,403].includes(error.status)) {
        showAuthRequired();
        return;
      }
      const lost = !navigator.onLine;
      setNetwork(lost ? "Offline" : "FleetTrack unavailable");
      setSyncIssue(lost ? "" : "Saved records will retry when FleetTrack can be reached.");
    }

    async function flush() {
      const current = outbox.current;
      if (disposed || !current || running || !navigator.onLine || Date.now() < retryAt) return;
      running = true;
      try {
        const before = await current.snapshot();
        const pulsing = watch.current !== undefined && before.shift && !before.stop && !revoked.current && Date.now() >= nextPulse;
        if (pulsing && !revoked.current) {
          nextPulse = Date.now() + 10_000;
          await registerPhone(true);
        }
        if (before.stop || before.pendingPermissionDenied || (!revoked.current && (before.pendingPositions || before.pendingSignals))) {
          const result = await syncOutbox(current,token,registerPhone,!revoked.current);
          if (disposed) return;
          const after = await refresh();
          if ((before.stop && !after?.stop) || (before.pendingPermissionDenied && !after?.pendingPermissionDenied)) void query.invalidateQueries({queryKey:["work-hours",false]});
          if (!revoked.current) setSyncIssue(result.closureError ? "Shift closure is still saved here. Verify this phone’s date and time or ask an administrator."
            : result.waiting ? "Waiting for the server to confirm the saved readings." : "");
          // Unconfirmed positions are retried; they are never removed on a 200 without committed=true.
          if (result.waiting || result.closureError) retryAt = Date.now() + 4000;
        }
        if (disposed) return;
        if (pulsing && watch.current !== undefined && before.shift) {
          // A phone can have Internet even when it cannot read GPS.
          await pulseShift(token,before.shift);
          const browser = await registerPhone();
          const after = await current.snapshot();
          await pulseDevice(token,browser,after.pendingPositions + after.pendingSignals === 0);
        }
        if (!disposed) setNetwork(navigator.onLine ? "Network available" : "Offline");
        failures = 0;
      } catch (error) {
        if (error instanceof ApiError && error.status === 404) registered.current = false;
        retryAt = Date.now() + Math.min(60_000,1500 * 2 ** Math.min(++failures,6)) + Math.random()*500;
        issue(error);
      } finally { running = false; }
    }

    const online = () => { if (!disposed) {setNetwork("Network available"); retryAt = 0; void flush();} };
    const offline = () => { if (!disposed) setNetwork("Offline"); };
    kick.current = () => {retryAt = 0;void flush();};
    const timer = window.setInterval(() => {
      if (watch.current !== undefined && lastTimestamp.current && Date.now()-lastTimestamp.current > 20_000) {
        setGps(current => current === "GPS fix available" ? "GPS fix stale" : current);
      }
      void flush();
    },1500);
    window.addEventListener("online",online);
    window.addEventListener("offline",offline);
    if ("serviceWorker" in navigator && import.meta.env.PROD) {
      void navigator.serviceWorker.register("/driver-sw.js",{scope:"/driver",updateViaCache:"none"})
        .then(() => navigator.serviceWorker.ready)
        .then(() => {if (!disposed) setShellReady(true);})
        .catch(() => { /* The outbox still works; an offline reload may require a connection. */ });
    }

    async function restore() {
      db = await openPhoneDatabase();
      if (disposed) { db.close(); return; }
      const queue = new PhoneOutbox(db,{organizationId,accountId});
      await queue.initialize();
      try { legacyHint.current = await legacyBrowser(db,email,localStorage); }
      catch { /* Legacy metadata is optional; do not block access to the stable queue. */ }
      if (disposed) return;
      outbox.current = queue;
      const current = await refresh();
      if (current && navigator.onLine) void phoneDevice(token,current.browser).then(info => {
        if (!disposed && !registered.current) setDevice(info);
      }).catch(error => { if (error instanceof ApiError && [401,403,410].includes(error.status)) issue(error); });
      void flush();
    }
    void restore().catch(error => {
      if (!disposed) {setStorageFailed(true);setMessage(errorText(error));}
    });
    return () => {
      disposed = true; mounted.current = false; outbox.current = undefined; kick.current = () => {};
      clearWatch(); db?.close();
      window.clearInterval(timer);
      window.removeEventListener("online",online);
      window.removeEventListener("offline",offline);
    };
  },[organizationId,accountId,email,token]);

  async function stop() {
    const current = outbox.current;
    if (!current || operation.current) return;
    operation.current = true;
    clearWatch();
    setActive(false);
    setGps("Paused");
    setBusy(true);
    try {
      stopTime.current ??= new Date().toISOString();
      await current.enqueueStop(stopTime.current);
      stopTime.current = undefined;
      await refresh();
      if (mounted.current) {setMessage("");kick.current();}
    } catch (error) {
      if (mounted.current) setMessage("Could not save your stop time here. Keep this page open and try End shift again: " + errorText(error));
    } finally {operation.current = false; if (mounted.current) setBusy(false);}
  }

  async function start() {
    const current = outbox.current;
    if (!current || operation.current || watch.current !== undefined) return;
    if (revoked.current) return;
    if (!navigator.geolocation) {setMessage("This browser does not support GPS location.");return;}
    operation.current = true;
    setBusy(true);
    setMessage("");
    try {
      const saved = await current.snapshot();
      if (saved.stop) throw new Error("Sync your pending shift closure before starting again.");
      if (navigator.onLine) await registerPhone(true);
      else if (!saved.shift) throw new Error("Connect to the Internet to open or resume a shift.");
      if (!saved.shift) {
        const id = await current.startId();
        await refresh();
        const opened = await startShift(token,id);
        if (!await current.markStarted(id,opened.id,opened.ended_at !== null)) {
          await refresh();
          throw new Error("The shift is already closed or changed. Reopen this page to refresh its state.");
        }
      }
      if (!mounted.current) return;
      await refresh();
      if (!mounted.current) return;
      setActive(true);
      setGps("Waiting for GPS");
      lastTimestamp.current = 0;
      watch.current = navigator.geolocation.watchPosition(position => {
        if (!mounted.current || watch.current === undefined) return;
        if (position.timestamp - lastTimestamp.current < 3000) return;
        lastTimestamp.current = position.timestamp;
        const {latitude,longitude,accuracy,speed,heading,altitude} = position.coords;
        const fix = {latitude,longitude,accuracy,recordedAt:new Date(position.timestamp).toISOString(),
          speed: speed != null && Number.isFinite(speed) && speed >= 0 ? speed : null,
          heading: heading != null && Number.isFinite(heading) && heading >= 0 ? heading : null,
          altitude: altitude != null && Number.isFinite(altitude) ? altitude : null};
        void current.enqueuePosition(fix).then(savedFix => {
          if (!mounted.current || savedFix === null) return;
          if (!savedFix) {
            clearWatch(); setActive(false); setGps("Paused");
            setMessage("This shift is no longer available for capture on this tab.");
            return refresh();
          }
          setGps("GPS fix available");
          setLast(fix);
          return refresh();
        }).catch(error => {
          if (!mounted.current) return;
          clearWatch(); setActive(false); setGps("Paused");
          setMessage("Capture paused to protect saved data. " + errorText(error));
        });
      }, failure => {
        if (!mounted.current || watch.current === undefined) return;
        if (failure.code === failure.PERMISSION_DENIED) {
          clearWatch(); setActive(false); setGps("Location permission denied");
          setMessage("Allow location access to resume, or end the shift.");
          void current.recordPermissionDenied().then(refresh).then(() => kick.current()).catch(error => {
            if (mounted.current) setMessage("Could not save the permission warning: " + errorText(error));
          });
        } else {
          setGps("No GPS signal");
          void current.recordLoss(new Date().toISOString()).then(refresh).catch(error => {
            if (mounted.current) setMessage("Could not save GPS loss: " + errorText(error));
          });
        }
      },{enableHighAccuracy:true,maximumAge:1000,timeout:15_000});
      kick.current();
    } catch (error) {
      if (mounted.current) {
        if (error instanceof ApiError && error.status === 410) showRevocation();
        else if (error instanceof ApiError && [401,403].includes(error.status)) showAuthRequired();
        else setMessage(errorText(error));
      }
    } finally {operation.current = false;if (mounted.current) setBusy(false);}
  }

  return <main className="phone-page">
    <div className="phone-card">
      <header className="phone-header"><span className="brand-mark"><Icon name="truck" /></span><strong>FleetTrack</strong>
        <div className="header-actions"><ThemeToggle />
          <button type="button" className="quiet sign-out" aria-label="Sign out" title="Sign out"
            onClick={() => {clearWatch();signOut();}}><Icon name="logout" /></button>
        </div>
      </header>
      <div className="phone-heading"><p className="eyebrow">{device?.label || "This phone"}</p><h1>Driver GPS</h1>
        {device?.vehicleName && <p className="phone-vehicle"><Icon name="truck" />
          <span>{device.vehicleLink === "UNLINKED" ? "Assigned vehicle" : "Linked vehicle"} · <strong>{device.vehicleName}</strong></span></p>}
        {device?.vehicleLink === "UNLINKED" && <small>{active ? "This phone is not the vehicle’s assigned tracker. Check Devices in Administration." :
          "Start sharing to use this phone if the vehicle has no tracker."}</small>}
        {device?.vehicleLink === "AMBIGUOUS" && <small>Several vehicles are assigned to you. No vehicle was linked automatically.</small>}
      </div>
      <div className="phone-state-grid" role="status" aria-label="Phone status">
        <div className={`phone-state ${network === "Network available" ? "state-ok" : "state-watch"}`}>
          <Icon name={network === "Network available" ? "wifi" : "offline"} />
          <span><small>Connection</small><strong>{network}</strong></span>
        </div>
        <div className={`phone-state ${gps === "GPS fix available" ? "state-ok" : gps === "Paused" ? "" : "state-watch"}`}>
          <Icon name="location" /><span><small>GPS</small><strong>{gps}</strong></span>
        </div>
      </div>
      {(snapshot?.stop || syncIssue || message) && <div className="phone-status" role="status">
        {snapshot?.stop && <strong>Shift closure pending sync</strong>}
        {syncIssue && <span>{syncIssue}</span>}{message && <span>{message}</span>}
        {network === "Sign-in required" && <button className="secondary" type="button" onClick={() => {
          clearWatch();
          signOut("Sign in with the same account to sync saved GPS readings. Resume sharing to capture new readings.");
        }}>Sign in again</button>}
      </div>}
      {last && <p className="coordinates">Last saved fix: {last.latitude.toFixed(5)}, {last.longitude.toFixed(5)} · ±{Math.round(last.accuracy)} m</p>}
      <div className="phone-stats">
        <div><Icon name="signal" /><span>Confirmed readings</span><strong>{snapshot?.confirmed ?? 0}</strong></div>
        <div><Icon name="layers" /><span>Readings on this phone</span><strong>{snapshot?.pendingPositions ?? 0}</strong></div>
      </div>
      {!!snapshot?.pendingSignals && <p>GPS events awaiting sync: {snapshot.pendingSignals}</p>}
      {!!snapshot?.rejected && <p className="error">Rejected GPS entries kept on this phone: {snapshot.rejected}. Contact an administrator.</p>}
      {snapshot && !snapshot.stop && <>
        {!active && <button className="primary" disabled={busy || storageFailed || revoked.current} onClick={() => void start()}>
          {snapshot.shift || snapshot.startRequest ? "Resume sharing GPS" : "Start sharing GPS"}</button>}
        {snapshot.shift && <button className={active ? "primary danger with-icon" : "secondary"} disabled={busy} onClick={() => void stop()}>
          {active && <Icon name="stop" />}{active ? "Stop sharing" : "End shift"}</button>}
      </>}
      {(snapshot?.stop || (!revoked.current && (!!snapshot?.pendingPositions || !!snapshot?.pendingSignals))) && navigator.onLine &&
        <button className="secondary" onClick={() => kick.current()}>Sync now</button>}
      <p>{shellReady ? "This page is ready to reopen offline." : "Open this page while online before you need offline access."}
        {" "}Keep this page in the foreground while sharing. Signing out or reloading pauses capture. Use the same account on this phone to recover unsent records. Older email-based queues are kept on this phone but are not sent automatically.</p>
      <MyFleetProfile token={token} />
      <WorkHours token={token} />
      <EquipmentPanel token={token} />
      <DriverTrips token={token} registerPhone={registerPhone} />
    </div>
  </main>;
}
