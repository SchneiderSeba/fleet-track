"""Run against the disposable FleetTrack stack with trip_organizations.sql loaded."""
import os
import uuid
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from phone_gps import api, expect_status, BASE, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD
from admin_photos import png


def confirm(path, token, expected, condition="GOOD", photo=None):
    boundary = uuid.uuid4().hex
    payload = f'--{boundary}\r\nContent-Disposition: form-data; name="condition"\r\n\r\n{condition}\r\n'.encode()
    if photo is not None:
        payload += (f'--{boundary}\r\nContent-Disposition: form-data; name="photo"; filename="evidence.png"\r\n'
                    'Content-Type: image/png\r\n\r\n').encode() + photo + b"\r\n"
    payload += f"--{boundary}--\r\n".encode()
    try:
        with urlopen(Request(BASE+"/api"+path,payload,{
            "Authorization":"Bearer "+token,"Content-Type":"multipart/form-data; boundary="+boundary,
        },method="POST"),timeout=15) as result:
            assert result.status == expected
    except HTTPError as error:
        assert error.code == expected, error


if __name__ == "__main__":
    if os.getenv("FLEET_TEST_INVENTORY") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_INVENTORY=1.")
    admin = api("/login", {"email":EMAIL,"password":PASSWORD})["token"]
    driver = api("/login", {"email":DRIVER_EMAIL,"password":DRIVER_PASSWORD})["token"]
    external = api("/login", {"email":"external-admin@fleettrack.local","password":PASSWORD})["token"]
    identity = uuid.uuid4().hex
    inv = "/admin/inventory"
    root = "/admin/equipment"
    api(inv+"/items", {"sku":identity,"name":identity,"unit":"unit","minimumStock":0,"serialized":True},token=admin)
    api(inv+"/locations", {"name":identity},token=admin)
    setup = api(root,token=admin)
    item = next(i["id"] for i in setup["items"] if i["name"]==identity)
    location = next(i["id"] for i in setup["locations"] if i["name"]==identity)
    driver_id = next(i["id"] for i in api("/admin/users",token=admin) if i["email"]==DRIVER_EMAIL)
    def quantity():
        return next((b["quantity"] for b in api(inv,token=admin)["balances"]
                    if b["locationId"]==location and b["itemId"]==item), 0)
    registration = {"itemId":item,"locationId":location,"serial":identity}
    api(root,registration,token=admin)
    expect_status(404,root,registration,token=external)
    expect_status(409,root,{**registration,"serial":identity.upper()},token=admin)
    assert quantity()==1
    equipment = next(e["id"] for e in api(root,token=admin)["equipment"] if e["serial"]==identity)
    record = {"equipmentId":equipment,"driverId":driver_id,"reason":"Integration test"}
    api(root+"/assignments",record,token=admin)
    expect_status(409,root+"/assignments",record,token=admin)
    expect_status(403,root,token=driver)
    assert quantity()==0
    assignment = next(a["id"] for a in api("/phone/equipment",token=driver) if a["equipmentId"]==equipment)
    path = f"/phone/equipment/{assignment}"
    confirm(path+"/return",driver,409)
    confirm(path+"/receipt",driver,400,photo=b"<svg/>")
    confirm(path+"/receipt",driver,204,photo=png(b"ssh"))
    expect_status(404,f"{root}/{assignment}/evidence/receipt",token=external)
    with urlopen(Request(BASE+"/api"+path+"/evidence/receipt",headers={"Authorization":"Bearer "+driver})) as evidence:
        assert "no-store" in evidence.headers["Cache-Control"]
        assert evidence.read().startswith(b"\xff\xd8")
    confirm(path+"/return",driver,204)
    confirm(path+"/return",driver,204)
    assert quantity()==1
    api(root+"/assignments",record,token=admin)
    latest = next(a["id"] for a in api("/phone/equipment",token=driver) if a["equipmentId"]==equipment)
    assert latest!=assignment
    confirm(f"/phone/equipment/{latest}/receipt",driver,204)
    confirm(f"/phone/equipment/{latest}/return",driver,204,condition="DAMAGED")
    assert quantity()==0
    expect_status(409,root+"/assignments",record,token=admin)
    print("Serialized issue, receipt, evidence privacy, idempotent return and damaged quarantine verified.")
