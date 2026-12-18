import { ApiError, api } from "./api";
import type { PhoneOutbox } from "./phoneOutbox";

type Ack = {committed?: boolean};

export type PhoneDevice = {label: string; vehicleName: string | null;
  vehicleLink: "LINKED" | "ASSIGNED" | "UNLINKED" | "STANDALONE" | "AMBIGUOUS"};

export function phoneDevice(token: string,browser: string) {
  return api<PhoneDevice>(`/phone/trackers/${browser}`,token,{signal:AbortSignal.timeout(10_000)});
}

export function registerPhone(token: string,browser: string,attach=false,legacyBrowser?: string) {
  return send<PhoneDevice>(`/phone/trackers/${browser}${attach ? "?attach=true" : ""}`,token,legacyBrowser ? {legacyBrowser} : undefined);
}

function send<T>(path: string,token: string,body?: object) {
  return api<T>(path,token,{method:"POST",body:body === undefined ? undefined : JSON.stringify(body),
    signal:AbortSignal.timeout(10_000)});
}

export function startShift(token: string,id: string) {
  return send<{id:string;ended_at:string|null}>("/phone/work-hours/start",token,{id});
}

export function pulseShift(token: string,id: string) {
  return send(`/phone/work-hours/${id}/pulse`,token);
}

export async function syncOutbox(queue: PhoneOutbox,token: string,deviceReady: () => Promise<string>,sendGps=true) {
  const head = await queue.snapshot();
  let closureError: unknown;
  if (head.stop) {
    try {
      await send(`/phone/work-hours/${head.stop.id}/stop`,token,{endedAt:head.stop.endedAt,gpsPermissionDenied:head.stop.gpsPermissionDenied});
      await queue.acknowledge("stop:" + head.stop.id);
    } catch (error) {
      // A server-side validation issue with a closure must not strand GPS readings.
      if (!(error instanceof ApiError) || error.status === 401 || error.status === 403 || error.status >= 500) throw error;
      closureError = error;
    }
  }
  if (!head.stop && head.shift && head.pendingPermissionDenied) {
    await send(`/phone/work-hours/${head.shift}/gps-permission-denied`,token);
    await queue.acknowledgePermissionDenied(head.shift);
  }
  const batch = sendGps ? await queue.batch() : [];
  let waiting = false;
  if (batch.length) {
    const dev = `/phone/trackers/${await deviceReady()}`;
    await send(dev+"/heartbeat",token,{synced:false});
    for (const entry of batch) {
      if (entry.kind === "stop") continue;
      try {
        const path = entry.kind === "signal" ? "/signal-events" : "/positions";
        const result = await send<Ack>(dev+path,token,entry.data);
        if (result.committed === true) await queue.acknowledge(entry.id);
        else waiting = true;
      } catch (error) {
        if (error instanceof ApiError && error.status === 400) await queue.rejectEntry(entry.id);
        else throw error;
      }
    }
    const after = await queue.snapshot();
    await send(dev+"/heartbeat",token,{synced:after.pendingPositions + after.pendingSignals === 0});
  }
  return {waiting,closureError};
}

export async function pulseDevice(token:string,browser:string,synced:boolean) {
  await send(`/phone/trackers/${browser}/heartbeat`,token,{synced});
}
