"""Verify phone telemetry, trip lifecycle, duplicate events and access controls."""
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


def api(path, body=None, token=None, method=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = json.dumps(body).encode() if body is not None else None
    with urllib.request.urlopen(urllib.request.Request(BASE + "/api" + path, data, headers, method=method), timeout=12) as response:
        content = response.read()
        return json.loads(content) if content else None


def expect_status(code, path, body=None, token=None):
    try:
        api(path, body, token)
    except urllib.error.HTTPError as error:
        assert error.code == code, error
    else:
        raise AssertionError(f"Expected HTTP {code} at {path}")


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

    admin_token = admin["token"]
    drivers = api("/admin/trip-drivers", token=admin_token)
    driver_id = next(row["id"] for row in drivers if row["email"] == DRIVER_EMAIL)
    other_email = f"driver-{uuid.uuid4().hex}@fleettrack.local"
    other_password = "integration-driver-only"
    api("/admin/users/new", {"email": other_email, "password": other_password, "role": "DRIVER"},
        admin_token, method="PUT")
    other = api("/login", {"email": other_email, "password": other_password})["token"]
    now = dt.datetime.now(dt.timezone.utc)
    plan = {"vehicleId": device, "driverUserId": driver_id, "origin": "Depot", "destination": "Warehouse",
            "stops": ["Loading bay"], "instructions": "Use the vehicle gate",
            "plannedStart": (now - dt.timedelta(minutes=5)).isoformat(),
            "plannedArrival": (now + dt.timedelta(minutes=25)).isoformat()}
    trip = api("/admin/trips", plan, admin_token)["id"]
    start = f"/phone/trips/{trip}/start"
    arrival = f"/phone/trips/{trip}/arrive"
    assert any(item["id"] == trip and item["stops"] == ["Loading bay"] for item in api("/phone/trips", token=token))
    assert not api("/phone/trips", token=other)
    expect_status(403, "/admin/trips", token=other)
    expect_status(404, start, {"browser": str(browser)}, other)
    expect_status(404, arrival, {}, token)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external_admin = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
        external_driver = api("/login", {"email": "external-driver@fleettrack.local", "password": DRIVER_PASSWORD})["token"]
        assert not api("/admin/trips", token=external_admin)
        assert not api("/phone/trips", token=external_driver)
        expect_status(404, "/admin/trips", plan, external_admin)
        expect_status(404, start, {"browser": str(browser)}, external_driver)
        expect_status(404, arrival, {}, external_driver)
    api(start, {"browser": str(browser)}, token)
    api(start, {"browser": str(browser)}, token)
    overlapping = api("/admin/trips", plan, admin_token)["id"]
    expect_status(409, f"/phone/trips/{overlapping}/start", {"browser": str(browser)}, token)
    expect_status(404, arrival, {}, other)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        expect_status(404, arrival, {}, external_driver)

    def monitored():
        return next(item for item in api("/admin/trips", token=admin_token) if item["assignment"]["id"] == trip)

    active = monitored()
    assert active["assignment"]["startedAt"] and active["lastFix"] is None
    assert dt.datetime.fromisoformat(active["assignment"]["estimatedArrival"]) > dt.datetime.fromisoformat(plan["plannedArrival"])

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
    assert abs(monitored()["lastFix"]["latitude"] - next_sample["latitude"]) < .000001
    api(arrival, {}, token)
    completed = monitored()["assignment"]
    assert completed["arrivedAt"]
    api(arrival, {}, token)
    assert monitored()["assignment"]["arrivedAt"] == completed["arrivedAt"]


if __name__ == "__main__":
    test_phone_gps()
    print("Phone GPS and trips passed: persistence, deduplication, assignment, tracking and arrival.")
