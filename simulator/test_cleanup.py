import os
import unittest
from unittest.mock import patch

for key in ("FLEET_URL", "TRACCAR_URL", "OSMAND_URL", "RECONSTRUCTION_URL",
            "FLEET_DEVICE_SECRET", "TRACCAR_PASSWORD"):
    os.environ.setdefault(key, "unused-in-local-test")

from simulator import Simulator, Vehicle


class CleanupTest(unittest.TestCase):
    def setUp(self):
        with patch.dict(os.environ, {"STATE_DB": ":memory:"}):
            self.sim = Simulator()
        ids = ("sim-001", "sim-002", "physical-gps")
        for device in ids:
            self.sim.enqueue(device,"position",{},0)
            self.sim.db.execute("INSERT INTO ground_truth VALUES(?,?,?,?,?,?,?)",
                                ("run",device,"2026-01-01",53.35,-6.27,"VALID",1))
        self.sim.db.commit()
        self.sim.vehicles[1] = Vehicle(1,[(53.35,-6.27)],"old")
        self.sim.vehicles[2] = Vehicle(2,[(53.35,-6.27)],"keep")
        self.pending = {"id":"sim-001","generation":"request","retiring_generation":"old","retiring_legacy":False}
        self.device = {"id":41,"uniqueId":"sim-001","name":"Dublin shuttle 01",
                       "attributes":{"fleetSimulatorGeneration":"old"}}

    def tearDown(self):
        self.sim.db.close()

    def remaining(self, table):
        return {device for (device,) in self.sim.db.execute("SELECT device FROM "+table)}

    def test_selective_purge_keeps_other_queues_and_is_retryable(self):
        with patch("simulator.internal",side_effect=[[self.pending],None,[self.pending],None]) as internal, \
                patch("simulator.request",side_effect=[[self.device],None,[]]) as traccar:
            self.sim.purge_pending()
            self.sim.purge_pending()
        self.assertEqual(self.remaining("queue"),{"sim-002","physical-gps"})
        self.assertEqual(self.remaining("ground_truth"),{"sim-002","physical-gps"})
        self.assertEqual(set(self.sim.vehicles),{2})
        self.assertEqual(traccar.call_args_list[1].kwargs["method"],"DELETE")
        self.assertEqual(traccar.call_args_list[1].args[0].split("/")[-1],"41")
        self.assertEqual(internal.call_args_list[-1].args,
                         ("simulation-cleanup/sim-001/complete",{"generation":"request"}))

    def test_mismatched_traccar_device_is_never_deleted_or_acknowledged(self):
        self.device["attributes"]["fleetSimulatorGeneration"]="new"
        with patch("simulator.internal",return_value=[self.pending]) as internal, \
                patch("simulator.request",return_value=[self.device]) as traccar:
            self.sim.purge_pending()
        self.assertEqual(traccar.call_count,1)
        self.assertEqual(internal.call_count,1)


if __name__ == "__main__":
    unittest.main()
