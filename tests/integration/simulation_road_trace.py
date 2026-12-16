"""Check the OsmAnd-derived trace survives the durable inbox and is returned only as a simulator trace."""
from datetime import datetime, timedelta, timezone
import json
import os
import time
from urllib.request import Request, urlopen

from phone_gps import api, EMAIL, PASSWORD

DEVICE = "sim-999"
TRACE = {"run": "a" * 32, "step": 2, "via": [[53.35, -6.269]]}


def send_sample(step, recorded, trace=None):
    position = {
        "valid": True, "fixTime": recorded.isoformat(), "latitude": 53.35 + step * .0002,
        "longitude": -6.27, "speed": 10, "course": 90,
        "attributes": {"fleetEventId": f"test-trace-{step}", "fleetSequence": step},
    }
    if trace is not None:
        position["attributes"]["fleetRouteTrace"] = json.dumps(trace)
    host = os.environ.get("FLEET_TEST_INTERNAL_URL", "http://backend:8080")
    headers = {"Content-Type": "application/json",
               "X-Fleet-Key": os.environ.get("FLEET_DEVICE_SECRET", "fleettrack-local-device")}
    payload = {"device": {"uniqueId": DEVICE}, "position": position}
    with urlopen(Request(host + "/internal/traccar", json.dumps(payload).encode(),
                         headers=headers, method="POST"), timeout=10) as response:
        assert response.status == 200


def test_history():
    token = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    now = datetime.now(timezone.utc)
    send_sample(1, now - timedelta(seconds=5))
    send_sample(2, now - timedelta(seconds=1), TRACE)
    for _ in range(50):
        history = api(f"/vehicles/{DEVICE}/history", token=token)["positions"]
        if len(history) == 2:
            break
        time.sleep(.2)
    assert len(history) == 2, history
    assert history[0]["simulated"] and history[0]["simulation_trace"] is None, history
    assert history[1]["simulated"] and json.loads(history[1]["simulation_trace"]) == TRACE, history
    print("Simulator history preserved the trace through the durable inbox and kept the legacy fix.")


if __name__ == "__main__":
    test_history()
