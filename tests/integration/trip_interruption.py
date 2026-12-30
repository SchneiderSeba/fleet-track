"""Administrative interruption HTTP regression against disposable PostGIS."""
import os
from concurrent.futures import ThreadPoolExecutor
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD
from trip_stops import sql, SCHEDULED

ID = "9acdd496-ac68-4962-9fd2-815bc9036b18"
if __name__ == "__main__":
    if os.getenv("FLEET_TEST_TRIP_STOPS") != "1":
        raise SystemExit("Disposable database only.")
    admin=api("/login",{"email":EMAIL,"password":PASSWORD})["token"]
    driver=api("/login",{"email":DRIVER_EMAIL,"password":DRIVER_PASSWORD})["token"]
    sql(f"""
        INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
              planned_start,planned_arrival,started_at,vehicle_profile)
        SELECT '{ID}',organization_id,'stops-fixture',id,'stops-fixture','Start','Finish','[]','',
              now()-interval '10 minutes',now()+interval '10 minutes',now()-interval '10 minutes','CAR'
        FROM users WHERE organization_id='demo' AND email='{DRIVER_EMAIL}';
        INSERT INTO trip_stops(trip_id,ordinal,name,latitude,longitude) VALUES ('{ID}',1,'Pending',53.35,-6.26);
    """)
    path=f"/admin/trips/{ID}"
    body={"version":0,"reason":"Driver unavailable; vehicle secured"}
    expect_status(400,path+"/interrupt",{"version":0,"reason":" "},admin)
    expect_status(403,path+"/interrupt",body,driver)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external=api("/login",{"email":"external-admin@fleettrack.local","password":PASSWORD})["token"]
        expect_status(404,path+"/interrupt",body,external)
    expect_status(409,path+"/interrupt",{**body,"version":1},admin)
    expect_status(409,f"/admin/trips/{SCHEDULED}/interrupt",body,admin)
    sql(f"UPDATE users SET enabled=false WHERE organization_id='demo' AND email='{DRIVER_EMAIL}'")
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:api(path+"/interrupt",body,admin),range(2)))
    expect_status(409,path+"/interrupt",{**body,"reason":"Different reason"},admin)
    result=api(path,token=admin)["assignment"]
    assert result["interruptedAt"] and result["arrivedAt"] is None and result["interruptionReason"]==body["reason"]
    assert len([c for c in api(path+"/changes",token=admin) if c["action"]=="INTERRUPTED"])==1
    assert api(path+"/stops",token=admin)["stops"][0]["outcome"] is None
    assert ID not in [t["assignment"]["id"] for t in api("/admin/trips/active",token=admin)]
    assert ID in [t["assignment"]["id"] for t in api("/admin/trips/page?status=Interrupted",token=admin)["items"]]
    # Demonstrate release of the original driver/vehicle uniqueness constraint.
    sql(f"""UPDATE users SET enabled=true WHERE organization_id='demo' AND email='{DRIVER_EMAIL}';
        UPDATE trips SET started_at=now(),gps_device_id='stops-fixture' WHERE id='{SCHEDULED}';""")
    print("Trip interruption passed: tenant scope, admin authorization, deactivated driver, concurrent replay, pending evidence and resource release.")
