"""Verify phone registration, Traccar delivery, commit acknowledgement and deduplication."""
import datetime as dt
import json
import os
import time
import urllib.request
import urllib.error
import uuid

BASE = os.getenv("FLEET_TEST_URL", "http://localhost:3000")
EMAIL = os.getenv("FLEET_TEST_EMAIL", "admin@fleettrack.local")
PASSWORD = os.getenv("FLEET_TEST_PASSWORD", "fleettrack-demo")
DRIVER_EMAIL = os.getenv("FLEET_TEST_DRIVER_EMAIL", "driver@fleettrack.local")
DRIVER_PASSWORD = os.getenv("FLEET_TEST_DRIVER_PASSWORD", "fleettrack-driver")


def api(path, body=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = json.dumps(body).encode() if body is not None else None
    with urllib.request.urlopen(urllib.request.Request(BASE + "/api" + path, data, headers), timeout=12) as response:
        return json.load(response)


def test_phone_gps():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})
    assert admin["role"] == "ADMIN"
    assert driver["role"] == "DRIVER"
    for path, body, session in (
        ("/vehicles", None, driver),
        ("/admin/users", None, driver),
        (f"/phone/devices/{uuid.uuid4()}", {}, admin),
    ):
        try:
            api(path, body, session["token"])
        except urllib.error.HTTPError as error:
            assert error.code == 403, error
        else:
            raise AssertionError(f"Unexpected access to {path}")
    token = driver["token"]
    browser = uuid.uuid4()
    path = f"/phone/devices/{browser}"
    device = api(path, {}, token)["deviceId"]
    sample = {"eventId": str(uuid.uuid4()), "sequence": 1,
              "recordedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
              "latitude": 53.3498, "longitude": -6.2603, "accuracy": 4}
    for _ in range(25):
        if api(path + "/positions", sample, token)["committed"]:
            break
        time.sleep(2)
    else:
        raise AssertionError("Phone event never committed")
    assert api(path + "/positions", sample, token)["committed"], "A retry must return the same acknowledgement"
    history = api(f"/vehicles/{device}/history", token=admin["token"])
    assert len(history["positions"]) == 1, history
    point = history["positions"][0]
    assert abs(point["latitude"] - sample["latitude"]) < .000001
    assert abs(point["longitude"] - sample["longitude"]) < .000001

    next_sample = {**sample, "eventId": str(uuid.uuid4()), "sequence": 2,
                   "recordedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
                   "latitude": 53.3503, "longitude": -6.2598}
    for _ in range(25):
        if api(path + "/positions", next_sample, token)["committed"]:
            break
        time.sleep(2)
    else:
        raise AssertionError("Second route point never committed")
    vehicles = api("/vehicles", token=admin["token"])
    assert any(v["id"] == device and v["device_id"] == device for v in vehicles)
    route = api(f"/vehicles/{device}/history", token=admin["token"])["positions"]
    assert [round(item["latitude"], 4) for item in route] == [53.3498, 53.3503], route


if __name__ == "__main__":
    test_phone_gps()
    print("Phone GPS passed: persisted through Traccar and deduplicated.")
