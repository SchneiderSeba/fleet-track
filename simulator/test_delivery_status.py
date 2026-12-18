import os
import unittest
from unittest.mock import patch

for key in ("FLEET_URL", "TRACCAR_URL", "OSMAND_URL", "RECONSTRUCTION_URL",
            "FLEET_DEVICE_SECRET", "TRACCAR_PASSWORD"):
    os.environ.setdefault(key, "unused-in-local-test")

from simulator import Simulator, Vehicle


class DeliveryStatusTest(unittest.TestCase):
    def test_only_confirmed_or_quarantined_events_leave_the_queue(self):
        with patch.dict(os.environ, {"STATE_DB": ":memory:"}):
            sim = Simulator()
        device = "sim-001"
        for _ in range(3):
            sim.enqueue(device, "position", {}, 0)
        first, second, third = [row[0] for row in sim.db.execute("SELECT event FROM queue ORDER BY sequence")]
        with patch("simulator.request"), patch("simulator.internal", side_effect=[[first], [second], None]) as backend:
            sim.sync(Vehicle(1, [(53.35, -6.27)], "fixture"), 100, {})
        self.assertEqual(sim.db.execute("SELECT event FROM queue").fetchall(), [(third,)])
        self.assertEqual([x.args[0] for x in backend.call_args_list], ["acks", "rejections", "heartbeat"])
        self.assertFalse(backend.call_args_list[-1].args[1]["synced"])
        sim.db.close()


if __name__ == "__main__":
    unittest.main()
