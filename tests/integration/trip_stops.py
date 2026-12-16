"""Trip stop and ETA regression. Use only a disposable PostgreSQL backend."""
import os
import subprocess
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

ACTIVE = "ab765063-ff37-4821-8f72-2e29580bb2bf"
SCHEDULED = "ab765063-ff37-4821-8f72-2e29580bb2be"


def sql(statement):
    subprocess.run(["psql", "-v", "ON_ERROR_STOP=1", "-qc", statement], check=True)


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
    assert not api(driver_path, token=driver)["routeEta"]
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
    api(driver_path+"/2", {"outcome": "SKIPPED", "reason": "Closed gate"}, driver)
    sql("UPDATE gps_positions SET recorded_at=recorded_at-interval '60 seconds' WHERE device_id='stops-fixture'")
    stale = api(driver_path, token=driver)
    assert stale["routeEta"] is None and stale["validUntil"] is None
    assert [s["outcome"] for s in stale["stops"]] == ["VISITED", "SKIPPED"]
    assert stale["stops"][1]["reason"] == "Closed gate"
    print("Trip stops passed: scoped plan, stale-version rejection, GPS suggestion, visit/skip, route ETA and stale fallback.")


if __name__ == "__main__":
    test_stops()
