import unittest

from app import parse_map, Gap, match, road_graph, route


class RoadProfileTest(unittest.TestCase):
    def test_graph_filters_access_direction_and_restricted_turn_approaches(self):
        source = b"""<osm>
          <node id="1" lat="53.349" lon="-6.260"/><node id="2" lat="53.349" lon="-6.259"/>
          <node id="3" lat="53.349" lon="-6.258"/><node id="4" lat="53.349" lon="-6.257"/>
          <node id="5" lat="53.349" lon="-6.256"/><node id="6" lat="53.349" lon="-6.255"/>
          <way id="10"><nd ref="1"/><nd ref="2"/><tag k="highway" v="residential"/><tag k="oneway" v="yes"/></way>
          <way id="11"><nd ref="2"/><nd ref="3"/><tag k="highway" v="service"/><tag k="hgv" v="no"/></way>
          <way id="12"><nd ref="3"/><nd ref="4"/><tag k="highway" v="footway"/></way>
          <way id="13"><nd ref="4"/><nd ref="5"/><tag k="highway" v="residential"/></way>
          <way id="14"><nd ref="5"/><nd ref="6"/><tag k="highway" v="residential"/><tag k="maxheight" v="3.1"/></way>
          <relation id="50"><member type="way" ref="13" role="from"/><tag k="type" v="restriction"/>
            <tag k="restriction" v="no_right_turn"/></relation>
        </osm>"""
        car = parse_map(source, "CAR")
        truck = parse_map(source, "TRUCK")
        self.assertEqual(car[1][1], [2])
        self.assertEqual(car[2][1], [3])
        self.assertEqual(truck[2][1], [])
        self.assertNotIn(4, car)
        self.assertNotIn(5, car)
        self.assertNotIn(6, truck)

    def test_demo_rejects_barriers_service_lanes_and_areas(self):
        source = b"""<osm>
          <node id="1" lat="53.349" lon="-6.260"/><node id="2" lat="53.349" lon="-6.259"/>
          <node id="3" lat="53.349" lon="-6.258"><tag k="barrier" v="bollard"/></node>
          <node id="4" lat="53.349" lon="-6.257"/>
          <way id="1"><nd ref="1"/><nd ref="2"/><nd ref="3"/><tag k="highway" v="residential"/></way>
          <way id="2"><nd ref="1"/><nd ref="3"/><tag k="highway" v="service"/></way>
          <way id="3"><nd ref="1"/><nd ref="4"/><nd ref="1"/><tag k="highway" v="residential"/><tag k="area" v="yes"/></way>
        </osm>"""
        demo = parse_map(source, public_demo=True)
        self.assertEqual(demo[1][1], [2])
        self.assertEqual(demo[2][1], [1])
        self.assertNotIn(3, demo)
        self.assertNotIn(4, demo)

    def test_demo_seeds_follow_only_directed_edges_in_dublin_snapshot(self):
        graph = road_graph(public_demo=True)
        edges = {(point,graph[neighbor][0]) for point,neighbors in graph.values() for neighbor in neighbors}
        for seed in range(1,101):
            with self.subTest(seed=seed):
                path = route(seed)
                self.assertTrue(all((a,b) in edges for a,b in zip(path,path[1:])))

    def test_no_route_is_invented_outside_graph(self):
        gap = Gap(gapId="test", vehicleId="truck", durationSeconds=120, vehicleProfile="TRUCK",
                  startPosition={"latitude": 51.500, "longitude": -0.10},
                  endPosition={"latitude": 51.501, "longitude": -0.11})
        result, explanation = match(gap, {1: ((53.349, -6.260), [])})
        self.assertIsNone(result)
        self.assertEqual(explanation, "Outside road coverage")


if __name__ == "__main__":
    unittest.main()
