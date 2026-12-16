export type Coordinate = { latitude: number; longitude: number };
export type ReplayFix = Coordinate & { time: string; provenance: string; offRoute?: boolean };
export type ReplayGap = { start: string; end: string; status: "UNKNOWN" | "ESTIMATED"; positions: Coordinate[] | null; reason: string };
export type ReplacedEstimate = { id: number; start: string; end: string; positions: Coordinate[]; reason: string; qualityScore?: number | null };
export type RawAttempt = { id: number; start_at: string; end_at: string; status: string; active: boolean; result: string | null };
export type FixKind = "CONFIRMED" | "RECOVERED";
export type HistorySource = {source_window?: string; simulated?: boolean; simulation_trace?: string | null};
type HistoryFix = ReplayFix & HistorySource & {road?: Coordinate[]};
type Fix = HistoryFix & { at: number; kind: FixKind; roadDistances?: number[] };
type Interval = ReplayGap & { begin: number; finish: number; distances: number[] };
export type ReplayFrame = {
  status: FixKind | "ESTIMATED" | "UNKNOWN" | "BETWEEN" | "SIMULATED";
  point?: Coordinate;
  lastFix?: {point: Coordinate; at: number};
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

export function timelineOf(fixes: HistoryFix[], gaps: ReplayGap[], replaced: ReplacedEstimate[] = []): Timeline {
  const points = fixes.filter(p => readCoordinate(p) && Number.isFinite(date(p.time)))
    .map(p => ({...p, at: date(p.time), kind: fixKind(p.provenance), roadDistances: p.road ? distances(p.road) : undefined}))
    .sort((a,b) => a.at - b.at);
  const uncovered: ReplayGap[] = [];
  if (points.some(point => point.simulated)) {
    const cuts = new Set(gaps.map(gap => `${date(gap.start)}|${date(gap.end)}`));
    for (let i=1;i<points.length;i++) {
      const a=points[i-1], b=points[i];
      if ((!a.simulated && !b.simulated) || a.at===b.at || b.road || cuts.has(`${a.at}|${b.at}`)) continue;
      b.road = simulationRoad(a,b,simulationTrace(a.simulation_trace),simulationTrace(b.simulation_trace));
      if (b.road) b.roadDistances = distances(b.road);
      else uncovered.push({start:a.time,end:b.time,status:"UNKNOWN",positions:null,
        reason:"No continuous road geometry is recorded for these simulation samples."});
    }
  }
  const intervals = [...gaps,...uncovered].flatMap(gap => {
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

function pointAlong(path: Coordinate[], cumulative: number[], progress: number): Coordinate {
  const target = cumulative.at(-1)! * progress;
  const i = Math.min(path.length - 1, upper(cumulative, target, d => d));
  const previous = Math.max(0, i - 1);
  const a = path[previous], b = path[i];
  const fraction = (target - cumulative[previous]) / (cumulative[i] - cumulative[previous] || 1);
  const lonDelta = ((b.longitude - a.longitude + 540) % 360) - 180;
  return {latitude:a.latitude + fraction * (b.latitude-a.latitude),
    longitude:((a.longitude + fraction * lonDelta + 540) % 360) - 180};
}

export function frameAt(model: Timeline, at: number): ReplayFrame {
  const index = upper(model.fixes, at, fix => fix.at);
  const fix = model.fixes[index - 1];
  if (fix?.at === at) return {
    status:fix.simulated ? "SIMULATED" : fix.kind, point:fix, reason:fix.simulated
      ? (fix.kind === "RECOVERED" ? "A simulated GPS sample delivered after reconnecting." : "A recorded simulated GPS sample.")
      : fix.kind === "RECOVERED" ? "A real GPS fix delivered after reconnecting." : "A real GPS observation at this time.",
  };
  const gap = gapAt(model,at);
  if (gap?.positions && gap.status === "ESTIMATED") return {
    status:"ESTIMATED", reason:gap.reason,
    point:pointAlong(gap.positions,gap.distances,(at-gap.begin)/(gap.finish-gap.begin)),
  };
  const lastFix = fix && {point:fix, at:fix.at};
  if (gap) return {status:"UNKNOWN",reason:gap.reason,lastFix};
  const next = model.fixes[index];
  if (fix && next?.road && next.roadDistances) return {
    status:"SIMULATED", reason:"Interpolated along the recorded simulation road geometry.",
    point:pointAlong(next.road,next.roadDistances,(at-fix.at)/(next.at-fix.at)),
  };
  if (fix && next && next.at - fix.at <= 30000) return {
    status:"BETWEEN",reason:"No GPS fix at this instant.",lastFix,
  };
  return {status:"UNKNOWN",reason:"No reliable position is available at this time.",lastFix};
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

function simulationTrace(value: string | null | undefined) {
  if (!value || value.length > 8192) return null;
  try {
    const trace = JSON.parse(value);
    if (!trace || typeof trace.run !== "string" || !/^[a-f0-9]{32}$/.test(trace.run) ||
        !Number.isSafeInteger(trace.step) || trace.step < 1 ||
        !Array.isArray(trace.via) || trace.via.length > 150) return null;
    const via = trace.via.map((entry: unknown) => Array.isArray(entry) && entry.length === 2
      ? {latitude:entry[0],longitude:entry[1]} : null);
    if (!via.every(readCoordinate)) return null;
    return {run:trace.run as string, step:trace.step as number, via:via as Coordinate[]};
  } catch { return null; }
}

function simulationRoad(a: HistoryFix, b: HistoryFix,
    before: ReturnType<typeof simulationTrace>, after: ReturnType<typeof simulationTrace>) {
  if (!a.simulated || !b.simulated || a.source_window !== b.source_window ||
      !before || !after || before.run !== after.run || before.step + 1 !== after.step) return undefined;
  return [a,...after.via,b].map(({latitude,longitude}) => ({latitude,longitude}));
}

export function vehicleTimeline(fixes: HistoryFix[], attempts: RawAttempt[], signals: {recorded_at:string; gps_status:string}[]) {
  const points = fixes.map(fix => ({...fix,road:undefined as Coordinate[] | undefined,
    simulated:fix.simulated || /^sim-[0-9]{3}:/.test(fix.source_window ?? "")}))
    .sort((a,b) => date(a.time)-date(b.time));
  const traces = points.map(point => point.simulated ? simulationTrace(point.simulation_trace) : null);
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
    if (!missing && (prev.simulated || fix.simulated)) {
      fix.road = simulationRoad(prev,fix,traces[index],traces[index+1]);
      if (fix.road) return;
    }
    if (!missing && end-begin <= 30000 && !attempt) {
      if (!prev.simulated && !fix.simulated) return;
      gaps.push({start:prev.time,end:fix.time,status:"UNKNOWN",positions:null,
        reason:"No continuous road geometry is recorded for these simulation samples."});
      return;
    }
    const result = attempt && parseResult(attempt);
    const path = attempt?.status === "RECONSTRUCTED" ? pathOf(result?.positions) : null;
    gaps.push({start:prev.time,end:fix.time,status:path ? "ESTIMATED" : "UNKNOWN",
      positions:path,reason:attemptReason(attempt,result,missing)});
  });
  return timelineOf(points,gaps,replaced);
}
