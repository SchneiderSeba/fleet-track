"""Integration check for bounded reconstruction work. Run only on a disposable stack."""
import os
import subprocess
import time
from uuid import uuid4

if os.getenv("FLEET_TEST_INCREMENTAL_RECONSTRUCTION") != "1":
    raise SystemExit("Set FLEET_TEST_INCREMENTAL_RECONSTRUCTION=1 only on a disposable stack")

compose = os.getenv("FLEET_TEST_COMPOSE") == "1"
suffix = uuid4().hex[:8]
main, legacy, archive = (f"recon-{kind}-{suffix}" for kind in ("trip", "legacy", "backfill"))
at = "TIMESTAMPTZ '2026-01-01 10:00:00+00'"
archived = '{"status":"RECONSTRUCTED","positions":[[53.35,-6.27],[53.351,-6.269]]}'


def sql(statement):
    command = ["psql", "-v", "ON_ERROR_STOP=1", "-qAt"]
    if compose:
        command = ["docker", "compose", "exec", "-T", "postgres", *command, "-U", "fleettrack", "-d", "fleettrack"]
    return subprocess.check_output(command, input=statement, text=True, timeout=20).strip()


def until(predicate, description, timeout=35):
    start = time.monotonic()
    while time.monotonic() - start < timeout:
        if predicate():
            return time.monotonic() - start
        time.sleep(0.35)
    raise AssertionError(description)


def fix(device, event, second):
    return f"""
        INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
        VALUES ('{device}','{event}',{second},{at}+make_interval(secs=>{second}),
            ST_SetSRID(ST_MakePoint(-6.27+{second}*0.000002,53.35),4326),10,90,'CONFIRMED')
        ON CONFLICT DO NOTHING;
    """


def count(table, device, clause="true"):
    return int(sql(f"SELECT count(*) FROM {table} WHERE device_id='{device}' AND ({clause});"))


sql(f"""
INSERT INTO vehicles(organization_id,id,name) VALUES
    ('demo','{main}','Reconstruction fixture'),('demo','{legacy}','Legacy fixture'),('demo','{archive}','Backfill fixture');
INSERT INTO devices(id,organization_id,vehicle_id)
SELECT id,organization_id,id FROM vehicles WHERE id IN ('{main}','{legacy}','{archive}');
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,arrived_at,vehicle_profile)
SELECT '{uuid4()}','demo','{main}',id,'{main}','Origin','Destination','[]','',
    {at},{at}+interval '10 minutes',{at},{at}+interval '10 minutes','VAN'
FROM users WHERE email='driver@fleettrack.local';
{fix(main, 'begin', 0)}
{fix(main, 'end', 180)}
""")
latency = until(lambda: count("reconstruction_attempts", main, "active AND road_profile='VAN'")==1,
                "append should create a profiled gap from only the adjacent anchors")
sql(f"""
UPDATE reconstruction_attempts SET status='RECONSTRUCTED',result='{archived}'::jsonb
WHERE device_id='{main}' AND active;
{fix(main, 'late', 60)}
""")
until(lambda: count("reconstruction_attempts", main, "active")==2, "late point should split the old gap")
assert count("reconstruction_attempts", main, f"NOT active AND status='SUPERSEDED' AND result='{archived}'::jsonb")==1
assert count("reconstruction_attempts", main, f"""active AND (
    (start_at={at} AND end_at={at}+interval '60 seconds') OR
    (start_at={at}+interval '60 seconds' AND end_at={at}+interval '180 seconds'))""")==2
sql(f"{fix(main, 'late', 60)} BEGIN; {fix(main, 'rollback', 70)} ROLLBACK;")
assert count("gps_positions", main, "event_id='rollback'")==0
assert count("reconstruction_work", main, f"anchor_at={at}+interval '70 seconds'")==0
assert count("reconstruction_attempts", main)==3

sql(f"""
{fix(legacy, 'legacy-begin', 0)}
{fix(legacy, 'legacy-end', 25)}
INSERT INTO device_heartbeat(device_id,synced) VALUES ('{legacy}',false);
INSERT INTO signal_events(device_id,event_id,recorded_at,gps_status) VALUES
    ('{legacy}','lost',{at}+interval '10 seconds','LOST'),('{legacy}','valid',{at}+interval '25 seconds','VALID');
""")
until(lambda: count("reconstruction_sync_work", legacy)>0, "legacy loss must defer until the device syncs")
assert count("reconstruction_attempts", legacy)==0
sql(f"UPDATE device_heartbeat SET synced=true WHERE device_id='{legacy}';")
until(lambda: count("reconstruction_attempts", legacy, "active AND road_profile IS NULL")==1,
      "sync should wake the nearby explicit loss")
until(lambda: count("reconstruction_sync_work", legacy)==0, "deferred jobs should drain")

sql(f"""
BEGIN;
INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
SELECT '{archive}','archived-'||n,n,{at}+make_interval(secs=>n),
       ST_SetSRID(ST_MakePoint(-6.27,53.35),4326),1,0,'CONFIRMED'
FROM generate_series(0,419) n;
DELETE FROM reconstruction_work WHERE device_id='{archive}';
INSERT INTO reconstruction_backfill(device_id,through_at) VALUES ('{archive}',{at}+interval '419 seconds');
COMMIT;
""")
until(lambda: count("reconstruction_backfill", archive)==0, "backfill should advance through multiple pages", 100)
until(lambda: count("reconstruction_work", archive)==0, "historical queue should drain")
assert count("reconstruction_attempts", archive)==0
assert count("reconstruction_attempts", main)==3
print(f"Incremental reconstruction passed: neighboring split, archived result, deduplication, rollback, sync, and batched backfill. First profiled gap in {latency:.2f}s.")
