"""Refresh the bundled central Dublin OpenStreetMap snapshot."""
import gzip
import urllib.request
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

LONGITUDES = (-6.273, -6.265, -6.257, -6.249, -6.241)
LATITUDES = (53.339, 53.3495, 53.36)


def fetch(bounds):
    bbox = ",".join(map(str, bounds))
    request = urllib.request.Request(f"https://api.openstreetmap.org/api/0.6/map?bbox={bbox}",
                                     headers={"User-Agent": "FleetTrack-Dublin-MVP/0.1"})
    with urllib.request.urlopen(request, timeout=90) as response:
        return ET.fromstring(response.read())


def main():
    tiles = [(west, south, east, north) for west, east in zip(LONGITUDES, LONGITUDES[1:])
             for south, north in zip(LATITUDES, LATITUDES[1:])]
    merged = {}
    with ThreadPoolExecutor(max_workers=2) as pool:
        for result in pool.map(fetch, tiles):
            for entry in result:
                if "id" in entry.attrib and entry.tag in {"node", "way", "relation"}:
                    merged[entry.tag, int(entry.attrib["id"])] = entry
    root = ET.Element("osm", {"version": "0.6", "generator": "FleetTrack"})
    root.extend(merged[key] for key in sorted(merged))
    path = Path(__file__).with_name("dublin.osm.gz")
    path.write_bytes(gzip.compress(ET.tostring(root, encoding="utf-8", xml_declaration=True), mtime=0))
    print(f"{len(merged)} OSM elements, {path.stat().st_size} compressed bytes")


if __name__ == "__main__":
    main()
