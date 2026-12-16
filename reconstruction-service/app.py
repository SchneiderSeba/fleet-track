import gzip
import heapq
import math
import os
import random
import time
import urllib.request
import xml.etree.ElementTree as ET
from functools import lru_cache
from pathlib import Path
from typing import Literal

from fastapi import FastAPI, HTTPException, Query
from leuvenmapmatching.map.inmem import InMemMap
from leuvenmapmatching.matcher.distance import DistanceMatcher
from pydantic import BaseModel, Field

app = FastAPI(title="FleetTrack reconstruction")
BOUNDS = (-6.273, 53.339, -6.241, 53.36)
DRIVABLE = {
    "motorway", "trunk", "primary", "secondary", "tertiary",
    "unclassified", "residential", "living_street", "service",
}


def distance(a, b):
    dy = (b[0] - a[0]) * 111_195
    dx = (b[1] - a[1]) * 111_195 * math.cos(math.radians((a[0] + b[0]) / 2))
    return math.hypot(dx, dy)


def parse_map(data, profile="CAR", public_demo=False):
    root = ET.fromstring(data)
    points = {int(n.attrib["id"]): (float(n.attrib["lat"]), float(n.attrib["lon"]))
              for n in root.findall("node")}
    demo_barriers = {
        int(node.attrib["id"]) for node in root.findall("node")
        if any(tag.get("k") == "barrier" and tag.get("v") not in {"no", "entrance"}
               for tag in node.findall("tag"))
    } if public_demo else set()
    graph = {}
    vehicle_tag = "hgv" if profile == "TRUCK" else "motorcar"
    restricted = set()
    for relation in root.findall("relation"):
        tags = {t.attrib["k"]: t.attrib["v"] for t in relation.findall("tag")}
        if tags.get("type") != "restriction":
            continue
        applicable = any(key in tags for key in ("restriction", "restriction:motor_vehicle",
                         "restriction:" + vehicle_tag, "restriction:conditional",
                         "restriction:" + vehicle_tag + ":conditional"))
        exceptions = tags.get("except", "").replace(" ", "").split(";")
        if applicable and not {vehicle_tag, "motor_vehicle", "vehicle"}.intersection(exceptions):
            # The matcher graph has no incoming-edge state. Exclude the approach conservatively.
            restricted.update(member.attrib["ref"] for member in relation.findall("member")
                              if member.get("type") == "way" and member.get("role") == "from")
    for way in root.findall("way"):
        if way.get("id") in restricted:
            continue
        tags = {t.attrib["k"]: t.attrib["v"] for t in way.findall("tag")}
        road = tags.get("highway", "")
        access_keys = (vehicle_tag, "motor_vehicle", "vehicle", "access")
        access = next((tags[key] for key in access_keys if key in tags), "yes")
        if road.removesuffix("_link") not in DRIVABLE or access not in {"yes", "designated", "permissive"}:
            continue
        if tags.get("area") == "yes" or (public_demo and road == "service"):
            continue
        if any(key + ":conditional" in tags for key in access_keys):
            continue
        if any(key.startswith(("maxheight", "maxwidth", "maxlength", "maxweight", "maxaxleload")) for key in tags):
            continue
        if profile == "TRUCK" and (road == "living_street" or tags.get("service") == "driveway"):
            continue
        directional = ("oneway:" + vehicle_tag, "oneway:motor_vehicle", "oneway")
        if any(key + ":conditional" in tags for key in directional) or any(
            direction in tags for key in access_keys for direction in (key + ":forward", key + ":backward")
        ):
            continue
        implicit = "yes" if tags.get("junction") == "roundabout" or road == "motorway" else ""
        one_way = next((tags[key] for key in directional if key in tags), implicit)
        if one_way not in {"", "yes", "1", "true", "-1", "no", "0", "false"}:
            continue
        nodes = [int(n.attrib["ref"]) for n in way.findall("nd")]
        for a, b in zip(nodes, nodes[1:]):
            if a not in points or b not in points or a == b or a in demo_barriers or b in demo_barriers:
                continue
            left = graph.setdefault(a, (points[a], set()))[1]
            right = graph.setdefault(b, (points[b], set()))[1]
            if one_way != "-1":
                left.add(b)
            if one_way not in {"yes", "1", "true", "-1"}:
                right.add(a)
    if not graph:
        raise ValueError("No drivable roads in OSM extract")
    return {node: (point, sorted(edges)) for node, (point, edges) in graph.items()}


@lru_cache(maxsize=4)
def road_graph(profile="CAR", public_demo=False):
    path = Path(os.getenv("MAP_CACHE", "dublin.osm"))
    if path.exists():
        return parse_map(path.read_bytes(), profile, public_demo)
    snapshot = Path(__file__).with_name("dublin.osm.gz")
    if snapshot.exists() and not os.getenv("OSM_EXTRACT_URL"):
        return parse_map(gzip.decompress(snapshot.read_bytes()), profile, public_demo)
    url = os.getenv("OSM_EXTRACT_URL", "https://api.openstreetmap.org/api/0.6/map?bbox=" +
                    ",".join(map(str, BOUNDS)))
    request = urllib.request.Request(url, headers={"User-Agent": "FleetTrack-Dublin-MVP/0.1"})
    with urllib.request.urlopen(request, timeout=25) as response:
        data = response.read(25_000_001)
    if len(data) > 25_000_000:
        raise ValueError("OSM extract exceeds configured limit")
    graph = parse_map(data, profile, public_demo)
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_bytes(data)
    temporary.replace(path)
    return graph


class Observation(BaseModel):
    latitude: float = Field(ge=-90, le=90)
    longitude: float = Field(ge=-180, le=180)
    speedKmh: float | None = Field(default=None, ge=0)
    heading: float | None = Field(default=None, ge=0, le=360)

    def point(self):
        return self.latitude, self.longitude


class Gap(BaseModel):
    gapId: str
    vehicleId: str
    durationSeconds: float = Field(gt=0)
    startPosition: Observation
    endPosition: Observation
    before: list[Observation] = Field(default_factory=list, max_length=4)
    after: list[Observation] = Field(default_factory=list, max_length=4)
    odometerMeters: float | None = Field(default=None, ge=0)
    vehicleProfile: Literal["CAR", "VAN", "TRUCK"] | None = None


def bounded_path(graph, start, end, limit, excluded):
    """Shortest directed route within a distance budget, omitting one directed edge."""
    remaining = [(0.0, start)]
    best = {start: 0.0}
    previous = {}
    while remaining:
        length, node = heapq.heappop(remaining)
        if length != best[node]:
            continue
        if node == end:
            path = [end]
            while path[-1] != start:
                path.append(previous[path[-1]])
            return path[::-1]
        point, neighbors = graph[node]
        for next_node in neighbors:
            if (node, next_node) == excluded:
                continue
            candidate = length + distance(point, graph[next_node][0])
            if candidate <= limit and candidate < best.get(next_node, math.inf):
                best[next_node] = candidate
                previous[next_node] = node
                heapq.heappush(remaining, (candidate, next_node))
    return []


def competing_route(graph, nodes, length, duration):
    """Find a materially different, comparably plausible path between the same anchors.

    Probe five edges spaced by road distance. Not finding a competitor is not proof
    of uniqueness; the checks intentionally test only the same snapped endpoints.
    """
    edges = [(a, b, distance(graph[a][0], graph[b][0])) for a, b in zip(nodes, nodes[1:]) if a != b]
    current = {(a, b) for a, b, _ in edges}
    probes = set()
    cumulative = 0.0
    for a, b, meters in edges:
        if any(cumulative <= length * part <= cumulative + meters for part in (.1, .3, .5, .7, .9)):
            probes.add((a, b))
        cumulative += meters
    limit = min(duration * 34, length * 1.2 + 15)
    for edge in sorted(probes):
        candidate = bounded_path(graph, nodes[0], nodes[-1], limit, edge)
        different = sum(distance(graph[a][0], graph[b][0]) for a, b in zip(candidate, candidate[1:])
                        if (a, b) not in current)
        if different >= max(35, length * .18):
            return True
    return False


def match(gap, graph):
    a, b = gap.startPosition.point(), gap.endPosition.point()
    if gap.durationSeconds > 900 or distance(a, b) > gap.durationSeconds * 34:
        return None, "Insufficient time or excessively long gap"
    if distance(a, b) < 12:
        return None, "Insufficient displacement to infer a route"
    view = {node: (point, edges) for node, (point, edges) in graph.items()
            if min(a[0], b[0]) - .006 <= point[0] <= max(a[0], b[0]) + .006
            and min(a[1], b[1]) - .009 <= point[1] <= max(a[1], b[1]) + .009}
    view = {node: (point, [dest for dest in edges if dest in view])
            for node, (point, edges) in view.items()}
    if not view:
        return None, "Outside road coverage"
    roadmap = InMemMap("Dublin", graph=view, use_latlon=True)
    observations = [p.point() for p in gap.before] + [a, b] + [p.point() for p in gap.after]
    matcher = DistanceMatcher(roadmap, max_dist=55, max_dist_init=35,
                              obs_noise=14, obs_noise_ne=80, max_lattice_width=8,
                              min_prob_norm=.001, non_emitting_states=True)
    states, last = matcher.match(observations)
    if not states or last < len(observations) - 1:
        return None, "No complete map match"
    nodes = matcher.path_pred_onlynodes
    if any(right not in graph[left][1] for left, right in zip(nodes, nodes[1:]) if left != right):
        return None, "Road path violates the vehicle graph"
    path = [graph[node][0] for node in nodes]
    if len(path) < 2:
        return None, "No continuous road geometry"
    # Trim contextual observations to the matched vertices nearest the gap anchors.
    start = min(range(len(path)), key=lambda index: distance(path[index], a))
    end = min(range(start, len(path)), key=lambda index: distance(path[index], b))
    path = path[start:end + 1]
    nodes = nodes[start:end + 1]
    length = sum(distance(left, right) for left, right in zip(path, path[1:]))
    anchor_error = distance(path[0], a) + distance(path[-1], b)
    speeds = [p.speedKmh for p in (gap.startPosition, gap.endPosition) if p.speedKmh is not None]
    expected = gap.odometerMeters or (sum(speeds) / len(speeds) * gap.durationSeconds / 3.6 if speeds else length)
    if length <= 0 or length > gap.durationSeconds * 34 or anchor_error > 90:
        return None, "Road geometry failed the distance or anchor checks"
    quality = max(0.0, 1 - anchor_error / 150 - 0.35 * min(1, abs(length - expected) / max(length, expected, 1)))
    if quality < .45:
        return None, "Weak geometric evidence"
    if competing_route(view, nodes, length, gap.durationSeconds):
        return None, "Ambiguous road paths: multiple plausible routes connect the GPS anchors"
    return (path, length, quality), None


@app.get("/health")
def health():
    return {"status": "UP"}


@app.post("/api/v1/reconstruct")
def reconstruct(gap: Gap):
    started = time.monotonic()
    try:
        result, reason = match(gap, road_graph(gap.vehicleProfile or "CAR"))
    except (OSError, ValueError, ET.ParseError) as error:
        raise HTTPException(503, "Dublin road graph unavailable") from error
    elapsed = round((time.monotonic() - started) * 1000)
    path, length, score = result or ([], None, None)
    return {"gapId": gap.gapId, "status": "RECONSTRUCTED" if result else "UNKNOWN",
            "algorithm": "HMM", "qualityScore": score, "estimatedDistanceMeters": length,
            "processingTimeMs": elapsed, "positions": [{"latitude": p[0], "longitude": p[1]} for p in path],
            "vehicleProfile": gap.vehicleProfile, "alternativeRoutes": [], "warnings": [reason] if reason else [],
            "explanation": reason or "The road match passed the vehicle profile and geometry checks; no comparable route was found in the alternatives tested."}


@app.get("/demo/route")
def route(seed: int = Query(1, ge=1, le=100)):
    try:
        graph = road_graph(public_demo=True)
    except (OSError, ValueError, ET.ParseError) as error:
        raise HTTPException(503, "Dublin road graph unavailable") from error
    rng = random.Random(seed)
    candidates = sorted(node for node, (point, roads) in graph.items()
                        if roads and distance(point, (53.3498, -6.2603)) < 1000)
    rng.shuffle(candidates)
    for current in candidates[:50]:
        path = [graph[current][0]]
        visited = {current}
        for _ in range(150):
            options = [node for node in graph[current][1] if node not in visited]
            if not options:
                break
            current = rng.choice(options)
            visited.add(current)
            path.append(graph[current][0])
        if sum(distance(a, b) for a, b in zip(path, path[1:])) > 600:
            return path
    raise HTTPException(503, "No connected route in the extract")


if __name__ == "__main__":
    import socket
    import uvicorn

    port = int(os.getenv("PORT", "8000"))
    if os.getenv("BIND_HOST") == "::":
        with socket.create_server(("::", port), family=socket.AF_INET6, dualstack_ipv6=True) as listener:
            uvicorn.Server(uvicorn.Config(app, host="::", port=port)).run(sockets=[listener])
    else:
        uvicorn.run(app, host="0.0.0.0", port=port)
