"""Dispatch page, policy and closed revision checks on a disposable demo database."""
import os
import statistics
import subprocess
import time
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

if os.getenv("FLEET_TEST_TRIP_PAGING")!="1":
    raise SystemExit("Set FLEET_TEST_TRIP_PAGING=1 only on a disposable stack")

compose=os.getenv("FLEET_TEST_COMPOSE")=="1"
base=os.environ.get("FLEET_TEST_URL","http://localhost:3000")
prefix="trip-page-"+uuid4().hex[:8]
vehicle,second=prefix+"-van",prefix+"-car"
at="TIMESTAMPTZ '2025-02-01 09:00:00+00'"
active,closed,unrelated,shift=(str(uuid4()) for _ in range(4))


def sql(statement):
    command=["psql","-v","ON_ERROR_STOP=1","-qAt"]
    if compose:
        command=["docker","compose","exec","-T","postgres",*command,"-U","fleettrack","-d","fleettrack"]
    return subprocess.check_output(command,input=statement,text=True,timeout=30).strip()


sql(f"""
BEGIN;
INSERT INTO users(organization_id,email,password_hash,role)
SELECT 'demo','{prefix}@fleettrack.local',password_hash,'DRIVER'
FROM users WHERE email='driver@fleettrack.local';
INSERT INTO vehicles(organization_id,id,name) VALUES ('demo','{vehicle}','Paged van'),('demo','{second}','Paged car');
INSERT INTO devices(id,organization_id,vehicle_id) VALUES ('{vehicle}','demo','{vehicle}'),('{second}','demo','{second}');
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,arrived_at,vehicle_profile)
SELECT gen_random_uuid(),'demo','{vehicle}',u.id,'{prefix}-'||n,'Stop','[]'::jsonb,'Instructions',
    {at}+make_interval(hours=>n*2),{at}+make_interval(hours=>n*2)+interval '45 minutes',
    {at}+make_interval(hours=>n*2),{at}+make_interval(hours=>n*2)+interval '45 minutes','VAN'
FROM generate_series(0,359) n CROSS JOIN users u WHERE u.email='driver@fleettrack.local';
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,arrived_at,vehicle_profile)
SELECT '{closed}'::uuid,'demo','{vehicle}',id,'{vehicle}','{prefix}-closed','Stop','[]'::jsonb,'',
    {at}-interval '1 hour',{at}-interval '30 minutes',{at}-interval '1 hour',{at}-interval '30 minutes','VAN'
FROM users WHERE email='driver@fleettrack.local'
UNION ALL
SELECT '{unrelated}'::uuid,'demo','{second}',id,'{second}','{prefix}-other','Stop','[]'::jsonb,'',
    {at}-interval '1 hour',{at}-interval '30 minutes',{at}-interval '1 hour',{at}-interval '30 minutes','CAR'
FROM users WHERE email='{prefix}@fleettrack.local';
-- A separate fixture user makes the active trip independent of other integration tests.
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,vehicle_profile)
SELECT '{active}','demo','{second}',id,'{second}','{prefix}-active','Stop','[]'::jsonb,'',
    {at}-interval '2 hours',{at}-interval '1 hour',{at}-interval '2 hours','CAR'
FROM users WHERE email='{prefix}@fleettrack.local';
COMMIT;
""")

admin=api("/login",{"email":EMAIL,"password":PASSWORD})["token"]
driver=api("/login",{"email":DRIVER_EMAIL,"password":DRIVER_PASSWORD})["token"]
other=api("/login",{"email":prefix+"@fleettrack.local","password":DRIVER_PASSWORD})["token"]
driver_id=sql("SELECT id FROM users WHERE email='driver@fleettrack.local';")
other_id=sql(f"SELECT id FROM users WHERE email='{prefix}@fleettrack.local';")


def page(path,token,**params):
    return api(path+"?"+urlencode(params), token=token)


window={"from":"2025-02-01T08:00:00Z","to":"2025-03-03T09:00:00Z","status":"Arrived"}
params={**window,"limit":25,"driver":driver_id}
front=page("/admin/trips/page",admin,**params)
assert len(front["items"])==25 and front["next"] and all(row["lastFix"] is None for row in front["items"])
ids=[]
current=front
while True:
    ids.extend(row["assignment"]["id"] for row in current["items"])
    if not current["next"]:
        break
    cursor=current["next"]
    current=page("/admin/trips/page",admin,**params,before=cursor["plannedStart"],beforeId=cursor["id"])
assert len(ids)==len(set(ids))==361 and closed in ids and active not in ids and unrelated not in ids
tie=page("/admin/trips/page",admin,status="Arrived",limit=1,**{"from":"2025-02-01T08:00:00Z","to":"2025-02-01T08:30:00Z"})
second_tie=page("/admin/trips/page",admin,status="Arrived",limit=1,
    before=tie["next"]["plannedStart"],beforeId=tie["next"]["id"],
    **{"from":"2025-02-01T08:00:00Z","to":"2025-02-01T08:30:00Z"})
assert {tie["items"][0]["assignment"]["id"],second_tie["items"][0]["assignment"]["id"]}=={closed,unrelated}
assert [row["assignment"]["id"] for row in page("/admin/trips/active",admin,driver=other_id)]==[active]
assert active not in [row["assignment"]["id"] for row in page("/admin/trips/page",admin,driver=other_id)["items"]]
assert [row["id"] for row in api("/phone/trips/active",token=other)]==[active]
assert other_id in [str(item["id"]) for item in api("/admin/trips/drivers",token=admin)]
assert all(item["id"] not in (unrelated,active) for item in page("/phone/trips/page",driver,limit=5)["items"])
expect_status(404,f"/phone/trips/{unrelated}",token=driver)
expect_status(404,f"/phone/trips/{unrelated}/history-revision",token=driver)
expect_status(403,"/admin/trips/page",token=driver)
expect_status(400,"/admin/trips/page?limit=101",token=admin)
expect_status(400,"/admin/trips/page?status=other",token=admin)
expect_status(400,"/phone/trips/page?before=2025-01-01T00:00:00Z",token=driver)
if os.getenv("FLEET_TEST_CROSS_ORG"):
    external=api("/login",{"email":"external-admin@fleettrack.local","password":PASSWORD})["token"]
    assert not page("/admin/trips/page",external,driver=driver_id)["items"]
    expect_status(404,f"/admin/trips/{closed}",token=external)
    expect_status(404,f"/admin/trips/{closed}/history-revision",token=external)


def revision(trip=closed):
    return api(f"/admin/trips/{trip}/history-revision",token=admin)["revision"]


assert api(f"/admin/trips/{closed}/history-revision",token=admin)["closed"]
assert not api(f"/admin/trips/{active}/history-revision",token=admin)["closed"]
before,untouched=revision(),revision(unrelated)
sql(f"""
INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
SELECT '{vehicle}','page-fix-'||n,n,{at}-interval '1 hour'+make_interval(secs=>n),
    ST_SetSRID(ST_MakePoint(-6.27+n*.000001,53.35),4326),10,90,'RECOVERED'
FROM generate_series(0,1799) n;
""")
after=revision()
assert int(after)>int(before) and revision(unrelated)==untouched
history=api(f"/admin/trips/{closed}/history",token=admin)
assert len(history["points"])==1800 and history["revision"]["revision"]==after
assert api(f"/phone/trips/{closed}/history-revision",token=driver)["revision"]==after
sql(f"""
INSERT INTO work_shifts(id,organization_id,user_id,started_at,ended_at)
VALUES ('{shift}','demo',{driver_id},{at}-interval '1 hour',{at}-interval '35 minutes');
""")
assert int(revision())>int(after)
before=revision()
sql(f"UPDATE work_shifts SET ended_at={at}-interval '34 minutes' WHERE id='{shift}';")
assert int(revision())>int(before)
before=revision()
api(f"/admin/trips/{closed}/efficiency",{"plannedKm":3},admin,method="PUT")
assert int(revision())>int(before)
assert revision(unrelated)==untouched


def stats(path):
    sizes,latencies=[],[]
    for _ in range(16):
        start=time.perf_counter()
        with urlopen(Request(base+"/api"+path,headers={"Authorization":"Bearer "+admin}),timeout=10) as response:
            payload=response.read()
        latencies.append((time.perf_counter()-start)*1000)
        sizes.append(len(payload))
    return max(sizes),statistics.quantiles(latencies,n=100,method="inclusive")[94]


old_bytes,old_p95=stats("/admin/trips")
page_bytes,page_p95=stats("/admin/trips/page?"+urlencode(params))
history_bytes,history_p95=stats(f"/admin/trips/{closed}/history")
revision_bytes,revision_p95=stats(f"/admin/trips/{closed}/history-revision")
assert page_bytes<old_bytes/4 and revision_bytes<history_bytes/100
print("Trip pagination passed: 30 days, equal timestamps, pinned active, filters, policy, and late history revisions.")
print(f"Uncompressed bytes / p95 local ms: legacy list {old_bytes}/{old_p95:.2f}, page {page_bytes}/{page_p95:.2f}; "
      f"full route {history_bytes}/{history_p95:.2f}, revision {revision_bytes}/{revision_p95:.2f}.")
