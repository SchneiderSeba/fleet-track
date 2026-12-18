export type FleetChange = { topics: string[]; devices: string[] | null };

export function parseFleetMessage(data: unknown):
  {type: "ready" | "legacy"} | ({type: "change"} & FleetChange) | undefined {
  if (data === "refresh") return {type:"legacy"};
  if (typeof data !== "string") return;
  try {
    const message = JSON.parse(data);
    if (message?.type === "ready") return {type:"ready"};
    if (message?.type === "change" && Array.isArray(message.topics) &&
        message.topics.every((topic: unknown) => typeof topic === "string") &&
        (message.devices === null || (Array.isArray(message.devices) &&
          message.devices.every((device: unknown) => typeof device === "string")))) {
      return {type:"change",topics:message.topics,devices:message.devices};
    }
  } catch { /* ignore unknown frames */ }
}

type VehicleState = { connectivity: string; gps: string; heartbeat_age_ms?: number | null };
const delayed = 12000;
const offline = 30000;

export function ageVehicle<T extends VehicleState>(item: T, elapsed: number): T {
  if (item.heartbeat_age_ms == null || item.connectivity === "OFFLINE") return item;
  const age = item.heartbeat_age_ms + Math.max(0,elapsed);
  if (age >= offline) return {...item,connectivity:"OFFLINE",gps:"UNKNOWN"};
  if (age >= delayed && item.connectivity !== "DELAYED") return {...item,connectivity:"DELAYED"};
  return item;
}

export function nextVehicleTransition(items: VehicleState[], elapsed: number): number | undefined {
  let when = Infinity;
  for (const item of items) {
    if (item.heartbeat_age_ms == null || item.connectivity === "OFFLINE") continue;
    const age = item.heartbeat_age_ms + Math.max(0,elapsed);
    if (age < delayed && item.connectivity !== "DELAYED") when = Math.min(when,delayed-age);
    else if (age < offline) when = Math.min(when,offline-age);
  }
  return Number.isFinite(when) ? when : undefined;
}
