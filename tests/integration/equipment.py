"""Run against the disposable FleetTrack stack with trip_organizations.sql loaded."""
import os
import uuid
from concurrent.futures import ThreadPoolExecutor
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from phone_gps import account_revision, api, expect_status, BASE, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD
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

    # Recover a serial from a deactivated driver, including one never acknowledged.
    recovery_email = "recovery-"+identity+"@example.invalid"
    recovery_password = "Synthetic-driver-"+identity
    api("/admin/users/new", {"email":recovery_email,"password":recovery_password,"role":"DRIVER","name":"Recovery fixture"},admin,"PUT")
    recovery_driver = api("/login", {"email":recovery_email,"password":recovery_password})["token"]
    recovery_id = next(u["id"] for u in api("/admin/users",token=admin) if u["email"]==recovery_email)
    serial = identity+"-recovery"
    api(root,{**registration,"serial":serial},token=admin)
    recovery_equipment = next(e["id"] for e in api(root,token=admin)["equipment"] if e["serial"]==serial)
    api(root+"/assignments",{"equipmentId":recovery_equipment,"driverId":recovery_id,"reason":"New issue"},token=admin)
    pending = next(a for a in api("/phone/equipment",token=recovery_driver) if a["equipmentId"]==recovery_equipment)
    assert quantity()==0 and pending["receivedAt"] is None
    recovery_path = f"{root}/{pending['id']}/recover"
    valid = {"condition":"WORN","reason":"Physical serial returned to depot"}
    expect_status(400,recovery_path,{**valid,"reason":" "},admin)
    expect_status(400,recovery_path,{**valid,"condition":"UNKNOWN"},admin)
    expect_status(403,recovery_path,valid,recovery_driver)
    expect_status(404,recovery_path,valid,external)
    api(f"/admin/users/{recovery_id}",{"email":recovery_email,"role":"DRIVER","enabled":False,
        "accountRevision":account_revision(recovery_id,admin)},admin,"PUT")
    expect_status(401,"/login",{"email":recovery_email,"password":recovery_password})
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:api(recovery_path,valid,admin),range(2)))
    closed = next(a for a in api(root,token=admin)["assignments"] if a["id"]==pending["id"])
    actor = next(u["id"] for u in api("/admin/users",token=admin) if u["email"]==EMAIL)
    assert closed["returnedAt"] and closed["receivedAt"] is None and closed["recoveredBy"]==actor
    assert closed["recoveryReason"]==valid["reason"] and closed["returnCondition"]=="WORN"
    assert closed["issuedAt"]==pending["issuedAt"] and closed["issueReason"]==pending["issueReason"]
    assert quantity()==1
    expect_status(409,recovery_path,{**valid,"condition":"DAMAGED"},admin)
    assert not next(u["enabled"] for u in api("/admin/users",token=admin) if u["id"]==recovery_id)
    # Both driver/admin can initiate a return, but only one transaction restores stock.
    api(root+"/assignments",{"equipmentId":recovery_equipment,"driverId":driver_id,"reason":"Second issue"},token=admin)
    assignment = next(a for a in api("/phone/equipment",token=driver) if a["equipmentId"]==recovery_equipment and not a["returnedAt"])
    confirm(f"/phone/equipment/{assignment['id']}/receipt",driver,204)
    damaged = {"condition":"DAMAGED","reason":"Serial physically returned with damage"}
    damaged_path = f"{root}/{assignment['id']}/recover"
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:api(damaged_path,damaged,admin),range(2)))
    confirmed = next(a for a in api(root,token=admin)["assignments"] if a["id"]==assignment["id"])
    assert confirmed["receivedAt"] and confirmed["returnedAt"] and confirmed["returnCondition"]=="DAMAGED"
    confirm(f"/phone/equipment/{assignment['id']}/return",driver,409)
    assert quantity()==0
    assert not next(e["available"] for e in api(root,token=admin)["equipment"] if e["id"]==recovery_equipment)
    print("Administrative recovery passed: inactive access, pending receipt, exact concurrent retry, immutable history, damaged quarantine, organization boundary.")
