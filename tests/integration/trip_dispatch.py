"""Verify trip dispatch on a disposable stack with synthetic data."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import json
import os
from threading import Barrier
from urllib.error import HTTPError
from uuid import uuid4

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def login(email, password):
    return api("/login", {"email": email, "password": password})["token"]


def test_dispatch():
    tag = uuid4().hex
    admin = login(EMAIL, PASSWORD)
    driver = login(DRIVER_EMAIL, DRIVER_PASSWORD)
    password = "dispatch-fixture-only"
    admin_email, driver_email = [f"dispatch-{role}-{tag}@fleettrack.local" for role in ("admin", "driver")]
    for role, email in (("ADMIN", admin_email), ("DRIVER", driver_email)):
        api("/admin/users/new", {"email": email, "password": password, "role": role}, admin, method="PUT")
    dispatcher = login(admin_email, password)
    replacement = login(driver_email, password)
    people = {row["email"]: row["id"] for row in api("/admin/drivers", token=admin)}
    a, b = [f"dispatch-{tag}-{index}" for index in (1, 2)]
    for vehicle in (a, b):
        api(f"/admin/vehicles/{vehicle}", {"name": vehicle}, admin, method="PUT")
    # Future synthetic interval, separate from today’s integration fixtures.
    start = datetime.now(timezone.utc) + timedelta(days=30)
    hours = lambda n: (start + timedelta(hours=n)).isoformat()
    plan = {"vehicleId": a, "driverUserId": people[DRIVER_EMAIL], "origin": f"Depot {tag}", "destination": "Warehouse",
            "instructions": "Use bay 4", "stops": ["Bay 4"], "vehicleProfile": "TRUCK",
            "plannedRoute": [{"latitude": 53.34, "longitude": -6.31}, {"latitude": 53.34, "longitude": -6.3}],
            "plannedStart": hours(0), "plannedArrival": hours(2)}
    alternative = {**plan, "driverUserId": people[driver_email], "plannedStart": hours(1), "plannedArrival": hours(3)}

    def race(action1, action2):
        barrier = Barrier(2)

        def run(action):
            barrier.wait(timeout=5)
            try:
                return "ok", action()
            except HTTPError as error:
                return error.code, json.load(error).get("detail", "")

        with ThreadPoolExecutor(max_workers=2) as pool:
            one, two = (pool.submit(run, task) for task in (action1, action2))
            return one.result(), two.result()

    def create(values, token=admin):
        return api("/admin/trips", values, token)["id"]

    def read(trip, resource, token=admin):
        return api(f"/admin/trips/{trip}/{resource}", token=token)

    def edit(trip, version, values, token=admin):
        return api(f"/admin/trips/{trip}/plan", {"version": version, "plan": values}, token, method="PUT")

    def cancel(trip, version, token=admin):
        return api(f"/admin/trips/{trip}/cancel", {"version": version}, token)

    def assigned(token):
        return {row["id"]: row for row in api("/phone/trips", token=token)}

    def conflict(results, detail):
        assert sorted(str(code) for code, _ in results) == ["409", "ok"], results
        assert detail in next(value for code, value in results if code == 409), results
        return next(value for code, value in results if code == "ok")

    first = conflict(race(lambda: create(plan), lambda: create(alternative, dispatcher)),
                     "vehicle already has")
    original = read(first, "plan")
    original_plan = original["plan"]
    old_token, new_token = (driver, replacement) if original_plan["driverUserId"] == people[DRIVER_EMAIL] else (replacement, driver)
    assert first in assigned(old_token) and first not in assigned(new_token)
    assert original_plan["plannedRoute"] == plan["plannedRoute"]
    expect_status(409, "/admin/trips", {**original_plan, "vehicleId": b}, dispatcher)
    adjacent = create({**original_plan, "plannedStart": original_plan["plannedArrival"], "plannedArrival": hours(4)})
    moved = {**original_plan, "vehicleId": b,
             "driverUserId": people[DRIVER_EMAIL] if new_token == driver else people[driver_email],
             "origin": "New depot", "plannedStart": hours(5), "plannedArrival": hours(7)}
    edit(first, original["version"], moved, dispatcher)
    assert first not in assigned(old_token) and assigned(new_token)[first]["origin"] == "New depot"
    expect_status(409, f"/admin/trips/{first}/plan", original, admin, method="PUT")
    expect_status(409, f"/admin/trips/{first}/cancel", {"version": original["version"]}, admin)
    assert read(first, "changes")[0]["actor"] == admin_email
    current = read(first, "plan")
    assert current["version"] == original["version"] + 1 and current["plan"]["vehicleId"] == b
    # Race two reprogramming operations against the same vehicle, not just two inserts.
    other = create({**original_plan, "vehicleId": a, "plannedStart": hours(8), "plannedArrival": hours(10)})
    other_plan = read(other, "plan")
    reschedule_a = {**moved, "plannedStart": hours(11), "plannedArrival": hours(13)}
    reschedule_b = {**other_plan["plan"], "vehicleId": b, "plannedStart": hours(12), "plannedArrival": hours(14)}
    conflict(race(lambda: edit(first, current["version"], reschedule_a),
                  lambda: edit(other, other_plan["version"], reschedule_b, dispatcher)), "vehicle already has")

    cancel(first, read(first, "plan")["version"], dispatcher)
    changes = read(first, "changes")
    assert [row["action"] for row in changes[:2]] == ["CANCELLED", "UPDATED"]
    assert changes[0]["actor"] == admin_email and changes[0]["previous"]["cancelled_at"] is None
    assert changes[0]["current"]["cancelled_at"] and assigned(new_token)[first]["cancelledAt"]
    reassign_event = next(row for row in changes if row["current"]["origin"] == "New depot"
                          and row["previous"] and row["previous"]["origin"] != "New depot")
    assert reassign_event["current"]["vehicle_id"] == b and reassign_event["previous"]["vehicle_id"] == a
    assert any(row["assignment"]["id"] == first and row["assignment"]["cancelledAt"]
               for row in api("/admin/trips", token=admin))
    # Cancelled trips no longer block a reservation for the same resources and interval.
    cancelled_plan = changes[0]["current"]
    reusable = {**moved, "plannedStart": cancelled_plan["planned_start"], "plannedArrival": cancelled_plan["planned_arrival"]}
    # If the other reprogramming won, it cannot overlap this cancelled interval.
    replacement_trip = create(reusable)

    browser = str(uuid4())
    api(f"/phone/trackers/{browser}", {}, new_token)
    expect_status(404, f"/phone/trips/{first}/start", {"browser": browser}, new_token)
    api(f"/phone/trips/{replacement_trip}/start", {"browser": browser}, new_token)
    api(f"/phone/trips/{replacement_trip}/start", {"browser": browser}, new_token)
    expect_status(409, f"/admin/trips/{replacement_trip}/plan", {"version": 0, "plan": reusable}, admin, method="PUT")
    expect_status(409, f"/admin/trips/{replacement_trip}/cancel", {"version": 0}, admin)
    api(f"/phone/trips/{replacement_trip}/arrive", {}, new_token)
    expect_status(409, f"/admin/trips/{replacement_trip}/cancel", {"version": 0}, admin)
    expect_status(403, f"/admin/trips/{first}/changes", token=new_token)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external = login("external-admin@fleettrack.local", PASSWORD)
        expect_status(404, f"/admin/trips/{first}/changes", token=external)
        expect_status(404, f"/admin/trips/{adjacent}/plan", token=external)
        expect_status(404, f"/admin/trips/{adjacent}/plan", {"version": 0, "plan": plan}, external, method="PUT")
        expect_status(404, f"/admin/trips/{adjacent}/cancel", {"version": 0}, external)
    for remaining in (adjacent, other):
        cancel(remaining, read(remaining, "plan")["version"])
    print("Trip dispatch passed: concurrent assignments and reschedules, stale edits, boundaries, audit, cancellation, lifecycle and roles.")


if __name__ == "__main__":
    test_dispatch()
