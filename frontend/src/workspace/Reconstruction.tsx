import { Bar, BarChart, CartesianGrid, Cell, ResponsiveContainer, Tooltip as ChartTooltip, XAxis, YAxis } from "recharts";
import { displayStatus, resultOf, Status, time } from "./presentation";
import type { Attempt } from "./types";

export function AttemptList({attempts}: {attempts: Attempt[]}) {
  return <div className="attempts">{attempts.map(item => {
    const result = resultOf(item);
    return <div className="attempt" key={item.id}>
      <strong>{time(item.start_at)} – {time(item.end_at)}</strong><Status value={item.status} />
      <span>{result?.qualityScore == null ? "—" : `Score ${result.qualityScore.toFixed(2)}`}</span>
      <span>{result?.processingTimeMs == null ? "" : `${result.processingTimeMs} ms`}</span>
    </div>;
  })}</div>;
}

const outcomeColors = ["var(--online)", "var(--warn)", "var(--danger)", "var(--muted)"];

export function Reconstruction({attempts, loaded}: {attempts: Attempt[]; loaded: boolean}) {
  const counts = ["RECONSTRUCTED","UNKNOWN","FAILED","SUPERSEDED"].map(status => ({status: displayStatus(status), count: attempts.filter(item => item.status === status).length}));
  return <section className="panel">
    <div className="panel-head"><h2>Reconstruction outcomes</h2><span>{attempts.length} recent attempts</span></div>
    <div className="chart"><ResponsiveContainer width="100%" height={240}><BarChart data={counts}>
      <defs>{outcomeColors.map((color, index) => <pattern key={color} id={`outcome-${index}`}
        width="5" height="5" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
        <rect width="5" height="5" fill={color} fillOpacity=".15" />
        <path d="M0 0v5" stroke={color} strokeWidth="2" />
      </pattern>)}</defs>
      <CartesianGrid stroke="var(--border)" strokeDasharray="3 3" vertical={false} />
      <XAxis dataKey="status" tick={{fill:"var(--muted)",fontSize:12}} stroke="var(--border)" />
      <YAxis allowDecimals={false} tick={{fill:"var(--muted)",fontSize:12}} stroke="var(--border)" />
      <ChartTooltip cursor={{fill:"var(--hover)"}} contentStyle={{background:"var(--surface)", borderColor:"var(--border)",
        borderRadius:6, color:"var(--text)"}} itemStyle={{color:"var(--muted)"}} />
      <Bar dataKey="count" name="Attempts" maxBarSize={62} isAnimationActive={false}>
        {counts.map((entry, index) => <Cell key={entry.status} fill={`url(#outcome-${index})`} stroke={outcomeColors[index]} />)}
      </Bar>
    </BarChart></ResponsiveContainer></div>
    <ul className="outcome-legend" aria-label="Reconstruction totals">{counts.map(item =>
      <li key={item.status}><span>{item.status}</span><strong>{loaded ? item.count : "—"}</strong></li>)}</ul>
    <AttemptList attempts={attempts} />
  </section>;
}
