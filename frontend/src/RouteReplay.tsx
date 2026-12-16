import { memo, useEffect, useMemo, useRef, useState } from "react";
import { CircleMarker, MapContainer, Polyline, TileLayer, Tooltip, useMap, ZoomControl } from "react-leaflet";
import { useMapColors } from "./Theme";
import { frameAt, gapAt, nextMark, type Coordinate, type ReplayFrame, type Timeline, type ReplacedEstimate } from "./routeReplay";

type LatLng = [number, number];
const lng = (point: Coordinate): LatLng => [point.latitude, point.longitude];
const stamp = (value: number | string) => new Date(value).toLocaleString([], {
  year:"numeric", month:"short", day:"numeric", hour:"2-digit", minute:"2-digit", second:"2-digit",
});
const kinds = {
  CONFIRMED: "Confirmed GPS",
  RECOVERED: "Recovered GPS",
  ESTIMATED: "Estimated road path",
  UNKNOWN: "Unknown",
  BETWEEN: "Between GPS fixes",
};

function GeometryFit({ bounds }: { bounds: LatLng[] }) {
  const map = useMap();
  const fitted = useRef(false);
  useEffect(() => {
    if (!bounds.length || fitted.current) return;
    map.fitBounds(bounds,{padding:[22,22],maxZoom:17,animate:false});
    fitted.current = true;
  }, [map,bounds]);
  return null;
}

function layerData(model: Timeline, planned: LatLng[]) {
  const lines: Record<"CONFIRMED"|"RECOVERED",LatLng[][]> = {CONFIRMED:[],RECOVERED:[]};
  const cut = new Set(model.gaps.map(gap => `${gap.begin}|${gap.finish}`));
  let running: LatLng[] | undefined;
  let previous: keyof typeof lines | undefined;
  for (let index=1;index<model.fixes.length;index++) {
    const a=model.fixes[index-1], b=model.fixes[index];
    if (b.at===a.at || b.at-a.at>30000 || cut.has(`${a.at}|${b.at}`)) {
      running=undefined;
      continue;
    }
    if (!running || previous!==b.kind) {
      running=[lng(a)];
      lines[b.kind].push(running);
    }
    running.push(lng(b));
    previous=b.kind;
  }
  const fixes=model.fixes.map(lng);
  const estimates=model.gaps.flatMap(gap => gap.positions ? [gap.positions.map(lng)] : []);
  return {lines,estimates,bounds:[...planned,...fixes,...estimates.flat()]};
}

const Layers = memo(function Layers({model, planned, shapes}: {model:Timeline; planned:LatLng[]; shapes:ReturnType<typeof layerData>}) {
  const palette=useMapColors();
  const boundaries=[model.fixes[0],model.fixes.at(-1)].filter((point,index,all) => point && all.indexOf(point)===index);
  return <>
    <GeometryFit bounds={shapes.bounds} />
    {planned.length>1 && <Polyline positions={planned} pathOptions={{color:palette.planned,dashArray:"6 7",weight:3}} />}
    <Polyline positions={shapes.lines.CONFIRMED} pathOptions={{color:palette.confirmed,weight:4}} />
    <Polyline positions={shapes.lines.RECOVERED} pathOptions={{color:palette.recovered,weight:4}} />
    <Polyline positions={shapes.estimates} pathOptions={{color:palette.estimated,dashArray:"8 8",weight:4}} />
    {boundaries.map((point,index) => point && <CircleMarker key={index} center={lng(point)} radius={4}
      pathOptions={{color:point.kind==="RECOVERED" ? palette.recovered : palette.confirmed}}>
      <Tooltip>{kinds[point.kind]} · {stamp(point.at)}</Tooltip>
    </CircleMarker>)}
    {model.fixes.filter(point => point.offRoute).slice(0,200).map((point,index) => <CircleMarker key={index}
      center={lng(point)} radius={5} pathOptions={{color:palette.warning,fillOpacity:.6}}><Tooltip>Off route · {stamp(point.at)}</Tooltip></CircleMarker>)}
  </>;
});

function Cursor({frame, archive}: {frame:ReplayFrame; archive?: ReplacedEstimate}) {
  const map=useMap();
  const palette=useMapColors();
  const historical=useMemo(() => archive?.positions.map(lng),[archive]);
  const latitude=frame.point?.latitude, longitude=frame.point?.longitude;
  useEffect(() => {
    if (historical?.length) map.fitBounds(historical,{padding:[25,25],maxZoom:16,animate:false});
  },[map,historical]);
  useEffect(() => {
    if (latitude==null || longitude==null) return;
    if (!map.getBounds().pad(-.12).contains([latitude,longitude])) map.panTo([latitude,longitude],{animate:false});
  },[map,latitude,longitude]);
  const color=frame.status==="ESTIMATED" ? palette.estimated : frame.status==="RECOVERED" ? palette.recovered : palette.confirmed;
  return <>
    {historical && <Polyline positions={historical} pathOptions={{color:palette.sparse,weight:4,dashArray:"2 8"}}>
      <Tooltip>Replaced estimate · not the current route</Tooltip>
    </Polyline>}
    {latitude!=null && longitude!=null && <CircleMarker center={[latitude,longitude]} radius={9}
      pathOptions={{color:palette.outline,fillColor:color,fillOpacity:1,weight:3}}>
      <Tooltip>{kinds[frame.status]}</Tooltip>
    </CircleMarker>}
  </>;
}

const noPlanned: LatLng[]=[];
const speeds=[1,10,60,300];
export function RouteReplay({model, planned=noPlanned}: {model:Timeline; planned?:LatLng[]}) {
  const [cursor,setCursor]=useState(model.start);
  const [playing,setPlaying]=useState(false);
  const [speed,setSpeed]=useState(model.end - model.start < 15 * 60000 ? 10 : 60);
  const [archived,setArchived]=useState<number | null>(null);
  const at=Math.min(model.end,Math.max(model.start,cursor));
  const frame=frameAt(model,at);
  const am=archived===null ? undefined : model.replaced.find(item => item.id===archived);
  const shapes=useMemo(() => layerData(model,planned),[model,planned]);
  const span=model.end-model.start;
  const bands=useMemo(() => {
    const result={UNKNOWN:"",ESTIMATED:""};
    if (span>0) model.gaps.forEach(gap => {
      const start=(gap.begin-model.start)/span*1000;
      const end=(gap.finish-model.start)/span*1000;
      result[gap.status]+=`M${start.toFixed(2)},2H${end.toFixed(2)}`;
    });
    return result;
  }, [model,span]);
  const gap=gapAt(model,at);
  const archives=model.replaced.slice(0,200);

  useEffect(() => {
    if (!playing || span<=0) return;
    let last=performance.now();
    const timer=window.setInterval(() => {
      const now=performance.now();
      const elapsed=Math.round(Math.min(now-last,1000)*speed);
      last=now;
      setCursor(value => Math.min(model.end,Math.max(model.start,value)+elapsed));
    },100);
    return () => window.clearInterval(timer);
  },[playing,span,speed,model.start,model.end]);
  useEffect(() => { if (playing && at>=model.end) setPlaying(false); },[playing,at,model.end]);

  function seek(value:number) {
    setPlaying(false);
    setCursor(value);
  }

  return <section className="route-replay" aria-label="Route replay">
    <h3>Route replay</h3>
    {shapes.bounds.length>0 && <div className="replay-map">
      <MapContainer center={shapes.bounds[0]} zoom={14} scrollWheelZoom={false} zoomControl={false} preferCanvas>
        <TileLayer attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors' url="https://tile.openstreetmap.org/{z}/{x}/{y}.png" />
        <ZoomControl position="bottomright" />
        <Layers model={model} planned={planned} shapes={shapes} />
        <Cursor frame={frame} archive={am} />
      </MapContainer>
    </div>}
    {!model.marks.length ? <p>No GPS timeline is available in this window.</p> : <>
      <div className="replay-toolbar">
        <button type="button" className="primary" disabled={!span} onClick={() => {
          if (playing) setPlaying(false);
          else {
            if (at>=model.end) setCursor(model.start);
            setPlaying(true);
          }
        }}>{playing ? "Pause replay" : "Play replay"}</button>
        <button type="button" className="secondary" disabled={at<=model.start} onClick={() => seek(nextMark(model,at,-1))}>Previous event</button>
        <button type="button" className="secondary" disabled={at>=model.end} onClick={() => seek(nextMark(model,at,1))}>Next event</button>
        <label>Playback speed<select aria-label="Playback speed" value={speed} onChange={event => setSpeed(Number(event.target.value))}>
          {speeds.map(value => <option key={value} value={value}>{value}×</option>)}
        </select></label>
      </div>
      {span>0 && <div className="replay-track">
        <input aria-label="Route playback time" aria-valuetext={stamp(at)} type="range" min={0} max={span}
          value={at-model.start} step={1} onChange={event => seek(model.start+Number(event.target.value))}
          onKeyDown={event => {
            if (!["ArrowLeft","ArrowRight","ArrowUp","ArrowDown"].includes(event.key)) return;
            event.preventDefault();
            seek(nextMark(model,at,event.key==="ArrowLeft" || event.key==="ArrowDown" ? -1 : 1));
          }} />
        <svg viewBox="0 0 1000 4" preserveAspectRatio="none" aria-hidden="true">
          <path className="replay-unknown-band" d={bands.UNKNOWN}/><path className="replay-estimated-band" d={bands.ESTIMATED}/>
        </svg>
        <div className="replay-dates"><span>{stamp(model.start)}</span><span>{stamp(model.end)}</span></div>
      </div>}
      <div className="replay-reading" aria-label="Current replay observation">
        <time dateTime={new Date(at).toISOString()}>{stamp(at)}</time>
        <strong className={`status ${frame.status.toLowerCase()}`}>{kinds[frame.status]}</strong>
        <p>{frame.reason}</p>
        {gap && (frame.status==="UNKNOWN" || frame.status==="ESTIMATED") && <small>{stamp(gap.begin)} to {stamp(gap.finish)}</small>}
      </div>
      <div className="legend" aria-label="Replay legend">
        <span className="status confirmed">Confirmed GPS</span><span className="status recovered">Recovered GPS</span>
        <span className="status estimated">Estimated road path</span><span className="status unknown">Unknown</span>
        {planned.length>1 && <span className="status">Planned line</span>}
      </div>
    </>}
    {archives.length>0 && <details className="replay-archive">
      <summary>Replaced estimates ({archives.length})</summary>
      <p>These paths were superseded by GPS evidence. They are never used as the current route.</p>
      <label>Historical estimate<select aria-label="Historical estimate" value={archived ?? ""} onChange={event => {
        const item=model.replaced.find(entry => entry.id===Number(event.target.value));
        setArchived(item?.id ?? null);
        if (item) seek(Math.min(model.end,Math.max(model.start,Math.floor((Date.parse(item.start)+Date.parse(item.end))/2))));
      }}>
        <option value="">Hide historical overlay</option>
        {archives.map(item => <option value={item.id} key={item.id}>{stamp(item.start)} to {stamp(item.end)} · #{item.id}</option>)}
      </select></label>
      {am && <p className="status unknown">{am.reason} Historical dotted line only.
        {am.qualityScore!=null && ` Original heuristic score: ${Math.round(am.qualityScore*100)}%.`}</p>}
    </details>}
  </section>;
}
