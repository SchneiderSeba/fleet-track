"""Operational alerts regression. Requires opt-in, a disposable stack and psql."""
from datetime import datetime, timedelta, timezone
import os
import subprocess
from uuid import uuid4

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def check():
    if os.getenv("FLEET_TEST_OPERATIONAL_ALERTS") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_OPERATIONAL_ALERTS=1.")
    root = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    other = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
    prefix = "/admin/alerts"
    label = "alert-test-" + uuid4().hex[:12]
    trip = str(uuid4())
    start = datetime.now(timezone.utc).replace(microsecond=0)
    stamp = lambda seconds: (start + timedelta(seconds=seconds)).isoformat()

    def sql(statement):
        subprocess.run(["psql", "-X", "-v", "ON_ERROR_STOP=1", "-q", "-c", statement], check=True,
                       stdout=subprocess.DEVNULL)

    def evaluate(sec):
        sql(f"SELECT evaluate_operational_incidents('{stamp(sec)}');")

    def get(kind):
        return [i for i in api(prefix, token=root) if i["vehicleId"] == label and i["kind"] == kind]

    def heartbeat(sec):
        sql(f"""INSERT INTO device_heartbeat VALUES ('{label}',true,'{stamp(sec)}')
           ON CONFLICT (device_id) DO UPDATE SET received_at=excluded.received_at;""")

    def fix(sequence, sec, latitude):
        sql(f"""
          INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,received_at,point,speed_kmh,heading,provenance)
          VALUES ('{label}','fix-{sequence}',{sequence},'{stamp(sec)}','{stamp(sec)}',
            ST_SetSRID(ST_MakePoint(-6.265,{latitude}),4326),42,90,'CONFIRMED');
        """)

    expect_status(403, prefix, token=driver)
    expect_status(403, prefix+"/rules", token=driver)
    rules = {"offlineSeconds":45,"gpsLossSeconds":10,"deviationMeters":100,"deviationSeconds":20}
    expect_status(400, prefix+"/rules", {**rules,"offlineSeconds":1}, root, "PUT")
    api(prefix+"/rules", rules, root, method="PUT")
    assert api(prefix+"/rules", token=root) == rules
    assert api(prefix+"/rules", token=other)["gpsLossSeconds"] == 15
    sql(f"""INSERT INTO vehicles(organization_id,id,name) VALUES ('demo','{label}','{label}');
            INSERT INTO devices(id,organization_id,vehicle_id) VALUES ('{label}','demo','{label}');""")

    # Never-seen hardware is not an incident; a watched device stops sending.
    evaluate(0)
    assert not get("OFFLINE")
    heartbeat(0)
    fix(0,0,53.35)
    evaluate(44)
    assert not get("OFFLINE")
    evaluate(46)
    evaluate(50)
    incident, = get("OFFLINE")
    assert incident["lastValidAt"] and not incident["closedAt"]
    a = prefix+"/"+incident["id"]+"/acknowledge"
    expect_status(404, a, {}, other)
    expect_status(403, a, {}, driver)
    assert not any(i["id"] == incident["id"] for i in api(prefix, token=other))
    api(a, {}, root)
    first, = get("OFFLINE")
    api(a, {}, root)
    retry, = get("OFFLINE")
    assert first["acknowledgedBy"] == EMAIL and first["acknowledgedAt"] == retry["acknowledgedAt"]
    heartbeat(60)
    evaluate(60)
    recovered, = get("OFFLINE")
    assert recovered["id"] == incident["id"] and recovered["closedReason"] == "RECOVERED"
    assert recovered["acknowledgedAt"] == first["acknowledgedAt"]
    evaluate(110)
    assert len(get("OFFLINE")) == 2 and sum(i["closedAt"] is None for i in get("OFFLINE")) == 1

    # Valid heartbeat without a valid GPS fix can be a GPS incident, not an outage.
    heartbeat(120)
    sql(f"""INSERT INTO signal_events VALUES
        ('{label}','lost-one','{stamp(120)}','LOST'),('{label}','lost-repeat','{stamp(125)}','LOST');""")
    evaluate(127)
    assert not get("GPS_LOST")
    evaluate(131)
    loss, = get("GPS_LOST")
    assert not loss["closedAt"] and all(i["closedAt"] for i in get("OFFLINE"))
    evaluate(170)  # No contact is not proof that GPS recovered.
    waiting, = get("GPS_LOST")
    assert not waiting["closedAt"]
    # An out-of-order valid signal cannot clear a newer loss. A fresh fix can.
    sql(f"INSERT INTO signal_events VALUES ('{label}','late-valid','{stamp(119)}','VALID');")
    heartbeat(171)
    evaluate(171)
    assert not get("GPS_LOST")[0]["closedAt"]
    fix(1,172,53.35)
    evaluate(172)
    assert get("GPS_LOST")[0]["closedReason"] == "RECOVERED"

    # A single estimate/point or a transient deviation is insufficient.
    sql(f"""INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,
      instructions,planned_start,planned_arrival,started_at,vehicle_profile,planned_route)
      SELECT '{trip}','demo','{label}',id,'{label}','A','B','[]','','{stamp(180)}','{stamp(600)}','{stamp(180)}',
        'CAR',ST_GeomFromText('LINESTRING(-6.27 53.35,-6.26 53.35)',4326)
      FROM users WHERE email='{DRIVER_EMAIL}' AND organization_id='demo';""")
    heartbeat(180)
    fix(2,181,53.354)
    evaluate(183)
    assert not get("OFF_ROUTE")
    fix(3,190,53.35)
    evaluate(190)
    assert not get("OFF_ROUTE")
    fix(4,194,53.354)
    fix(5,205,53.354)
    fix(6,216,53.354)
    evaluate(216)
    evaluate(218)
    deviation, = get("OFF_ROUTE")
    assert deviation["tripId"] == trip and not deviation["closedAt"]
    evaluate(250)
    assert not get("OFF_ROUTE")[0]["closedAt"]  # Stale evidence leaves it open.
    heartbeat(253)
    fix(7,254,53.35)
    evaluate(254)
    assert get("OFF_ROUTE")[0]["closedReason"] == "RECOVERED"
    print("Operational alerts passed: thresholds, debouncing, recovery, idempotent acknowledgement, and org isolation.")


if __name__ == "__main__":
    check()
