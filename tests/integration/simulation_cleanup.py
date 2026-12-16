"""Destructive test ONLY for a disposable database with the simulator worker stopped."""
from datetime import datetime, timedelta, timezone
import json
import os
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

ROOT = "/simulation/vehicles"
ONE, TWO, PROTECTED = ("sim-991", "sim-992", "sim-993")
REAL = "cleanup-real"
HOST = os.environ.get("FLEET_TEST_INTERNAL_URL", "http://backend:8080")
KEY = os.environ.get("FLEET_DEVICE_SECRET", "fleettrack-local-device")


def internal(path, data=None, code=200):
    try:
        with urlopen(Request(HOST + "/internal/" + path,
            None if data is None else json.dumps(data).encode(),
            {"Content-Type":"application/json","X-Fleet-Key":KEY}),timeout=10) as response:
            assert response.status == code, response.status
            claimed = response.read()
            return json.loads(claimed) if claimed else None
    except HTTPError as error:
        assert error.code == code, error


def register(device):
    return internal("devices", {"id":device,"label":f"Dublin shuttle {int(device[4:]):02}"})["generation"]


def record(device, generation, label):
    past = (datetime.now(timezone.utc) - timedelta(seconds=1)).isoformat()
    attrs = {"fleetSequence":1,"fleetEventId":label}
    if generation:
        attrs["fleetSimulatorGeneration"] = generation
    internal("traccar", {"device":{"uniqueId":device},"position":{
        "valid":True,"fixTime":past,"latitude":53.35,"longitude":-6.27,
        "speed":10,"course":90,"attributes":attrs,
    }})


def history(token, device, count):
    for _ in range(25):
        rows = api(f"/vehicles/{device}/history",token=token)["positions"]
        if len(rows) == count: return rows
        time.sleep(.2)
    raise AssertionError((device, count, rows))


def test_cleanup():
    assert os.getenv("FLEET_TEST_SIMULATION_CLEANUP")=="1", "Use a disposable DB with the worker stopped"
    admin = api("/login",{"email":EMAIL,"password":PASSWORD})["token"]
    driver = api("/login",{"email":DRIVER_EMAIL,"password":DRIVER_PASSWORD})["token"]
    control = lambda state: api("/simulation",{"state":state,"vehicles":3},admin,"PUT")
    control("running")
    generations = {device:register(device) for device in [ONE,TWO,PROTECTED]}
    # Protect a simulator-generated asset linked to an actual dispatch record.
    drivers = api("/admin/drivers",token=admin)
    departure = datetime.now(timezone.utc) + timedelta(days=14)
    trip = api("/admin/trips",{"vehicleId":PROTECTED,"driverUserId":drivers[0]["id"],"origin":"Test start",
        "destination":"Test end","plannedStart":departure.isoformat(),
        "plannedArrival":(departure+timedelta(hours=1)).isoformat(),"stops":[]},admin,"POST")
    api("/admin/vehicles/"+REAL,{"name":"Real GPS fixture"},admin,"PUT")
    api("/admin/devices/"+REAL,{"vehicleId":REAL},admin,"PUT")
    for device,generation in {**generations,REAL:None}.items():
        record(device,generation,"before-cleanup")
        history(admin,device,1)
    expect_status(403,ROOT+"?confirm=true",token=driver,method="DELETE")
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external=api("/login",{"email":"external-admin@fleettrack.local","password":PASSWORD})["token"]
        expect_status(403,ROOT+"?confirm=true",token=external,method="DELETE")
    expect_status(400,ROOT+"/"+ONE,token=admin,method="DELETE")
    expect_status(404,ROOT+"/"+REAL+"?confirm=true",token=admin,method="DELETE")
    expect_status(409,ROOT+"/"+PROTECTED+"?confirm=true",token=admin,method="DELETE")
    assert api(ROOT+"/"+ONE+"?confirm=true",token=admin,method="DELETE")["deleted"] == [ONE]
    expect_status(404,"/vehicles/"+ONE+"/history",token=admin)
    history(admin,TWO,1)
    history(admin,REAL,1)
    assert api("/simulation",token=admin)["state"]=="stopped"
    expect_status(409,"/simulation",{"state":"running","vehicles":3},admin,"PUT")
    first = next(row for row in internal("simulation-cleanup") if row["id"]==ONE)
    assert first["retiring_generation"]==generations[ONE]
    internal(f"simulation-cleanup/{ONE}/complete",{"generation":"stale"},code=409)
    internal(f"simulation-cleanup/{ONE}/complete",{"generation":first["generation"]})
    control("running")
    fresh=register(ONE)
    assert fresh != generations[ONE]
    record(ONE,generations[ONE],"stale")
    record(ONE,fresh,"fresh")
    time.sleep(1.5)
    history(admin,ONE,1)
    result=api(ROOT+"?confirm=true",token=admin,method="DELETE")
    assert {ONE,TWO}.issubset(result["deleted"]) and PROTECTED in result["protectedIds"], result
    for device in (ONE,TWO): expect_status(404,"/vehicles/"+device+"/history",token=admin)
    history(admin,PROTECTED,1)
    history(admin,REAL,1)
    assert any(row["assignment"]["id"]==trip["id"] for row in api("/admin/trips",token=admin))
    print("Simulation cleanup passed: individual and bulk, scoped confirmation, real trip protected and late GPS fenced.")


if __name__=="__main__":
    test_cleanup()
