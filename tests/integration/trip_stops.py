"""Trip stop and ETA regression. Use only a disposable PostgreSQL backend."""
import os
import subprocess
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

ACTIVE = "6acdd496-ac68-4962-9fd2-815bc9036b18"
SCHEDULED = "6acdd496-ac68-4962-9fd2-815bc9036b19"
LEGACY = "7467a74f-1169-4906-a2a5-9a361bf9da1f"


def sql(statement):
    cli=["docker","compose","exec","-T","postgres","psql","-U","fleettrack","-d","fleettrack"] if os.getenv("FLEET_TEST_COMPOSE")=="1" else ["psql"]
    subprocess.run(cli+["-v","ON_ERROR_STOP=1","-qc",statement], check=True)


def test_geographical_eta(path, token):
    # The same metric corridor/advance/speed at 53.35 N and the equator.
    # A northbound geodesic makes the independently projected positions unambiguous.
    for latitude in (53.35, 0.0):
        for offset, advance, seconds, expected in (
                (64, 31, 10, True), (66, 31, 10, False),
                (0, 29, 10, False), (0, 74*10, 10, True), (0, 76*10, 10, False)):
            sql(f"""
                DELETE FROM gps_positions WHERE device_id='stops-fixture';
                WITH origin AS (SELECT ST_SetSRID(ST_MakePoint(-6.27,{latitude}),4326)::geography AS p)
                UPDATE trips SET planned_route=ST_MakeLine(p::geometry,ST_Project(p,1500,0)::geometry)
                FROM origin WHERE id='{ACTIVE}';
                WITH origin AS (SELECT ST_SetSRID(ST_MakePoint(-6.27,{latitude}),4326)::geography AS p)
                INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
                SELECT 'stops-fixture','metric-'||seq,seq,now()-make_interval(secs=>age),
                    ST_Project(ST_Project(p,distance,0),{offset},pi()/2)::geometry,
                    30,0,'CONFIRMED' FROM origin
                CROSS JOIN (VALUES (1,5+{seconds},100),(2,5,100+{advance})) s(seq,age,distance);
            """)
            progress=api(path,token=token)
            assert bool(progress["routeEta"]) == expected, (latitude,offset,advance,seconds,progress)
            assert bool(progress["validUntil"]) == expected, progress
    sql(f"""
        DELETE FROM gps_positions WHERE device_id='stops-fixture';
        UPDATE trips SET planned_route=ST_GeomFromText('LINESTRING(-6.27 53.35,-6.25 53.35)',4326)
        WHERE id='{ACTIVE}'
    """)


def test_stops():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    admin_path = f"/admin/trips/{SCHEDULED}/stops"
    driver_path = f"/phone/trips/{ACTIVE}/stops"
    stops = [{"name": "First", "latitude": 53.35, "longitude": -6.2688},
             {"name": "Second", "latitude": 53.35, "longitude": -6.26}]
    expect_status(400, admin_path, {"version": 0, "stops": [{**stops[0], "latitude": 91}]}, admin, "PUT")
    api(admin_path, {"version": 0, "stops": stops}, admin, "PUT")
    expect_status(409, admin_path, {"version": 0, "stops": []}, admin, "PUT")
    expect_status(409, f"/admin/trips/{ACTIVE}/stops", {"version": 0, "stops": []}, admin, "PUT")
    expect_status(403, admin_path, token=driver)
    assert [s["name"] for s in api(admin_path, token=admin)["stops"]] == ["First", "Second"]
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external_admin = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
        external_driver = api("/login", {"email": "external-driver@fleettrack.local", "password": DRIVER_PASSWORD})["token"]
        expect_status(404, admin_path, token=external_admin)
        expect_status(404, driver_path, token=external_driver)
        expect_status(404, driver_path+"/1", {"outcome": "VISITED"}, external_driver)
    arrival=f"/phone/trips/{ACTIVE}/arrive"
    expect_status(409,arrival,token=driver,method="POST")
    assert api(f"/phone/trips/{ACTIVE}",token=driver)["arrivedAt"] is None
    expect_status(409, f"/admin/trips/{ACTIVE}/stops/1/administrative-omission",{"reason":"Not closed"},admin)
    assert not api(driver_path, token=driver)["routeEta"]
    test_geographical_eta(driver_path,driver)
    sql("""
        INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
        SELECT 'stops-fixture','stop-fix-'||sec,sec,now()-make_interval(secs=>sec),ST_SetSRID(ST_MakePoint(lon,53.35),4326),
            30,90,'CONFIRMED' FROM (VALUES (15,-6.2698),(5,-6.2688)) s(sec,lon)
    """)
    progress = api(driver_path, token=driver)
    assert progress["routeEta"] and progress["validUntil"], progress
    assert progress["stops"][0]["nearbyUntil"] and progress["stops"][0]["outcome"] is None
    expect_status(400, driver_path+"/2", {"outcome": "SKIPPED", "reason": " "}, driver)
    api(driver_path+"/1", {"outcome": "VISITED"}, driver)
    api(driver_path+"/1", {"outcome": "VISITED"}, driver)
    expect_status(409, driver_path+"/1", {"outcome": "SKIPPED", "reason": "Changed"}, driver)
    expect_status(409,arrival,token=driver,method="POST")
    sql("UPDATE gps_positions SET recorded_at=recorded_at-interval '60 seconds' WHERE device_id='stops-fixture'")
    stale_active = api(driver_path, token=driver)
    assert stale_active["routeEta"] is None and stale_active["validUntil"] is None
    assert stale_active["stops"][1]["outcome"] is None
    skip={"outcome":"SKIPPED","reason":"Closed gate"}
    def arrive_once():
        try:
            api(arrival,token=driver,method="POST")
            return True
        except HTTPError as error:
            assert error.code==409,error
            return False
    # In PostgreSQL, arrival and the final resolution contend for the same trip row.
    with ThreadPoolExecutor(max_workers=2) as pool:
        a=pool.submit(arrive_once)
        b=pool.submit(api,driver_path+"/2",skip,driver)
        b.result()
        a.result()
    api(arrival,token=driver,method="POST")
    arrived=api(f"/phone/trips/{ACTIVE}",token=driver)["arrivedAt"]
    assert arrived
    api(arrival,token=driver,method="POST")
    api(driver_path+"/2",skip,driver)  # Lost response followed by trip completion.
    expect_status(409,driver_path+"/2",{"outcome":"VISITED"},driver)
    assert api(f"/phone/trips/{ACTIVE}",token=driver)["arrivedAt"]==arrived
    stale = api(driver_path, token=driver)
    assert stale["routeEta"] is None and stale["validUntil"] is None
    assert [s["outcome"] for s in stale["stops"]] == ["VISITED", "SKIPPED"]
    assert stale["stops"][1]["reason"] == "Closed gate"
    legacy=f"/admin/trips/{LEGACY}/stops"
    sql(f"INSERT INTO trip_stops(trip_id,ordinal,name,latitude,longitude) VALUES ('{LEGACY}',1,'Historical pending',53.35,-6.26)")
    before=api(f"/phone/trips/{LEGACY}",token=driver)["arrivedAt"]
    correction=legacy+"/1/administrative-omission"
    reason={"reason":"Historical record closed before the driver reported this stop"}
    expect_status(400,correction,{"reason":" "},admin)
    expect_status(403,correction,reason,driver)
    expect_status(409,f"/phone/trips/{LEGACY}/stops/1",{"outcome":"VISITED"},driver)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        expect_status(404,correction,reason,external_admin)
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:api(correction,reason,admin),range(2)))
    expect_status(409,correction,{"reason":"A different explanation"},admin)
    api(f"/phone/trips/{LEGACY}/arrive",token=driver,method="POST")
    assert api(f"/phone/trips/{LEGACY}",token=driver)["arrivedAt"]==before
    for route,token in [(legacy,admin),(f"/phone/trips/{LEGACY}/stops",driver)]:
        row=api(route,token=token)["stops"][0]
        assert row["outcome"] is None and row["resolvedAt"] is None and row["reason"] is None
        assert row["administrativeOmission"]["reason"]==reason["reason"] and row["administrativeOmission"]["recordedAt"]
    expect_status(409,f"/admin/trips/{ACTIVE}/stops/1/administrative-omission",reason,admin)
    print("Trip stops passed: scoped plan, GPS suggestion and stale fallback, arrival gate, concurrent closeout, idempotent retry, historical omission with unchanged original evidence.")


if __name__ == "__main__":
    if os.getenv("FLEET_TEST_TRIP_STOPS")!="1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_TRIP_STOPS=1.")
    test_stops()
