import datetime as dt
import json
import math
import os
import random
import sqlite3
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

FLEET = os.environ["FLEET_URL"]
TRACCAR = os.environ["TRACCAR_URL"]
OSMAND = os.environ["OSMAND_URL"]
RECONSTRUCTION = os.environ["RECONSTRUCTION_URL"]
KEY = os.environ["FLEET_DEVICE_SECRET"]
PASSWORD = os.environ["TRACCAR_PASSWORD"]


def request(url, data=None, headers=None, form=False, method=None):
    headers = dict(headers or {})
    if data is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded" if form else "application/json"
        data = (urllib.parse.urlencode(data) if form else json.dumps(data)).encode()
    with urllib.request.urlopen(urllib.request.Request(url, data, headers, method=method), timeout=12) as result:
        body = result.read()
        return json.loads(body) if body and "json" in result.headers.get("Content-Type", "") else None


def internal(path, data=None):
    return request(FLEET + "/internal/" + path, data, {"X-Fleet-Key": KEY})


def traccar_session():
    url = TRACCAR + "/api/session"
    email = "simulator@fleettrack.local"
    form = urllib.parse.urlencode({"email": email, "password": PASSWORD}).encode()

    def login():
        with urllib.request.urlopen(urllib.request.Request(url, form), timeout=10) as result:
            return {"Cookie": result.headers["Set-Cookie"].split(";", 1)[0]}

    try:
        return login()
    except urllib.error.HTTPError as error:
        if error.code not in {400, 401, 404}:
            raise
        request(TRACCAR + "/api/users", {"name": "FleetTrack Simulator", "email": email, "password": PASSWORD})
        return login()


def timestamp():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def bounded(options, key, default, low, high):
    try:
        value = float(options.get(key, default))
        return max(low, min(high, value)) if math.isfinite(value) else default
    except (ValueError, TypeError):
        return default


def meters(a, b):
    return math.hypot((b[0] - a[0]) * 111195, (b[1] - a[1]) * 66000)


class Vehicle:
    def __init__(self, number, route, generation=None):
        self.id = f"sim-{number:03}"
        self.generation = generation
        self.route = route
        self.index = 0
        self.offset = 0.0
        self.reported_offset = 0.0
        self.sample_number = 0
        self.internet_until = 0.0
        self.gps_until = 0.0
        self.gps = "UNKNOWN"

    def advance(self, step, drift=0):
        """Return the true fix, reported fix, heading and all crossed road vertices."""
        via = []
        while self.index < len(self.route) - 1:
            a, b = self.route[self.index:self.index + 2]
            length = meters(a, b)
            if self.offset + step < length:
                self.offset += step

                def point(offset):
                    fraction = offset / length
                    return tuple(start + (end - start) * fraction for start, end in zip(a, b))

                # Simulate GPS error along the road without crossing a curb or going backwards.
                self.reported_offset = min(length, max(self.reported_offset, self.offset + drift))
                heading = math.degrees(math.atan2((b[1] - a[1]) * 66000, (b[0] - a[0]) * 111195)) % 360
                return point(self.offset), point(self.reported_offset), heading, via
            step -= max(0, length - self.offset)
            self.offset = self.reported_offset = 0
            self.index += 1
            via.append(b)
        end = self.route[-1]
        return end, end, 0, via


class Simulator:
    def __init__(self):
        self.db = sqlite3.connect(os.getenv("STATE_DB", "simulator.sqlite"))
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS queue (
                sequence INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT NOT NULL, event TEXT NOT NULL UNIQUE,
                kind TEXT NOT NULL, body TEXT NOT NULL, due REAL NOT NULL, retries INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS queue_due ON queue(device,due);
            CREATE TABLE IF NOT EXISTS applied_cleanups (token TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS ground_truth (
                run TEXT NOT NULL, device TEXT NOT NULL, recorded_at TEXT NOT NULL,
                latitude REAL NOT NULL, longitude REAL NOT NULL, gps TEXT NOT NULL, online INTEGER NOT NULL,
                PRIMARY KEY (run,device,recorded_at)
            );
        """)
        self.vehicles = {}
        self.session = None
        self.run_id = uuid.uuid4().hex

    def cleanup(self, token):
        if not token or self.db.execute("SELECT 1 FROM applied_cleanups WHERE token=?", (token,)).fetchone():
            return
        devices = request(TRACCAR + "/api/devices", headers=self.session) or []
        for device in devices:
            unique_id = device.get("uniqueId", "")
            if (len(unique_id) == 7 and unique_id.startswith("sim-") and unique_id[4:].isdigit()
                    and device.get("name") == f"Dublin shuttle {int(unique_id[4:]):02}"
                    and not (device.get("attributes") or {}).get("fleetSimulatorGeneration")):
                request(TRACCAR + f"/api/devices/{device['id']}", headers=self.session, method="DELETE")
        with self.db:
            self.db.execute("DELETE FROM queue")
            self.db.execute("DELETE FROM ground_truth")
            self.db.execute("INSERT INTO applied_cleanups VALUES (?)", (token,))
        self.vehicles.clear()
        self.run_id = uuid.uuid4().hex
        print("Retired simulator devices and cleared simulator-only records.")

    def purge_pending(self):
        try:
            pending = internal("simulation-cleanup") or []
        except urllib.error.HTTPError as error:
            if error.code == 404:  # Previous backend during a rolling release.
                return
            raise
        if not pending:
            return
        devices = request(TRACCAR + "/api/devices", headers=self.session) or []
        by_id = {device["uniqueId"]: device for device in devices}
        for entry in pending:
            device = entry["id"]
            former = entry["retiring_generation"]
            if any(v.id == device and v.generation not in (former, None) for v in self.vehicles.values()):
                continue  # An outdated cleanup cannot clear a newer generation.
            self.vehicles = {n: v for n, v in self.vehicles.items() if v.id != device}
            with self.db:
                self.db.execute("DELETE FROM queue WHERE device=?", (device,))
                self.db.execute("DELETE FROM ground_truth WHERE device=?", (device,))
            match = by_id.get(device)
            if match:
                if match.get("name") != f"Dublin shuttle {int(device[4:]):02}":
                    print(f"{device} cleanup pending: Traccar device name does not match the simulator.")
                    continue
                tag = (match.get("attributes") or {}).get("fleetSimulatorGeneration")
                if tag != former and (tag or not entry["retiring_legacy"]):
                    print(f"{device} cleanup pending: Traccar reports a different simulator generation.")
                    continue
                try:
                    request(TRACCAR + f"/api/devices/{match['id']}", headers=self.session, method="DELETE")
                except urllib.error.HTTPError as error:
                    if error.code != 404:
                        raise
            internal(f"simulation-cleanup/{device}/complete", {"generation": entry["generation"]})

    def vehicle(self, number):
        if number not in self.vehicles:
            if self.session is None:
                self.session = traccar_session()
            path = request(RECONSTRUCTION + f"/demo/route?seed={number}")
            label = f"Dublin shuttle {number:02}"
            registration = internal("devices", {"id": f"sim-{number:03}", "label": label}) or {}
            vehicle = Vehicle(number, path, registration.get("generation"))
            devices = request(TRACCAR + "/api/devices", headers=self.session) or []
            existing = next((d for d in devices if d["uniqueId"] == vehicle.id), None)
            if existing is None:
                attributes = {"fleetSimulatorGeneration": vehicle.generation} if vehicle.generation else {}
                request(TRACCAR + "/api/devices",
                        {"name": label, "uniqueId": vehicle.id, "attributes": attributes}, self.session)
            else:
                tag = (existing.get("attributes") or {}).get("fleetSimulatorGeneration")
                if existing.get("name") != label or (tag != vehicle.generation
                        and (tag or not registration.get("legacy", False))):
                    raise ValueError(f"{vehicle.id} Traccar identity does not match the simulator")
            self.vehicles[number] = vehicle
        return self.vehicles[number]

    def enqueue(self, device, kind, body, due):
        event = str(uuid.uuid4())
        self.db.execute("INSERT INTO queue(device,event,kind,body,due) VALUES(?,?,?,?,?)",
                        (device, event, kind, json.dumps(body), due))

    def sample(self, vehicle, options, interval, now):
        probability = bounded(options, "failureProbability", .025, 0, 1)
        if now >= vehicle.internet_until and random.random() < probability:
            vehicle.internet_until = now + bounded(options, "internetFailureSeconds", 35, 1, 900)
        if now >= vehicle.gps_until and random.random() < probability:
            vehicle.gps_until = now + bounded(options, "gpsFailureSeconds", 22, 1, 900)
        online = now >= vehicle.internet_until
        noise = bounded(options, "noiseMeters", 4, 0, 200)
        gps = "LOST" if now < vehicle.gps_until else "DEGRADED" if noise >= 25 else "VALID"
        speed = random.uniform(20, 42) if random.random() > .08 else 0
        if vehicle.index == len(vehicle.route) - 1:
            speed = 0
        step = speed / 3.6 * interval
        (lat, lon), (fix_lat, fix_lon), heading, via = vehicle.advance(step, random.gauss(0, noise) if step else 0)
        vehicle.sample_number += 1
        recorded_at = timestamp()
        latency = bounded(options, "latencySeconds", 0, 0, 60)
        due = now + random.uniform(0, latency)
        with self.db:
            self.db.execute("INSERT INTO ground_truth VALUES(?,?,?,?,?,?,?)",
                            (self.run_id, vehicle.id, recorded_at, lat, lon, gps, online))
            if gps != vehicle.gps:
                self.enqueue(vehicle.id, "signal", {"recordedAt": recorded_at, "gpsStatus": gps, "generation": vehicle.generation}, due)
                vehicle.gps = gps
            if gps != "LOST":
                self.enqueue(vehicle.id, "position", {
                    "id": vehicle.id, "timestamp": recorded_at, "valid": 1,
                    **({"fleetSimulatorGeneration": vehicle.generation} if vehicle.generation else {}),
                    "lat": fix_lat, "lon": fix_lon,
                    "fleetRouteTrace": json.dumps({"run": self.run_id, "step": vehicle.sample_number,
                                                   "via": via}, separators=(",", ":")),
                    "speed": speed / 1.852, "bearing": round(heading, 2),
                    "accuracy": noise, "fleetRecovered": int(not online),
                }, due)

    def sync(self, vehicle, now, options):
        if now < vehicle.internet_until:
            return
        device = vehicle.id
        rows = self.db.execute("""
            SELECT sequence,event,kind,body,retries FROM queue
            WHERE device=? AND due<=? ORDER BY due,sequence LIMIT 50
            """, (device, now)).fetchall()
        for sequence, event, kind, body, retries in rows:
            try:
                payload = json.loads(body)
                if kind == "position":
                    payload.update(fleetEventId=event, fleetSequence=sequence)
                    request(OSMAND, payload, form=True)
                    if random.random() < bounded(options, "duplicateProbability", 0, 0, 1):
                        request(OSMAND, payload, form=True)
                else:
                    internal("signal", {**payload, "deviceId": device, "eventId": event})
            except OSError as error:
                print(f"{device} delivery pending: {error}")
            finally:
                delay = min(45, 2 ** min(retries, 6)) + random.random()
                with self.db:
                    self.db.execute("UPDATE queue SET due=?,retries=retries+1 WHERE event=?",
                                    (now + delay, event))
        pending = self.db.execute("""
            SELECT event FROM queue WHERE device=? AND retries>0 ORDER BY sequence LIMIT 200
            """, (device,)).fetchall()
        if pending:
            batch = {"deviceId": device, "eventIds": [row[0] for row in pending]}
            confirmed = internal("acks", batch) or []
            rejected = []
            try:
                # A terminal rejection is not a GPS confirmation. The backend
                # has quarantined it, so it must not block later acknowledgements.
                rejected = internal("rejections", batch) or []
            except urllib.error.HTTPError as error:
                if error.code != 404:
                    raise
                # A rolling deploy may not have installed the new endpoint yet.
            with self.db:
                self.db.executemany("DELETE FROM queue WHERE device=? AND event=?",
                                    ((device, event) for event in set(confirmed) | set(rejected)))
        empty = self.db.execute("SELECT 1 FROM queue WHERE device=? LIMIT 1", (device,)).fetchone() is None
        internal("heartbeat", {"deviceId": device, "synced": empty, "generation": vehicle.generation})

    def run(self):
        next_sample = 0.0
        previous = None
        while True:
            try:
                options = internal("simulation") or {}
                if self.session is None:
                    self.session = traccar_session()
                self.cleanup(options.get("cleanupToken"))
                self.purge_pending()
                state = options.get("state", "running")
                if state == "reset" and previous != state:
                    self.vehicles.clear()
                    self.run_id = uuid.uuid4().hex
                previous = state
                interval = bounded(options, "intervalSeconds", 4, 1, 60)
                vehicle_count = int(bounded(options, "vehicles", 3, 1, 100))
                samples = time.time() >= next_sample and state == "running"
                if samples:
                    next_sample = time.time() + interval
                for number in range(1, vehicle_count + 1):
                    try:
                        if samples:
                            vehicle = self.vehicle(number)
                            factor = bounded(options, "simulationSpeed", 1, .2, 5)
                            self.sample(vehicle, options, interval * factor, time.time())
                        if number in self.vehicles and state != "stopped":
                            self.sync(self.vehicles[number], time.time(), options)
                    except (OSError, ValueError) as error:
                        print(f"Vehicle {number}: {error}")
                        if isinstance(error, urllib.error.HTTPError) and error.code == 401:
                            self.session = None
            except (OSError, ValueError) as error:
                print(f"Simulator control unavailable: {error}")
                if isinstance(error, urllib.error.HTTPError) and error.code == 401:
                    self.session = None
            time.sleep(2)


if __name__ == "__main__":
    Simulator().run()
