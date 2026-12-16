import json
import os
import unittest
from unittest.mock import patch

for key in ("FLEET_URL", "TRACCAR_URL", "OSMAND_URL", "RECONSTRUCTION_URL",
            "FLEET_DEVICE_SECRET", "TRACCAR_PASSWORD"):
    os.environ.setdefault(key, "unused-in-local-test")

from simulator import Simulator, Vehicle, meters


class TraceTest(unittest.TestCase):
    route = [(53.35, -6.27), (53.35, -6.269), (53.351, -6.269)]

    def test_move_preserves_turn_and_bounds_gps_noise_to_the_road(self):
        vehicle = Vehicle(1, self.route)
        first_leg = meters(*self.route[:2])
        _, fix, _, via = vehicle.advance(first_leg / 2, drift=100)
        self.assertEqual(fix, self.route[1])
        self.assertEqual(via, [])
        _, fix, _, via = vehicle.advance(first_leg / 4, drift=-100)
        self.assertEqual(fix, self.route[1])
        true, fix, _, via = vehicle.advance(first_leg, drift=15)
        self.assertEqual(via, self.route[1:2])
        self.assertEqual(true[1], fix[1])
        self.assertEqual(fix[1], self.route[1][1])
        self.assertGreater(fix[0], true[0])
        self.assertEqual(vehicle.advance(1000)[0], self.route[-1])

    def test_samples_preserve_turn_through_outbox_and_gps_loss_breaks_sequence(self):
        with patch.dict(os.environ, {"STATE_DB": ":memory:"}):
            simulation = Simulator()
        vehicle = Vehicle(1, self.route)
        settings = {"noiseMeters": 0, "failureProbability": 0}
        with patch("simulator.random.random", return_value=.5), patch("simulator.random.uniform", return_value=36), \
                patch("simulator.timestamp", side_effect=["2026-01-01T00:00:00Z", "2026-01-01T00:00:10Z",
                                                        "2026-01-01T00:00:20Z", "2026-01-01T00:00:30Z"]):
            simulation.sample(vehicle, settings, 1, 0)
            vehicle.internet_until = 18
            simulation.sample(vehicle, settings, 10, 10)
            vehicle.gps_until = 25
            simulation.sample(vehicle, settings, 1, 20)
            simulation.sample(vehicle, settings, 1, 30)
        positions = [json.loads(body) for (body,) in simulation.db.execute(
            "SELECT body FROM queue WHERE kind='position' ORDER BY sequence")]
        traces = [json.loads(fix["fleetRouteTrace"]) for fix in positions]
        self.assertEqual([trace["step"] for trace in traces], [1,2,4])
        self.assertEqual(traces[1]["via"], [list(self.route[1])])
        self.assertEqual(traces[1]["run"], simulation.run_id)
        self.assertEqual(positions[1]["fleetRecovered"], 1)
        self.assertAlmostEqual(positions[1]["lon"], self.route[1][1])
        self.assertEqual(positions[2]["fleetRecovered"], 0)
        simulation.db.close()


if __name__ == "__main__":
    unittest.main()
