import { useEffect, useRef } from "react";

type Change = {topics: string[]; devices: string[] | null};

export function useTripLive(onChange: (change: Change | null) => void) {
  const handler = useRef(onChange);
  useEffect(() => {handler.current=onChange;},[onChange]);
  useEffect(() => {
    const changed = (event: Event) => {
      const change = (event as CustomEvent<Change>).detail;
      if (Array.isArray(change?.topics)) handler.current(change);
    };
    const resync = () => handler.current(null);
    window.addEventListener("fleet:live-change",changed);
    window.addEventListener("fleet:live-resync",resync);
    window.addEventListener("online",resync);
    return () => {
      window.removeEventListener("fleet:live-change",changed);
      window.removeEventListener("fleet:live-resync",resync);
      window.removeEventListener("online",resync);
    };
  },[]);
}
