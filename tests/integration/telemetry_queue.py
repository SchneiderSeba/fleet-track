"""Regression checks using synthetic events on a disposable FleetTrack stack."""
import datetime as dt
import json
import os
import subprocess
import time
import urllib.error
import urllib.request

if os.getenv("FLEET_TEST_TELEMETRY") != "1":
    raise SystemExit("Set FLEET_TEST_TELEMETRY=1 only on a disposable stack")

base = os.environ.get("FLEET_TEST_URL", "http://localhost:3000")
compose = os.getenv("FLEET_TEST_COMPOSE") == "1"
key = os.getenv("FLEET_DEVICE_SECRET", "fleettrack-local-device")
password = os.getenv("FLEET_TEST_PASSWORD", "fleettrack-demo")
a, b = "queue-fixture-a", "queue-fixture-b"
now = dt.datetime.now(dt.timezone.utc).isoformat()


def sql(statement):
    command = ["psql", "-v", "ON_ERROR_STOP=1", "-At"]
    if compose:
        command = ["docker", "compose", "exec", "-T", "postgres", *command, "-U", "fleettrack", "-d", "fleettrack"]
    return subprocess.check_output(command, input=statement, text=True, timeout=20).strip()


def request(path, body=None, admin=None, expected=200):
    headers = {"Content-Type": "application/json"}
    if path.startswith("/internal/"):
        headers["X-Fleet-Key"] = key
    if admin:
        headers["Authorization"] = "Bearer " + admin
    req = urllib.request.Request(base + path, json.dumps(body).encode() if body is not None else None, headers)
    try:
        with urllib.request.urlopen(req, timeout=8) as response:
            assert response.status == expected, (path, response.status, expected)
            raw = response.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as error:
        assert error.code == expected, (path, error.code, expected)


def position(event, **changes):
    return {"valid": True, "fixTime": now, "latitude": 53.35, "longitude": -6.27,
            "speed": 10, "course": 90, "attributes": {"fleetSequence": 11.0, "fleetEventId": event}, **changes}


def submit(device, event, expected=200, **changes):
    request("/internal/traccar", {"device": {"uniqueId": device}, "position": position(event, **changes)}, expected=expected)


def until(test, name, seconds=25):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if test():
            return
        time.sleep(.25)
    raise AssertionError(name)


def count(event):
    return int(sql(f"SELECT count(*) FROM gps_positions WHERE event_id='{event}';"))


def login(email):
    return request("/api/login", {"email": email, "password": password})["token"]


sql("""
INSERT INTO organizations VALUES ('integration-external','External fixture') ON CONFLICT DO NOTHING;
INSERT INTO users(organization_id,email,password_hash,role)
SELECT 'integration-external','external-admin@fleettrack.local',password_hash,'ADMIN'
FROM users WHERE email='admin@fleettrack.local' ON CONFLICT (email) DO UPDATE SET password_hash=excluded.password_hash;
INSERT INTO vehicles(organization_id,id,name) VALUES
('demo','queue-fixture-a','Queue test A'),('integration-external','queue-fixture-b','Queue test B') ON CONFLICT DO NOTHING;
INSERT INTO devices VALUES
('queue-fixture-a','demo','queue-fixture-a'),('queue-fixture-b','integration-external','queue-fixture-b') ON CONFLICT DO NOTHING;
DELETE FROM gps_positions WHERE device_id IN ('queue-fixture-a','queue-fixture-b');
DELETE FROM telemetry_inbox WHERE device_id IN ('queue-fixture-a','queue-fixture-b');
DROP TRIGGER IF EXISTS fixture_queue_transient ON gps_positions;
DROP FUNCTION IF EXISTS fixture_queue_transient();
""")

# A pre-V23 pending row follows the same validation, even without a Redis hint.
legacy = json.dumps(position("queue-legacy", fixTime="invalid fixture date"))
sql(f"INSERT INTO telemetry_inbox(device_id,event_id,payload) VALUES ('{a}','queue-legacy',$p${legacy}$p$);")
submit(a, "queue-ingress", fixTime="invalid fixture date")
submit(a, "queue-good-a")
submit(b, "queue-good-b")
until(lambda: count("queue-good-a") == count("queue-good-b") == 1, "both organizations advanced")
until(lambda: sql("SELECT count(*) FROM telemetry_inbox WHERE event_id='queue-legacy' AND rejected_at IS NOT NULL;") == "1",
      "legacy pending event quarantined")
assert request("/internal/acks", {"deviceId": a, "eventIds": ["queue-legacy", "queue-ingress", "queue-good-a"]}) == ["queue-good-a"]
assert sql("SELECT sequence FROM gps_positions WHERE event_id='queue-good-a';") == "11"
submit(a,"queue-no-speed",speed=0,attributes={"fleetEventId":"queue-no-speed","fleetSpeedMeasured":0.0})
submit(a,"queue-zero-speed",speed=0,attributes={"fleetEventId":"queue-zero-speed","fleetSpeedMeasured":1.0})
until(lambda: count("queue-no-speed") == count("queue-zero-speed") == 1, "speed source stored for both fixes")
assert sql("SELECT speed_measured FROM gps_positions WHERE event_id='queue-no-speed';") == "f"
assert sql("SELECT speed_measured FROM gps_positions WHERE event_id='queue-zero-speed';") == "t"
assert count("queue-ingress") == count("queue-legacy") == 0
assert set(request("/internal/rejections", {"deviceId": a, "eventIds": ["queue-legacy", "queue-ingress", "queue-good-a"]})) == {"queue-legacy", "queue-ingress"}
assert request("/internal/rejections", {"deviceId": b, "eventIds": ["queue-ingress"]}) == []

local, external = login("admin@fleettrack.local"), login("external-admin@fleettrack.local")
local_diag = request("/api/admin/telemetry/diagnostics", admin=local)
external_diag = request("/api/admin/telemetry/diagnostics", admin=external)
assert {d["eventId"] for d in local_diag if d["reason"] == "INVALID_TIMESTAMP"} >= {"queue-ingress", "queue-legacy"}
assert not {d["eventId"] for d in external_diag} & {"queue-ingress", "queue-legacy"}
assert all("payload" not in d for d in local_diag)

# Simulate a database retry in an isolated fixture without touching other devices.
sql("""
CREATE FUNCTION fixture_queue_transient() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.device_id='queue-fixture-a' AND NEW.event_id='queue-retry' THEN
      RAISE EXCEPTION 'synthetic retry fixture' USING ERRCODE='40001';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER fixture_queue_transient BEFORE INSERT ON gps_positions FOR EACH ROW EXECUTE FUNCTION fixture_queue_transient();
""")
try:
    submit(a, "queue-retry")
    submit(b, "queue-good-during-retry")
    until(lambda: sql("SELECT count(*) FROM telemetry_inbox WHERE event_id='queue-retry' AND attempts>0 AND failure_reason='PERSISTENCE_RETRY';") == "1",
          "retry metadata persisted")
    until(lambda: count("queue-good-during-retry") == 1, "the second fleet progressed during retry")
    assert request("/internal/acks", {"deviceId": a, "eventIds": ["queue-retry"]}) == []
    if os.getenv("FLEET_TEST_RESTART") == "1" and compose:
        subprocess.run(["docker", "compose", "restart", "backend"], check=True, timeout=30)
        def ready():
            try:
                return request("/actuator/health")["status"] == "UP"
            except (urllib.error.URLError, AssertionError, TimeoutError):
                return False
        until(ready, "backend restarted")
        assert sql("SELECT count(*) FROM telemetry_inbox WHERE event_id='queue-legacy' AND rejected_at IS NOT NULL;") == "1"
        assert sql("SELECT count(*) FROM telemetry_inbox WHERE event_id='queue-retry' AND attempts>0;") == "1"
finally:
    sql("DROP TRIGGER fixture_queue_transient ON gps_positions; DROP FUNCTION fixture_queue_transient();")
until(lambda: count("queue-retry") == 1, "failed position retried")
submit(a, "queue-retry")
assert count("queue-retry") == 1
assert request("/internal/acks", {"deviceId": a, "eventIds": ["queue-retry"]}) == ["queue-retry"]
print("Telemetry queue passed: two organizations, durable quarantine/retry, scoped diagnostics and no duplicate or false ACK.")
