"""Verify stable enrolled phone ownership and administrative revocation on a disposable stack."""
import datetime as dt
import os
import time
import uuid

from phone_gps import account_revision, api, expect_status, EMAIL, PASSWORD, DRIVER_PASSWORD


def test_phone_identity():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    tag = uuid.uuid4().hex[:12]
    original = f"phone-{tag}@example.test"
    renamed = f"renamed-{tag}@example.test"
    vehicle = f"gps-identity-{tag}"
    browser = uuid.uuid4()
    path = f"/phone/trackers/{browser}"

    def put_user(user, email):
        api(f"/admin/users/{user}", {
            "email": email, "password": DRIVER_PASSWORD, "role": "DRIVER", "enabled": True,
            **({"accountRevision": account_revision(user, admin)} if user != "new" else {}),
        }, admin, "PUT")

    def login(email):
        return api("/login", {"email": email, "password": DRIVER_PASSWORD})

    def new_user(email):
        put_user("new", email)
        return next(row["id"] for row in api("/admin/users", token=admin) if row["email"] == email)

    owner = new_user(original)
    api(f"/admin/vehicles/{vehicle}", {"name": vehicle, "driverUserId": owner}, admin, "PUT")
    session = login(original)
    assert session["accountId"] == str(owner)
    tracker = api(path + "?attach=true", {}, session["token"])
    assert tracker["vehicleLink"] == "LINKED"
    assert api(path, token=session["token"])["deviceId"] == tracker["deviceId"]

    stamp = dt.datetime.now(dt.timezone.utc).isoformat()
    pending = {"eventId": str(uuid.uuid4()), "sequence": 1, "recordedAt": stamp,
               "latitude": 53.35, "longitude": -6.26, "accuracy": 4}
    put_user(owner, renamed)
    same_owner = login(renamed)
    assert same_owner["accountId"] == session["accountId"]
    assert same_owner["organizationId"] == session["organizationId"]
    token = same_owner["token"]
    assert api(path + "?attach=true", {}, token) == tracker
    for _ in range(25):
        if api(path + "/positions", pending, token)["committed"]:
            break
        time.sleep(0.5)
    else:
        raise AssertionError("A reading kept before the rename was not confirmed")
    assert api(path + "/positions", pending, token)["committed"]
    # Traccar stores fix timestamps to millisecond precision. Include the signal
    # explicitly rather than stopping at the latest (rounded) fix.
    end = (dt.datetime.fromisoformat(stamp) + dt.timedelta(seconds=1)).isoformat().replace("+00:00", "Z")
    history = f"/vehicles/{vehicle}/history?to={end}"
    assert len(api(history, token=admin)["positions"]) == 1
    signal = {"eventId": str(uuid.uuid4()), "recordedAt": stamp, "status": "LOST"}
    assert api(path + "/signal-events", signal, token)["committed"]
    assert api(path + "/signal-events", signal, token)["committed"]
    assert len(api(history, token=admin)["signals"]) == 1

    other_id = new_user(original)
    other = login(original)
    assert other["accountId"] == str(other_id) != same_owner["accountId"]
    other_tracker = api(path + "?attach=true", {}, other["token"])
    assert other_tracker["deviceId"] != tracker["deviceId"] and other_tracker["vehicleLink"] == "STANDALONE"

    revoke = f"/admin/devices/{tracker['deviceId']}/revoke-tracker"
    expect_status(403, revoke, {}, token)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
        expect_status(404, revoke, {}, external)
    api(revoke, {}, admin)
    api(revoke, {}, admin)
    expect_status(410, path, token=token)
    expect_status(410, path, {}, token)
    expect_status(410, path + "/heartbeat", {"synced": True}, token)
    assert len(api(history, token=admin)["signals"]) == 1
    assert len(api(history, token=admin)["positions"]) == 1
    assert api(path, token=other["token"])["deviceId"] == other_tracker["deviceId"]
    print("Phone identity passed: stable ownership after rename, distinct tracker for reused email, revoke keeps history.")


def test_verified_legacy_device():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    owner = api("/login", {"email": "legacy-tracker-identity@example.test", "password": DRIVER_PASSWORD})["token"]
    legacy = {"legacyBrowser": "7a31ce66-4db4-4860-81d0-ad42f921a990"}
    path = f"/phone/trackers/{uuid.uuid4()}?attach=true"
    device = api(path, legacy, owner)
    assert device["deviceId"] == "phone-6588f097-1f73-3bcf-9e74-a69d25ce977d"
    assert device["vehicleName"] == "Legacy ID test vehicle"
    assert device["vehicleLink"] == "LINKED"
    assert api(path, legacy, owner) == device
    actual = next(row for row in api("/admin/devices", token=admin) if row["id"] == device["deviceId"])
    assert actual["vehicle_id"] == "legacy-identity-vehicle" and actual["phone_tracker"]
    print("Verified legacy enrollment retained the Traccar identifier and vehicle link.")


if __name__ == "__main__":
    test_phone_identity()
    if os.getenv("FLEET_TEST_LEGACY_TRACKER"):
        test_verified_legacy_device()
