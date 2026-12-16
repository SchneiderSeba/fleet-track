"""Repeatable reconstruction evaluation; hidden paths never enter the matcher request."""
import gzip
import json
from pathlib import Path
from statistics import mean
from unittest.mock import patch

from app import Gap, distance, parse_map, reconstruct, route


def length(path):
    return sum(distance(a, b) for a, b in zip(path, path[1:]))


def directed_edges(path):
    return {(a, b): distance(a, b) for a, b in zip(path, path[1:]) if a != b}


def road_overlap(predicted, truth):
    """Metre-weighted Jaccard score over directed road edges, not point proximity."""
    a, b = directed_edges(predicted), directed_edges(truth)
    shared = sum(a[edge] for edge in a.keys() & b.keys())
    union = sum((a | b).values())
    return shared / union if union else None


def request(gap_id, truth, seconds):
    def observation(pair):
        return {"latitude": pair[0], "longitude": pair[1]}
    return Gap(gapId=gap_id, vehicleId="synthetic", durationSeconds=seconds, vehicleProfile="CAR",
               startPosition=observation(truth[0]), endPosition=observation(truth[-1]))


def graph_from(paths):
    graph = {}
    for path in paths:
        for i, point in enumerate(path):
            node, coords = point
            graph.setdefault(node, (coords, []))
            if i + 1 < len(path) and path[i + 1][0] not in graph[node][1]:
                graph[node][1].append(path[i + 1][0])
    return graph


def collect_cases():
    # A straight one-way road and a diamond with two equally plausible branches.
    line = [(n, (53.3498, -6.262 + n * .00035)) for n in range(7)]
    bridge = [(n, (53.3498 + (.00024 if 1 < n < 5 else 0), x)) for n, (_, x) in line]
    alternate = [(n + 10 if 1 < n < 5 else n, (53.3498 - (.00024 if 1 < n < 5 else 0), x))
                 for n, (_, x) in line]
    yield "single-road", graph_from([line]), [p for _, p in line], 40, "RECONSTRUCTED"
    yield "ambiguous-diamond", graph_from([bridge, alternate]), [p for _, p in bridge], 40, "UNKNOWN"
    yield "long-gap", graph_from([line]), [p for _, p in line], 901, "UNKNOWN"
    yield "outside-coverage", graph_from([line]), [(51.5, -.11), (51.5, -.109)], 40, "UNKNOWN"
    graph = parse_map(gzip.decompress(Path(__file__).with_name("dublin.osm.gz").read_bytes()))
    for seed in range(1, 13):
        with patch("app.road_graph", return_value=graph):
            known = route(seed)
        start = min(seed, max(0, len(known) - 4))
        end = next((i for i in range(start + 2, len(known)) if length(known[start:i + 1]) >= 100), len(known) - 1)
        truth = known[start:end + 1]
        yield f"dublin-{seed:02}", graph, truth, max(30, length(truth) / 8), None


def evaluation():
    results = []
    for case, graph, truth, seconds, expected in collect_cases():
        with patch("app.road_graph", return_value=graph):
            actual = reconstruct(request(case, truth, seconds))
        status = actual["status"]
        predicted = [(point["latitude"], point["longitude"]) for point in actual["positions"]]
        assert expected is None or status == expected, (case, status, actual["warnings"])
        assert status != "UNKNOWN" or not predicted, case
        if case == "ambiguous-diamond":
            assert "Ambiguous" in actual["explanation"], actual
        reference = length(truth)
        estimated = length(predicted) if predicted else None
        overlap = road_overlap(predicted, truth) if predicted else None
        results.append({
            "case": case, "status": status, "referenceDistanceM": round(reference, 2),
            "absoluteDistanceErrorM": round(abs(estimated - reference), 2) if estimated is not None else None,
            "directedRoadOverlapPct": round(overlap * 100, 2) if overlap is not None else None,
            "explanation": actual["explanation"],
        })
    # Report controlled fixtures separately from the Dublin lanes, and never count
    # abstentions as zero error or zero overlap.
    summary = {}
    for name, group in (("controlled",results[:4]),("dublin",results[4:])):
        matched = [r for r in group if r["status"] == "RECONSTRUCTED"]
        errors = [r["absoluteDistanceErrorM"] for r in matched]
        overlap = [r["directedRoadOverlapPct"] for r in matched]
        summary[name] = {
            "cases": len(group), "reconstructed": len(matched),
            "abstentionRatePct": round((1 - len(matched) / len(group)) * 100, 2),
            "meanAbsoluteDistanceErrorM": round(mean(errors), 2) if errors else None,
            "meanDirectedRoadOverlapPct": round(mean(overlap), 2) if overlap else None,
        }
    return {"summary": summary, "cases": results}


if __name__ == "__main__":
    print(json.dumps(evaluation(), indent=2))
