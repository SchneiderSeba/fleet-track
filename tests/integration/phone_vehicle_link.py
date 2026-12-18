"""Verify persistent phone/vehicle linking with synthetic GPS, in a disposable stack."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import json
import os
import time
from urllib.request import Request, urlopen
import uuid

from phone_gps import api, expect_status, EMAIL, PASSWORD, BASE, DRIVER_PASSWORD


def login(email, password):
    return api("/login", {"email": email, "password": password})["token"]


def synthetic(device, sequence, captured, latitude):
    payload = {"device": {"uniqueId": device}, "position": {
        "id": sequence, "valid": True, "fixTime": captured.isoformat(), "latitude": latitude, "longitude": -6.27,
        "speed": 0, "course": 0, "altitude": 0, "accuracy": 4,
        "attributes": {"fleetSequence": sequence, "fleetEventId": str(uuid.uuid4())},
    }}
    host = os.getenv("FLEET_TEST_INTERNAL_URL", BASE)
    key = os.getenv("FLEET_DEVICE_SECRET", "fleettrack-local-device")
    with urlopen(Request(host + "/internal/traccar", json.dumps(payload).encode(),
                         {"Content-Type": "application/json", "X-Fleet-Key": key}, method="POST"), timeout=10) as response:
        assert response.status == 200


def wait_for(check):
    for _ in range(60):
        if check():
            return
        time.sleep(.15)
    raise AssertionError("Expected GPS not persisted")


def test_link():
    admin = login(EMAIL, PASSWORD)
    suffix = uuid.uuid4().hex[:12]
    email = f"binding-{suffix}@fleettrack.local"
    api("/admin/users/new", {"email": email, "password": DRIVER_PASSWORD, "role": "DRIVER"}, admin, "PUT")
    driver = login(email, DRIVER_PASSWORD)
    uid = next(r["id"] for r in api("/admin/drivers", token=admin) if r["email"] == email)
    vehicle, alt = "van-" + suffix, "other-" + suffix
    name = "Binding demo van"
    save = lambda vehicle_id, label, owner: api(f"/admin/vehicles/{vehicle_id}",
        {"name": label, "driverUserId": owner}, admin, "PUT")
    save(vehicle,name,uid)
    phone, second = (f"/phone/trackers/{uuid.uuid4()}" for _ in range(2))
    info = api(phone, token=driver)
    assert info["vehicleName"] == name and info["vehicleLink"] == "UNLINKED"
    assert all(r["id"] != info["deviceId"] for r in api("/admin/devices", token=admin)), "Login lookup created a device"
    standalone = api(phone, {}, driver)
    device, label = standalone["deviceId"], standalone["label"]
    assert label == "Driver phone " + device[-4:].upper()
    old = datetime.now(timezone.utc) - timedelta(seconds=8)
    synthetic(device,1,old,53.35)
    def positions(identifier):
        return api(f"/vehicles/{identifier}/history",token=admin)["positions"]
    wait_for(lambda: len(positions(device))==1)

    save(alt,"Other fleet van",uid)
    assert api(phone+"?attach=true",{},driver)["vehicleLink"] == "AMBIGUOUS"
    save(alt,"Other fleet van",None)
    assert api(phone+"?attach=true",{},driver)["vehicleLink"] == "LINKED"
    # Same browser/sign-in, same identity and binding; another browser cannot replace it.
    fresh = login(email, DRIVER_PASSWORD)
    assert api(phone,token=fresh)["deviceId"] == device and api(phone,token=fresh)["vehicleName"] == name
    assert api(second+"?attach=true",{},fresh)["vehicleLink"] == "UNLINKED"
    row = next(r for r in api("/admin/devices",token=admin) if r["id"] == device)
    assert row["name"] == label and row["vehicle_id"] == vehicle and row["vehicle_name"] == name and row["automatic_link"]
    expect_status(409, f"/admin/devices/hardware-{suffix}", {"vehicleId":vehicle},admin,"PUT")
    profile, = api("/phone/my-profile",token=driver)["vehicles"]
    assert profile["vehicle"]["device_name"] == label and profile["vehicle"]["device_id"] == device
    assert not positions(vehicle), "Pre-link history leaked to the assigned vehicle"
    synthetic(device,2,datetime.now(timezone.utc),53.36)
    synthetic(device,3,old+timedelta(seconds=1),53.37)
    wait_for(lambda: len(positions(vehicle))==1 and len(positions(device))==2)
    assert [round(p["latitude"],2) for p in positions(vehicle)] == [53.36]
    api(phone+"/heartbeat",{"synced":True},fresh)
    live = {r["id"]:r for r in api("/vehicles",token=admin)}
    assert live[vehicle]["connectivity"] == "ONLINE" and live[vehicle]["device_id"] == device
    assert live[device]["archived_phone"] and live[device]["connectivity"] == "OFFLINE"

    save(vehicle,name,None)
    save(alt,"Other fleet van",uid)
    api(f"/admin/devices/hardware-{suffix}",{"vehicleId":alt},admin,"PUT")
    assert api(phone+"?attach=true",{},fresh)["vehicleLink"] == "UNLINKED"
    historical, = positions(vehicle)
    assert round(historical["latitude"],2) == 53.36
    live = {r["id"]:r for r in api("/vehicles",token=admin)}
    assert live[vehicle]["has_phone_history"] and not live[vehicle]["device_id"]
    assert live[alt]["device_id"] == f"hardware-{suffix}"
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external = login("external-driver@fleettrack.local", DRIVER_PASSWORD)
        assert api(phone,token=external)["deviceId"] != device
        expect_status(404,phone+"/heartbeat",{"synced":True},external)

    race = "race-" + suffix
    save(alt,"Other fleet van",None)
    save(race,"Untracked van",uid)
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda p: api(p+"?attach=true",{},fresh)["vehicleLink"], [phone,second]))
    assert sorted(results) == ["LINKED","UNLINKED"], results
    print("Device names, reconnection, GPS history/late events, hardware protection, and concurrent binding passed.")


if __name__ == "__main__":
    test_link()
