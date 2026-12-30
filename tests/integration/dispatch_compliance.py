"""Org-scoped assignment compliance HTTP regression; disposable database only."""
import os
from datetime import datetime, timedelta, timezone
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD
from trip_stops import sql

if __name__ == "__main__":
    if os.getenv("FLEET_TEST_TRIP_STOPS")!="1":
        raise SystemExit("Use only a disposable database.")
    admin=api("/login",{"email":EMAIL,"password":PASSWORD})["token"]
    driver=api("/login",{"email":DRIVER_EMAIL,"password":DRIVER_PASSWORD})["token"]
    driver_id=next(row["id"] for row in api("/admin/drivers",token=admin) if row["email"]==DRIVER_EMAIL)
    when=datetime.now(timezone.utc)+timedelta(days=2)
    through=(when+timedelta(hours=1)).date()
    sql("INSERT INTO vehicles(organization_id,id,name) VALUES ('demo','compliance-fixture','Compliance synthetic vehicle')")
    plan={"vehicleId":"compliance-fixture","driverUserId":driver_id,"origin":"A","destination":"B","stops":[],
          "instructions":"","plannedStart":when.isoformat(),"plannedArrival":(when+timedelta(hours=1)).isoformat(),
          "vehicleProfile":"CAR","plannedRoute":[]}
    endpoint="/admin/dispatch-compliance"
    probe="/admin/trips/compliance"
    assert api(endpoint,token=admin)=={"expired":"OFF","unknown":"OFF"}
    assert api(probe,plan,admin)["issues"]==[]
    expect_status(403,endpoint,token=driver)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external=api("/login",{"email":"external-admin@fleettrack.local","password":PASSWORD})["token"]
        expect_status(404,probe,plan,external)
    expect_status(400,endpoint,{"expired":"BAD","unknown":"OFF"},admin,"PUT")
    api(endpoint,{"expired":"BLOCK","unknown":"WARN"},admin,"PUT")
    result=api(probe,plan,admin)
    assert result["requiredThrough"]==str(through)
    assert all(i["state"]=="MISSING" for i in result["issues"]) and len(result["issues"])==2
    expect_status(409,"/admin/trips",plan,admin)
    sql(f"""INSERT INTO fleet_records(organization_id,id,user_id,kind,title,expires_on)
          VALUES ('demo','b0322e64-4fa2-4c7f-97da-8d16fae5f124',{driver_id},'LICENSE','Synthetic licence','{through}');
          INSERT INTO fleet_records(organization_id,id,vehicle_id,kind,title)
          VALUES ('demo','b0322e64-4fa2-4c7f-97da-8d16fae5f125','compliance-fixture','PERMIT','Synthetic permit');""")
    result=api(probe,plan,admin)
    assert len(result["issues"])==1 and result["issues"][0]["state"]=="UNKNOWN_EXPIRY",result
    ack=result["acknowledgement"]
    sql(f"UPDATE fleet_records SET expires_on='{through-timedelta(days=1)}' WHERE id='b0322e64-4fa2-4c7f-97da-8d16fae5f124'")
    result=api(probe,plan,admin)
    assert any(i["mode"]=="BLOCK" for i in result["issues"]),result
    expect_status(409,"/admin/trips",{**plan,"complianceAcknowledgement":ack},admin)
    sql(f"UPDATE fleet_records SET expires_on='{through}' WHERE id='b0322e64-4fa2-4c7f-97da-8d16fae5f124'")
    result=api(probe,plan,admin)
    created=api("/admin/trips",{**plan,"complianceAcknowledgement":result["acknowledgement"]},admin)["id"]
    edit={"version":0,"plan":plan}
    expect_status(409,f"/admin/trips/{created}/plan",edit,admin,"PUT")
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        assert api(endpoint,token=external)=={"expired":"OFF","unknown":"OFF"}
    api(endpoint,{"expired":"BLOCK","unknown":"BLOCK"},admin,"PUT")
    expect_status(409,f"/admin/trips/{created}/plan",{"version":0,"plan":{**plan,"complianceAcknowledgement":result["acknowledgement"]}},admin,"PUT")
    api(endpoint,{"expired":"OFF","unknown":"OFF"},admin,"PUT")
    api(f"/admin/trips/{created}/plan",edit,admin,"PUT")
    print("Dispatch compliance passed: organization scope, default OFF, expiry inclusive boundary, unknown/missing, warn acknowledgement, create/edit block.")
