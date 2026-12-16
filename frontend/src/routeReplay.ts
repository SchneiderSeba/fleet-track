export type Coordinate = { latitude: number; longitude: number };
export type ReplayFix = Coordinate & { time: string; provenance: string; offRoute?: boolean };
export type ReplayGap = { start: string; end: string; status: "UNKNOWN" | "ESTIMATED"; positions: Coordinate[] | null; reason: string };
export type ReplacedEstimate = { id: number; start: string; end: string; positions: Coordinate[]; reason: string; qualityScore?: number | null };
export type RawAttempt = { id: number; start_at: string; end_at: string; status: string; active: boolean; result: string | null };
export type FixKind = "CONFIRMED" | "RECOVERED";
type Fix = ReplayFix & { at: number; kind: FixKind };
type Interval = ReplayGap & { begin: number; finish: number; distances: number[] };
export type ReplayFrame = {
  status: FixKind | "ESTIMATED" | "UNKNOWN" | "BETWEEN";
  point?: Coordinate;
  reason: string;
};
export type Timeline = {
  fixes: Fix[];
  gaps: Interval[];
  replaced: ReplacedEstimate[];
  marks: number[];
  start: number;
  end: number;
};

const date = (value: string) => Date.parse(value);
const fixKind = (provenance: string): FixKind => provenance === "RECOVERED" ? "RECOVERED" : "CONFIRMED";
const readCoordinate = (value: unknown): value is Coordinate => {
  const point = value as Coordinate | null | undefined;
  return !!point && Number.isFinite(point.latitude) && Math.abs(point.latitude) <= 90 &&
    Number.isFinite(point.longitude) && Math.abs(point.longitude) <= 180;
};
const pathOf = (value: unknown): Coordinate[] | null =>
  Array.isArray(value) && value.length >= 2 && value.every(readCoordinate) ? value : null;

function metres(a: Coordinate, b: Coordinate) {
  const rad = Math.PI / 180;
  const longitude = ((b.longitude - a.longitude + 540) % 360) - 180;
  return Math.hypot((b.latitude - a.latitude) * 111195,
    longitude * 111195 * Math.cos((a.latitude + b.latitude) / 2 * rad));
}

function distances(path: Coordinate[]) {
  let total = 0;
  return path.map((point, index) => {
    if (index) total += metres(path[index - 1], point);
    return total;
  });
}

// Binary search for the first item strictly after the cursor.
function upper<T>(ordered: T[], at: number, time: (value: T) => number) {
  let low = 0, high = ordered.length;
  while (low < high) {
    const mid = (low + high) >>> 1;
    if (time(ordered[mid]) <= at) low = mid + 1;
    else high = mid;
  }
  return low;
}

export function timelineOf(fixes: ReplayFix[], gaps: ReplayGap[], replaced: ReplacedEstimate[] = []): Timeline {
  const points = fixes.filter(p => readCoordinate(p) && Number.isFinite(date(p.time)))
    .map(p => ({...p, at: date(p.time), kind: fixKind(p.provenance)})).sort((a,b) => a.at - b.at);
  const intervals = gaps.flatMap(gap => {
    const begin = date(gap.start), finish = date(gap.end);
    if (!Number.isFinite(begin) || !Number.isFinite(finish) || begin >= finish) return [];
    const positions = pathOf(gap.positions);
    const hasInsideFix = points[upper(points, begin, p => p.at)]?.at < finish;
    const estimated = gap.status === "ESTIMATED" && !!positions && !hasInsideFix;
    // A real observation invalidates the old estimate even if a stale response is still on screen.
    if (gap.status === "ESTIMATED" && hasInsideFix) return [];
    return [{...gap, status: estimated ? "ESTIMATED" as const : "UNKNOWN" as const,
      positions: estimated ? positions : null, begin, finish,
      distances: estimated && positions ? distances(positions) : []}];
  }).sort((a,b) => a.begin - b.begin || a.finish - b.finish);
  const marks = [...new Set([...points.map(p => p.at),
    ...intervals.flatMap(g => [g.begin, Math.floor((g.begin + g.finish) / 2), g.finish])])].sort((a,b) => a-b);
  return {fixes:points, gaps:intervals, replaced:replaced.filter(r => pathOf(r.positions) !== null),
    marks, start:marks.at(0) ?? 0, end:marks.at(-1) ?? 0};
}

export function gapAt(model: Timeline, at: number) {
  const gap = model.gaps[upper(model.gaps, at, g => g.begin) - 1];
  return gap && at <= gap.finish ? gap : undefined;
}

export function frameAt(model: Timeline, at: number): ReplayFrame {
  const index = upper(model.fixes, at, fix => fix.at);
  const fix = model.fixes[index - 1];
  if (fix?.at === at) return {
    status:fix.kind, point:fix, reason:fix.kind === "RECOVERED"
      ? "A real GPS fix delivered after reconnecting." : "A real GPS observation at this time.",
  };
  const gap = gapAt(model,at);
  if (gap?.positions && gap.status === "ESTIMATED") {
    const path = gap.positions;
    const length = gap.distances.at(-1) ?? 0;
    const target = length * (at - gap.begin) / (gap.finish - gap.begin);
    const i = Math.min(path.length - 1, upper(gap.distances, target, d => d));
    const a = path[Math.max(0,i - 1)], b = path[i];
    const fraction = (target - gap.distances[Math.max(0,i - 1)]) /
      (gap.distances[i] - gap.distances[Math.max(0,i - 1)] || 1);
    const lonDelta = ((b.longitude - a.longitude + 540) % 360) - 180;
    return { status:"ESTIMATED", reason:gap.reason,
      point:{latitude:a.latitude + fraction * (b.latitude-a.latitude),
        longitude:((a.longitude + fraction * lonDelta + 540) % 360) - 180} };
  }
  if (gap) return {status:"UNKNOWN",reason:gap.reason};
  const next = model.fixes[index];
  if (fix && next && next.at - fix.at <= 30000) return {status:"BETWEEN",reason:"No GPS fix at this instant. Only the recorded fixes are shown."};
  return {status:"UNKNOWN",reason:"No reliable position is available at this time."};
}

export function nextMark(model: Timeline, at: number, direction: -1 | 1) {
  const next = upper(model.marks, at, m => m);
  if (direction === 1) return model.marks[next] ?? model.end;
  const prior = next - (model.marks[next - 1] === at ? 2 : 1);
  return model.marks[prior] ?? model.start;
}

type EngineResult = {positions?: unknown; warnings?: string[]; explanation?: string; qualityScore?: number | null};
function parseResult(attempt: RawAttempt): EngineResult | undefined {
  try { return attempt.result ? JSON.parse(attempt.result) ?? undefined : undefined; }
  catch { return undefined; }
}
function attemptReason(attempt: RawAttempt | undefined, result: EngineResult | undefined, signal: boolean) {
  return result?.warnings?.[0] || result?.explanation || (attempt?.status === "PENDING" ? "Waiting for a reconstruction attempt."
    : attempt?.status === "FAILED" ? "Reconstruction failed. No path is shown."
    : attempt?.status === "RECONSTRUCTED" ? "The road match passed the geometry checks."
    : signal ? "GPS signal was lost without an accepted road match." : "No accepted road match between these GPS fixes.");
}

export function vehicleTimeline(fixes: (ReplayFix & {source_window?:string})[], attempts: RawAttempt[], signals: {recorded_at:string; gps_status:string}[]) {
  const points = fixes.slice().sort((a,b) => date(a.time)-date(b.time));
  const signalsOrdered = signals.slice().sort((a,b) => date(a.recorded_at)-date(b.recorded_at));
  const active = new Map<string,RawAttempt>();
  const replaced: ReplacedEstimate[] = [];
  for (const attempt of attempts) {
    const begin = date(attempt.start_at), end = date(attempt.end_at);
    if (attempt.active) active.set(`${begin}|${end}`,attempt);
    if (!attempt.active && attempt.status === "SUPERSEDED") {
      const result = parseResult(attempt);
      const positions = pathOf(result?.positions);
      if (positions) replaced.push({id:attempt.id,start:attempt.start_at,end:attempt.end_at,positions,
        qualityScore:result?.qualityScore,reason:"Replaced after GPS fixes arrived inside this window."});
    }
  }
  const gaps: ReplayGap[] = [];
  let signal = 0, lost = false;
  points.slice(1).forEach((fix,index) => {
    const prev = points[index];
    const begin = date(prev.time), end = date(fix.time);
    if (begin === end) return;
    while (signal < signalsOrdered.length && date(signalsOrdered[signal].recorded_at) <= begin) {
      lost = signalsOrdered[signal++].gps_status === "LOST";
    }
    let missing = lost;
    while (signal < signalsOrdered.length && date(signalsOrdered[signal].recorded_at) < end) {
      lost = signalsOrdered[signal++].gps_status === "LOST";
      missing ||= lost;
    }
    if (prev.source_window !== fix.source_window) {
      gaps.push({start:prev.time,end:fix.time,status:"UNKNOWN",positions:null,reason:"The vehicle’s GPS source changed."});
      lost = false;
      return;
    }
    const attempt = active.get(`${begin}|${end}`);
    if (!missing && end-begin <= 30000 && !attempt) return;
    const result = attempt && parseResult(attempt);
    const path = attempt?.status === "RECONSTRUCTED" ? pathOf(result?.positions) : null;
    gaps.push({start:prev.time,end:fix.time,status:path ? "ESTIMATED" : "UNKNOWN",
      positions:path,reason:attemptReason(attempt,result,missing)});
  });
  return timelineOf(points,gaps,replaced);
}
