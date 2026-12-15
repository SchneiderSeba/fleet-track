import unittest

from app import parse_map, Gap, match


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

    def test_no_route_is_invented_outside_graph(self):
        gap = Gap(gapId="test", vehicleId="truck", durationSeconds=120, vehicleProfile="TRUCK",
                  startPosition={"latitude": 51.500, "longitude": -0.10},
                  endPosition={"latitude": 51.501, "longitude": -0.11})
        result, explanation = match(gap, {1: ((53.349, -6.260), [])})
        self.assertIsNone(result)
        self.assertEqual(explanation, "Outside road coverage")


if __name__ == "__main__":
    unittest.main()
