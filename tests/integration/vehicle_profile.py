"""Vehicle profile regression. Never run on production; tests create synthetic vehicles, GPS and history."""
import datetime as dt
import os
import subprocess
import uuid
from concurrent.futures import ThreadPoolExecutor
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

def sql(statement):
    cli=["docker","compose","exec","-T","postgres","psql","-U","fleettrack","-d","fleettrack"] if os.getenv("FLEET_TEST_COMPOSE")=="1" else ["psql"]
    return subprocess.check_output(cli+["-v","ON_ERROR_STOP=1","-Atqc",statement],text=True).strip()

def put(path,body,token):
    return api(path,body,token,"PUT")

def test_vehicle_profile():
    admin=api("/login",{"email":EMAIL,"password":PASSWORD})["token"]
    driver=api("/login",{"email":DRIVER_EMAIL,"password":DRIVER_PASSWORD})["token"]
    external=api("/login",{"email":"external-admin@fleettrack.local","password":PASSWORD})["token"]
    vehicle="vehicle-profile-fixture"
    other="vehicle-profile-no-data"
    source="vehicle-profile-old-device"
    path=f"/admin/vehicles/{vehicle}/profile"
    other_path=f"/admin/vehicles/{other}/profile"
    for v in (vehicle,other,source):
        put(f"/admin/vehicles/{v}",{"name":v},admin)
    empty=api(path,token=admin)
    assert empty["technical"]["revision"]==0 and empty["currentOdometer"] is None and empty["plans"]==[],empty
    today=empty["today"]
    expect_status(404,path,token=external)
    expect_status(403,path,token=driver)
    expect_status(404,path+"/statistics",token=external)
    tech={"revision":0,"modelYear":2020,"vin":"VIN-TEST","fuelType":"Diesel","transmission":"Manual","engine":"2.2 L","consumptionLph":2.125,"notes":"Synthetic"}
    expect_status(400,path+"/technical",{**tech,"consumptionLph":0},admin,"PUT")
    expect_status(400,path+"/technical",{**tech,"consumptionLph":1.0001},admin,"PUT")
    expect_status(404,path+"/technical",tech,external,"PUT")
    put(path+"/technical",tech,admin);put(path+"/technical",tech,admin)
    expect_status(409,path+"/technical",{**tech,"fuelType":"Petrol"},admin,"PUT")
    result=api(path,token=admin)["technical"]; assert result["revision"]==1 and result["consumptionLph"]==2.125,result
    put(f"/admin/vehicles/{vehicle}",{"name":"Edited card","registration":"TEST-VEH","make":"Fixture","model":"X"},admin)
    result=api(path,token=admin)
    assert result["vehicle"]["name"]=="Edited card" and result["technical"]["consumptionLph"]==2.125

    # No stock mutation when an installation is recorded.
    moves=sql("SELECT count(*) FROM inventory_movements")
    part_id=str(uuid.uuid4());part_route=path+"/parts/"+part_id
    part={"installedOn":today,"name":"Oil filter","reference":"FILTER-123","quantity":2,"unit":"unit","notes":"Synthetic part"}
    expect_status(403,part_route,part,driver,"PUT")
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:put(part_route,part,admin),range(2)))
    expect_status(409,part_route,{**part,"quantity":3},admin,"PUT")
    expect_status(409,other_path+"/parts/"+part_id,part,admin,"PUT")
    assert len(api(path+"/parts",token=admin)["rows"])==1
    assert moves==sql("SELECT count(*) FROM inventory_movements")
    expect_status(404,path+"/parts",token=external)

    plan_id=str(uuid.uuid4());plan_route=path+"/maintenance/"+plan_id
    plan={"revision":0,"title":"Oil service","intervalDays":90,"intervalKm":1000,"nextDueOn":today,"nextDueKm":20000,"active":True}
    expect_status(400,plan_route,{**plan,"nextDueKm":None},admin,"PUT")
    put(plan_route,plan,admin);put(plan_route,plan,admin)
    row=api(path,token=admin)["plans"][0]; assert row["status"]=="DUE" and row["revision"]==1,row
    complete=plan_route+"/complete/"+str(uuid.uuid4())
    completion={"revision":1,"completedOn":today,"note":"Changed oil and filter","odometerReadingId":None}
    expect_status(409,complete,completion,admin,"PUT")

    odo_id=str(uuid.uuid4());odo_route=path+"/odometer/"+odo_id
    odometer={"readingOn":today,"kilometres":20500,"note":"Dashboard confirmed"}
    put(odo_route,odometer,admin);put(odo_route,odometer,admin)
    expect_status(409,odo_route,{**odometer,"kilometres":20501},admin,"PUT")
    expect_status(409,path+"/odometer/"+str(uuid.uuid4()),{**odometer,"kilometres":20499},admin,"PUT")
    expect_status(400,path+"/odometer/"+str(uuid.uuid4()),{**odometer,"readingOn":"9999-12-31"},admin,"PUT")
    assert api(path,token=admin)["plans"][0]["status"]=="OVERDUE"
    completion["odometerReadingId"]=odo_id
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:put(complete,completion,admin),range(2)))
    expect_status(409,complete,{**completion,"note":"Another service"},admin,"PUT")
    expect_status(409,plan_route+"/complete/"+str(uuid.uuid4()),completion,admin,"PUT")
    row=api(path,token=admin)["plans"][0]
    assert row["nextDueKm"]==21500 and row["status"]=="UPCOMING" and row["revision"]==2,row
    assert row["nextDueOn"]==(dt.date.fromisoformat(today)+dt.timedelta(days=90)).isoformat()
    put(path+"/odometer/"+str(uuid.uuid4()),{**odometer,"kilometres":20501},admin)
    put(complete,completion,admin) # historical retry after a newer reading
    history=api(path+"/maintenance-history",token=admin)["rows"]
    assert len(history)==1 and history[0]["odometerKm"]==20500 and history[0]["actorId"],history
    expect_status(404,path+"/maintenance-history",token=external)
    expect_status(409,f"/admin/vehicles/{vehicle}",token=admin,method="DELETE")
    # Pagination, preserving separate confirmed events.
    for i in range(25):
        put(path+"/parts/"+str(uuid.uuid4()),{**part,"name":f"Part {i}"},admin)
    first=api(path+"/parts?page=0",token=admin);second=api(path+"/parts?page=1",token=admin)
    assert len(first["rows"])==25 and first["hasNext"] and len(second["rows"])==1 and not second["hasNext"]
    assert not ({p["id"] for p in first["rows"]}&{p["id"] for p in second["rows"]})

    # Read data before seeding, and use the exact calendar windows reported by the backend.
    stats=api(path+"/statistics",token=admin)
    assert stats["timeZone"]=="Europe/Dublin"
    assert all(c["current"]["observedKm"] is None and c["previous"]["observedKm"] is None for c in stats["comparisons"]),stats
    assert all(c["current"]["observedKm"] is None for c in api(other_path+"/statistics",token=admin)["comparisons"])
    day=next(c for c in stats["comparisons"] if c["period"]=="DAY")
    now_from=lambda s:dt.datetime.fromisoformat(s)
    current=now_from(day["current"]["window"]["from"])
    previous=now_from(day["previous"]["window"]["from"])
    end=now_from(day["current"]["window"]["to"])
    if (end-current).total_seconds()>180:
        # Past linked phone positions must stay with historical vehicle, not its current standalone association.
        sql(f"""
          INSERT INTO devices(id,organization_id,vehicle_id) VALUES
            ('{vehicle}-gps','demo','{vehicle}'),('{source}-gps','demo','{source}');
          INSERT INTO phone_vehicle_links(device_id,organization_id,vehicle_id,driver_user_id,linked_at,unlinked_at)
          SELECT '{source}-gps','demo','{vehicle}',id,'{previous.isoformat()}'::timestamptz,
            '{previous.isoformat()}'::timestamptz+interval '40 seconds'
          FROM users WHERE email='{DRIVER_EMAIL}';
          INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance,speed_measured)
          SELECT '{source}-gps','old-'||s,s,'{previous.isoformat()}'::timestamptz+make_interval(secs=>s),ST_SetSRID(ST_MakePoint(-6.26,53.35),4326),0,0,'CONFIRMED',true
          FROM unnest(ARRAY[10,20]) s;
          INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance,speed_measured)
          SELECT '{vehicle}-gps','current-'||s,s,'{current.isoformat()}'::timestamptz+make_interval(secs=>s),ST_SetSRID(ST_MakePoint(lon,53.35),4326),speed,0,
              CASE WHEN s=20 THEN 'RECOVERED' ELSE 'CONFIRMED' END,known
          FROM (VALUES (10,-6.260,30,true),(20,-6.259,30,true),(30,-6.259,0,true),(40,-6.259,0,true),
              (90,-6.240,30,true),(100,-6.230,30,true),(110,-6.220,0,false),(120,-6.210,30,true),(130,-6.209,30,true)) f(s,lon,speed,known);
          INSERT INTO signal_events(device_id,event_id,recorded_at,gps_status)
          VALUES('{vehicle}-gps','signal-gap','{current.isoformat()}'::timestamptz+interval '95 seconds','LOST');
        """)
        day=next(c for c in api(path+"/statistics",token=admin)["comparisons"] if c["period"]=="DAY")
        assert day["current"]["classifiedIntervals"]==4 and day["current"]["skippedIntervals"]==4,day
        assert .12<day["current"]["observedKm"]<.15 and day["previous"]["observedKm"]==0,day
        assert day["changeKm"]==day["current"]["observedKm"] and day["changePercent"] is None,day
        source_day=next(c for c in api(f"/admin/vehicles/{source}/profile/statistics",token=admin)["comparisons"] if c["period"]=="DAY")
        assert source_day["previous"]["observedKm"] is None,source_day
    print("Vehicle profile: metadata, exact retries, actor/organization isolation, append-only service/part histories, no stock mutation, odometer gates and measured GPS comparison passed.")

if __name__=="__main__":
    if os.getenv("FLEET_TEST_VEHICLE_PROFILE")!="1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_VEHICLE_PROFILE=1.")
    test_vehicle_profile()
