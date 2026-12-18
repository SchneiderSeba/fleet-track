import { useEffect, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { parseFleetMessage, type FleetChange } from "../fleetLive";
import type { SignOut } from "../session";

export function useFleetConnection(token: string, signOut: SignOut) {
  const [connected, setConnected] = useState(false);
  const client = useQueryClient();
  useEffect(() => {
    let active = true;
    let timer: number | undefined;
    let socket: WebSocket | undefined;
    function connect() {
      let ready = false;
      socket = new WebSocket(`${location.protocol === "https:" ? "wss:" : "ws:"}//${location.host}/ws`);
      socket.onopen = () => socket?.send(token);
      socket.onmessage = event => {
        if (!active) return;
        const message = parseFleetMessage(event.data);
        if (!message) return;
        if (!ready && message.type !== "change") {
          ready = true;
          setConnected(true);
          void client.invalidateQueries({queryKey:["vehicles"]},{cancelRefetch:false});
          void client.invalidateQueries({queryKey:["analytics"]},{cancelRefetch:false});
          window.dispatchEvent(new Event("fleet:live-resync"));
        }
        if (message.type === "change" || message.type === "legacy") {
          const detail: FleetChange = message.type === "change" ? message : {topics:["vehicles","history","trips","analytics"],devices:null};
          for (const topic of ["vehicles","analytics"]) if (detail.topics.includes(topic)) {
            void client.invalidateQueries({queryKey:[topic]},{cancelRefetch:false});
          }
          window.dispatchEvent(new CustomEvent<FleetChange>("fleet:live-change",{detail}));
        }
      };
      socket.onclose = event => {
        if (!active) return;
        if (event.code === 1008) { signOut("Your session ended. Sign in again."); return; }
        setConnected(false);
        window.dispatchEvent(new Event("fleet:live-offline"));
        timer = window.setTimeout(connect, 5000);
      };
    }
    connect();
    return () => { active = false; window.clearTimeout(timer); socket?.close(); };
  }, [token, client, signOut]);
  return connected;
}
