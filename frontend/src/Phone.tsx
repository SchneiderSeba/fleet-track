import { useEffect, useRef, useState } from "react";
import { api } from "./api";
import { DriverTrips } from "./Trips";
import { Icon } from "./Icon";

type Sample = {
  eventId: string; sequence: number; recordedAt: string; latitude: number; longitude: number;
  accuracy: number; speed: number | null; heading: number | null; altitude: number | null;
};

function storageKey(account: string) { return "fleettrack-phone:" + account.toLowerCase(); }

export function Phone({ token, account, signOut }: { token: string; account: string; signOut: () => void }) {
  const key = storageKey(account);
  const [active, setActive] = useState(false);
  const [label, setLabel] = useState("");
  const [message, setMessage] = useState("Ready to request your location.");
  const [last, setLast] = useState<Sample>();
  const [pending, setPending] = useState(0);
  const [sent, setSent] = useState(0);
  const watch = useRef<number>();
  const lastTimestamp = useRef(0);
  const browser = useRef("");
  const sending = useRef(false);
  const enrolled = useRef(false);

  async function registerPhone() {
    const id = browser.current;
    if (!id) throw new Error("Open this page over HTTPS to register your phone.");
    if (!enrolled.current) {
      const device = await api<{ label: string }>("/phone/devices/" + id, token, { method: "POST" });
      enrolled.current = true;
      setLabel(device.label);
    }
    return id;
  }

  function getQueue(): Sample[] {
    return JSON.parse(localStorage.getItem(key + ":queue") || "[]") as Sample[];
  }

  function clearWatch() {
    if (watch.current !== undefined) navigator.geolocation.clearWatch(watch.current);
    watch.current = undefined;
  }

  function stop() {
    clearWatch();
    setActive(false);
    setMessage("Capture paused. Pending readings can still sync.");
  }

  useEffect(() => {
    if (!window.isSecureContext) return;
    browser.current = localStorage.getItem(key + ":id") ?? crypto.randomUUID();
    localStorage.setItem(key + ":id", browser.current);
    setPending(getQueue().length);
    let disposed = false;
    async function flush() {
      if (disposed || sending.current || !navigator.onLine || !getQueue().length) return;
      sending.current = true;
      try {
        const path = "/phone/devices/" + browser.current;
        if (!enrolled.current) {
          const device = await api<{ label: string }>(path, token, { method: "POST" });
          enrolled.current = true;
          if (!disposed) setLabel(device.label);
        }
        for (const sample of getQueue().slice(0, 10)) {
          const result = await api<{ committed: boolean }>(path + "/positions", token,
            { method: "POST", body: JSON.stringify(sample) });
          if (result.committed) {
            const remaining = getQueue().filter(item => item.eventId !== sample.eventId);
            localStorage.setItem(key + ":queue", JSON.stringify(remaining));
            if (!disposed) { setPending(remaining.length); setSent(value => value + 1); }
          }
        }
      } catch {
        if (!disposed) setMessage("Waiting for FleetTrack. Pending readings are saved on this phone.");
      } finally {
        sending.current = false;
      }
    }
    const timer = window.setInterval(flush, 1500);
    window.addEventListener("online", flush);
    void flush();
    return () => {
      disposed = true;
      window.clearInterval(timer);
      window.removeEventListener("online", flush);
      clearWatch();
    };
  }, [key, token]);

  function start() {
    if (!window.isSecureContext || !navigator.geolocation) {
      setMessage("Open this page over HTTPS in a browser with location access.");
      return;
    }
    if (watch.current !== undefined) return;
    setActive(true);
    setMessage("Waiting for a GPS fix…");
    watch.current = navigator.geolocation.watchPosition(position => {
      if (position.timestamp - lastTimestamp.current < 3000) return;
      lastTimestamp.current = position.timestamp;
      const { latitude, longitude, accuracy, speed, heading, altitude } = position.coords;
      try {
        const sequence = Number(localStorage.getItem(key + ":sequence") || 0) + 1;
        const sample = { eventId: crypto.randomUUID(), sequence,
          recordedAt: new Date(position.timestamp).toISOString(),
          latitude, longitude, accuracy, speed, heading, altitude };
        const queue = getQueue();
        if (queue.length >= 10000) { stop(); setMessage("Local queue is full. Reconnect before resuming."); return; }
        queue.push(sample);
        localStorage.setItem(key + ":queue", JSON.stringify(queue));
        localStorage.setItem(key + ":sequence", String(sequence));
        setPending(queue.length);
        setLast(sample);
        setMessage(navigator.onLine ? "Capturing location" : "Offline. Saving readings on this phone.");
      } catch {
        stop();
        setMessage("This browser could not save the position. Check available storage.");
      }
    }, error => {
      if (error.code === error.PERMISSION_DENIED) {
        stop();
        setMessage("Location permission denied. Enable location for this site and try again.");
      } else {
        setMessage("Waiting for the phone to get a GPS fix.");
      }
    }, { enableHighAccuracy: true, maximumAge: 1000, timeout: 15000 });
  }

  return <main className="phone-page">
    <div className="phone-card">
      <header><span className="brand-mark"><Icon name="navigation" /></span><strong>FleetTrack</strong><button className="quiet with-icon" onClick={signOut}><Icon name="logout" />Sign out</button></header>
      <h1>Driver GPS</h1>
      <p>Share this phone’s location with your fleet. Keep this page open and the screen awake while testing.</p>
      <div className="phone-status" role="status"><strong>{label || "This phone"}</strong><span>{message}</span></div>
      {last && <p className="coordinates">{last.latitude.toFixed(5)}, {last.longitude.toFixed(5)} · ±{Math.round(last.accuracy)} m</p>}
      <div className="phone-stats"><div><strong>{sent}</strong><span>Confirmed</span></div><div><strong>{pending}</strong><span>On this phone</span></div></div>
      {active ? <button className="primary" onClick={stop}>Stop sharing</button> : <button className="primary" onClick={start}>Start sharing GPS</button>}
      <DriverTrips token={token} registerPhone={registerPhone} />
    </div>
  </main>;
}
