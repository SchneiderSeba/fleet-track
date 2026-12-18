import type { HistorySource } from "../routeReplay";

export type Point = { latitude: number; longitude: number; recorded_at: string; provenance: string } & HistorySource;
export type Vehicle = Point & { id: string; device_id: string | null; device_name?: string; heartbeat_age_ms?: number | null; archived_phone?: boolean; has_phone_history?: boolean; name: string; fleet: string | null; connectivity: string; gps: string; speed_kmh: number | null };
export type Result = { positions: Point[]; qualityScore: number | null; processingTimeMs: number; warnings: string[] };
export type Attempt = { id: number; start_at: string; end_at: string; status: string; active: boolean; result: string | null };
export type History = { positions: Point[]; reconstructions: Attempt[]; signals: {recorded_at: string; gps_status: string}[]; truncated: boolean };
