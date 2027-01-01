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


def expect_status(code, path, body=None, token=None, method=None):
    try:
        api(path, body, token, method)
    except urllib.error.HTTPError as error:
        assert error.code == code, error
    else:
        raise AssertionError(f"Expected HTTP {code} at {path}")


def account_revision(user_id, admin):
    return next(row["account_revision"] for row in api("/admin/users", token=admin) if row["id"] == user_id)


def test_phone_gps():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})
    assert admin["role"] == "ADMIN"
    assert driver["role"] == "DRIVER"
    if os.getenv("FLEET_TEST_LEGACY_USERS"):
        old_email = "legacy-operator-fixture@fleettrack.local"
        expect_status(401, "/login", {"email": old_email, "password": DRIVER_PASSWORD})
        migrated = next(row for row in api("/admin/users", token=admin["token"]) if row["email"] == old_email)
        assert migrated["role"] == "DRIVER" and not migrated["enabled"]
        archived = next(row for row in api("/admin/vehicles", token=admin["token"])
                        if row["id"] == "legacy-user-vehicle-fixture")
        assert archived["driver_user_id"] is None and archived["legacy_driver_name"] == "Legacy driver fixture"
    for path, body, session in (
        ("/vehicles", None, driver),
        ("/admin/users", None, driver),
        (f"/phone/trackers/{uuid.uuid4()}", {}, admin),
    ):
        try:
            api(path, body, session["token"])
        except urllib.error.HTTPError as error:
            assert error.code == 403, error
        else:
            raise AssertionError(f"Unexpected access to {path}")
    token = driver["token"]
    browser = uuid.uuid4()
    path = f"/phone/trackers/{browser}"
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
    drivers = api("/admin/drivers", token=admin_token)
    driver_id = next(row["id"] for row in drivers if row["email"] == DRIVER_EMAIL)
    admin_id = next(row["id"] for row in api("/admin/users", token=admin_token) if row["email"] == EMAIL)
    expect_status(400, "/admin/users/new", {"email": "invalid-role@fleettrack.local", "password": "integration-password",
        "role": "OPERATOR"}, admin_token, method="PUT")
    asset = {"name": "Integration vehicle", "driverUserId": driver_id}
    vehicle_id = f"vehicle-{uuid.uuid4().hex}"
    expect_status(400, f"/admin/vehicles/{vehicle_id}", {**asset, "driverUserId": admin_id}, admin_token, method="PUT")
    api(f"/admin/vehicles/{vehicle_id}", asset, admin_token, method="PUT")
    assert any(v["id"] == vehicle_id and v["driver_user_id"] == driver_id
               for v in api("/admin/vehicles", token=admin_token))
    other_email = f"driver-{uuid.uuid4().hex}@fleettrack.local"
    other_password = "integration-driver-only"
    api("/admin/users/new", {"email": other_email, "password": other_password, "role": "DRIVER"},
        admin_token, method="PUT")
    other = api("/login", {"email": other_email, "password": other_password})["token"]
    now = dt.datetime.now(dt.timezone.utc)
    plan = {"vehicleId": device, "driverUserId": driver_id, "origin": "Depot", "destination": "Warehouse",
            "stops": ["Loading bay"], "instructions": "Use the vehicle gate",
            "vehicleProfile": "TRUCK", "plannedRoute": [
                {"latitude": 53.34, "longitude": -6.30}, {"latitude": 53.34, "longitude": -6.29}],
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
        external_id = next(item["id"] for item in api("/admin/drivers", token=external_admin)
                           if item["email"] == "external-driver@fleettrack.local")
        expect_status(400, f"/admin/vehicles/{vehicle_id}", {**asset, "driverUserId": external_id},
            admin_token, method="PUT")
        assert not api("/admin/trips", token=external_admin)
        assert not api("/phone/trips", token=external_driver)
        expect_status(404, "/admin/trips", plan, external_admin)
        expect_status(404, start, {"browser": str(browser)}, external_driver)
        expect_status(404, arrival, {}, external_driver)
    api(start, {"browser": str(browser)}, token)
    api(start, {"browser": str(browser)}, token)
    # Dispatch rejects overlap at planning time. An adjacent trip can be planned,
    # but still cannot start while the driver and vehicle are active on this one.
    expect_status(409, "/admin/trips", plan, admin_token)
    adjacent = api("/admin/trips", {**plan, "plannedStart": plan["plannedArrival"],
                   "plannedArrival": (now + dt.timedelta(minutes=55)).isoformat()}, admin_token)["id"]
    expect_status(409, f"/phone/trips/{adjacent}/start", {"browser": str(browser)}, token)
    api(f"/admin/trips/{adjacent}/cancel", {"version": 0}, admin_token)
    expect_status(404, arrival, {}, other)
    phone_history = f"/phone/trips/{trip}/history"
    admin_history = f"/admin/trips/{trip}/history"
    expect_status(404, phone_history, token=other)
    expect_status(403, admin_history, token=token)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        expect_status(404, arrival, {}, external_driver)
        expect_status(404, phone_history, token=external_driver)
        expect_status(404, admin_history, token=external_admin)
        replay = api("/phone/trips/7467a74f-1169-4906-a2a5-9a361bf9da1f/history", token=token)
        assert replay["elapsedSeconds"] == 120
        assert replay["movingSeconds"] == 15
        assert replay["unknownSeconds"] == 45
        assert [item["seconds"] for item in replay["stops"]] == [60]
        assert [item["status"] for item in replay["gaps"]] == ["UNKNOWN"]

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
    own_history = api(phone_history, token=token)
    assert own_history["vehicleProfile"] == "TRUCK"
    assert own_history["plannedRoute"]["type"] == "LineString"
    assert len(own_history["points"]) == 1 and own_history["points"][0]["offRoute"]
    assert own_history["points"][0]["provenance"] in ("CONFIRMED", "RECOVERED")
    assert api(admin_history, token=admin_token)["points"] == own_history["points"]
    api(arrival, {}, token)
    completed = monitored()["assignment"]
    assert completed["arrivedAt"]
    api(arrival, {}, token)
    assert monitored()["assignment"]["arrivedAt"] == completed["arrivedAt"]
    other_id = next(row["id"] for row in api("/admin/drivers", token=admin_token) if row["email"] == other_email)
    api(f"/admin/users/{other_id}", {"email": other_email, "role": "DRIVER", "enabled": False,
        "accountRevision": account_revision(other_id, admin_token)},
        admin_token, method="PUT")
    expect_status(401, "/phone/trips", token=other)
    assert all(row["id"] != other_id for row in api("/admin/drivers", token=admin_token))


if __name__ == "__main__":
    test_phone_gps()
    print("Phone GPS and trips passed: persistence, deduplication, assignment, tracking and arrival.")
