# Dublin road network

`dublin.osm.gz` contains an OpenStreetMap snapshot for central Dublin. The acquisition bounds are −6.273 to −6.241 longitude and 53.339 to 53.360 latitude. Build the image with the snapshot for reproducible local and Railway runs.

OpenStreetMap data © OpenStreetMap contributors, available under ODbL 1.0. [Attribution and license](https://www.openstreetmap.org/copyright)

Run `python reconstruction-service/refresh_map.py` from the repository root to refresh the snapshot. It queries adjacent tiles because the map API limits the number of nodes per response. Verify route generation and reconstruction after changing the snapshot.
