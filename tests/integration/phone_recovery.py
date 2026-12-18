"""Verify persistent/loss acknowledgements and idempotent shift recovery in disposable environments."""
import datetime as dt
import os
import uuid

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def test_phone_recovery():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    browser = str(uuid.uuid4())
    path = f"/phone/trackers/{browser}"
    device_id = api(path, {}, driver)["deviceId"]
    api(path+"/heartbeat", {"synced":False}, driver)
    now = dt.datetime.now(dt.timezone.utc)
    loss = {"eventId":str(uuid.uuid4()), "recordedAt":(now-dt.timedelta(seconds=20)).isoformat(), "status":"LOST"}
    signal = path + "/signal-events"
    expect_status(400,signal,{**loss,"status":"UNKNOWN"},driver)
    expect_status(403,signal,loss,admin)
    assert api(signal,loss,driver)["committed"]
    assert api(signal,loss,driver)["committed"]
    vehicle = next(v for v in api("/vehicles",token=admin) if v["id"] == device_id)
    assert vehicle["connectivity"] == "SYNCING" and vehicle["gps"] == "LOST"
    valid = {"eventId":str(uuid.uuid4()),"recordedAt":now.isoformat(),"status":"VALID"}
    assert api(signal,valid,driver)["committed"]
    api(path+"/heartbeat", {"synced":True}, driver)
    vehicle = next(v for v in api("/vehicles",token=admin) if v["id"] == device_id)
    assert vehicle["connectivity"] == "ONLINE" and vehicle["gps"] == "VALID"
    signals = api(f"/vehicles/{device_id}/history",token=admin)["signals"]
    assert [s["gps_status"] for s in signals] == ["LOST","VALID"]
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external = api("/login",{"email":"external-driver@fleettrack.local","password":DRIVER_PASSWORD})["token"]
        expect_status(404,signal,loss,external)
        expect_status(404,path+"/heartbeat",{"synced":True},external)

    first = str(uuid.uuid4())
    second = str(uuid.uuid4())
    assert api("/phone/work-hours/start",{"id":first},driver)["id"] == first
    ended_at = dt.datetime.now(dt.timezone.utc).isoformat()
    close = f"/phone/work-hours/{first}/stop"
    api(close,{"endedAt":ended_at},driver)
    assert api("/phone/work-hours/start",{"id":second},driver)["id"] == second
    # A late start or stop replay must never redirect into the more recent open shift.
    old = api("/phone/work-hours/start",{"id":first},driver)
    assert old["id"] == first and old["ended_at"]
    api(close,{"endedAt":ended_at},driver)
    shifts = api("/phone/work-hours",token=driver)
    assert len([s for s in shifts if s["id"] == first]) == 1
    assert next(s for s in shifts if s["id"] == second)["ended_at"] is None
    api(f"/phone/work-hours/{second}/stop",{"endedAt":dt.datetime.now(dt.timezone.utc).isoformat()},driver)
    print("Phone recovery passed: signal and shift ACK replay, independent GPS/connectivity and organization isolation.")


if __name__ == "__main__":
    test_phone_recovery()
