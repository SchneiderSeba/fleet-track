"""Verify route replay and late GPS delivery against a disposable FleetTrack backend."""
from datetime import datetime, timedelta
import json
import os
import time
from urllib.request import Request, urlopen

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

TRIP = "ab765063-ff37-4821-8f72-2e29580bb2bf"
DEVICE = "replay-fixture"
ADMIN_HISTORY = f"/admin/trips/{TRIP}/history"
DRIVER_HISTORY = f"/phone/trips/{TRIP}/history"
VEHICLE_HISTORY = f"/vehicles/{DEVICE}/history"


def send_late(timestamp):
    sample = {"device": {"uniqueId": DEVICE}, "position": {
        "valid": True, "fixTime": timestamp, "latitude": 53.3504, "longitude": -6.2677,
        "speed": 13.5, "course": 90, "attributes": {"fleetSequence": 30, "fleetEventId": "late-replay-sample"},
    }}
    host = os.environ.get("FLEET_TEST_INTERNAL_URL", "http://backend:8080")
    key = os.environ.get("FLEET_DEVICE_SECRET", "fleettrack-local-device")
    with urlopen(Request(host + "/internal/traccar", json.dumps(sample).encode(),
                         {"Content-Type": "application/json", "X-Fleet-Key": key}, method="POST"), timeout=10) as response:
        assert response.status == 200


def test_replay():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    before = api(ADMIN_HISTORY, token=admin)
    assert [gap["status"] for gap in before["gaps"]] == ["ESTIMATED", "UNKNOWN"], before
    assert len(before["gaps"][0]["positions"]) == 3 and not before["replacedEstimates"]
    assert before["gaps"][1]["positions"] is None and "Ambiguous" in before["gaps"][1]["reason"]
    when = (datetime.fromisoformat(before["points"][0]["time"]) + timedelta(seconds=30)).isoformat()

    send_late(when)
    for _ in range(50):
        current = api(ADMIN_HISTORY, token=admin)
        measured = [p for p in current["points"] if p["provenance"] == "RECOVERED"]
        if measured:
            break
        time.sleep(.2)
    else:
        raise AssertionError("Late GPS fix was not persisted")
    assert len(measured) == 1 and abs(measured[0]["longitude"] - (-6.2677)) < .000001
    assert [gap["status"] for gap in current["gaps"]] == ["UNKNOWN"], current
    assert current["gaps"][0]["positions"] is None
    archived, = current["replacedEstimates"]
    assert archived["status"] == "SUPERSEDED" and archived["positions"] == before["gaps"][0]["positions"]
    assert "Replaced" in archived["reason"]

    own = api(DRIVER_HISTORY, token=driver)
    assert own["points"] == current["points"] and own["replacedEstimates"] == current["replacedEstimates"]
    vehicle = api(VEHICLE_HISTORY, token=admin)
    assert sum(p["provenance"] == "RECOVERED" for p in vehicle["positions"]) == 1
    assert any(r["status"] == "SUPERSEDED" and not r["active"] for r in vehicle["reconstructions"])
    assert not any(r["status"] == "RECONSTRUCTED" and r["active"] for r in vehicle["reconstructions"])
    expect_status(403, VEHICLE_HISTORY, token=driver)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external_admin = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
        external_driver = api("/login", {"email": "external-driver@fleettrack.local", "password": DRIVER_PASSWORD})["token"]
        expect_status(404, ADMIN_HISTORY, token=external_admin)
        expect_status(404, VEHICLE_HISTORY, token=external_admin)
        expect_status(404, DRIVER_HISTORY, token=external_driver)
    print("Trip replay passed: ambiguous gap, actual late GPS, replaced estimate, driver view and organization boundaries.")


if __name__ == "__main__":
    test_replay()
