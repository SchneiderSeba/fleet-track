"""Verify trip analytics, planned vs. recorded costs, and role isolation."""
import os

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

COMPLETE = "b85aaf1b-05a6-4675-8737-2e93e00bcd01"
PARTIAL = "b85aaf1b-05a6-4675-8737-2e93e00bcd02"
SCHEDULED = "b85aaf1b-05a6-4675-8737-2e93e00bcd03"
ACTIVE = "b85aaf1b-05a6-4675-8737-2e93e00bcd04"
MOTION = "b85aaf1b-05a6-4675-8737-2e93e00bcd05"
UNKNOWN = "7467a74f-1169-4906-a2a5-9a361bf9da1f"


def test_trip_efficiency():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    def history(trip, token=admin, scope="admin"):
        return api(f"/{scope}/trips/{trip}/history", token=token)["efficiency"]

    def save(trip, values):
        api(f"/admin/trips/{trip}/efficiency", values, admin, method="PUT")

    # Reset to unknown inputs so this test can be replayed against the same seeded test DB.
    for trip in (COMPLETE, PARTIAL, SCHEDULED):
        save(trip, {})
    complete = history(COMPLETE)
    assert 0.6 < complete["plannedKm"] < 0.75
    assert 0.06 < complete["measuredKm"] < 0.075
    assert not complete["distancePartial"]
    assert complete["plannedSeconds"] == 3600 and complete["actualSeconds"] == 90
    assert complete["plannedStops"] == 3 and complete["observedStops"] == 1
    assert complete["visits"] == {"planned": 3, "visited": 2, "skipped": 1, "pending": 0}
    assert complete["costs"]["recorded"]["workSeconds"] == 85
    assert complete["costs"]["recorded"]["totalEur"] is None
    assert complete["scheduleProgressPercent"] == 100

    amounts = {"plannedKm": "12.5", "estimatedFuelEur": "18.25", "estimatedTollsEur": "4.50",
               "estimatedHourlyEur": "20.25", "recordedFuelEur": "8.00", "recordedTollsEur": "0",
               "recordedHourlyEur": "36.00"}
    for trip in (COMPLETE, PARTIAL, SCHEDULED):
        save(trip, amounts)
    complete = history(COMPLETE)
    assert complete["plannedKm"] == 12.5
    assert complete["costs"]["estimated"]["totalEur"] == 43
    assert complete["costs"]["estimated"]["perKmEur"] == 3.44
    assert complete["costs"]["recorded"]["labourEur"] == 0.85
    assert complete["costs"]["recorded"]["totalEur"] == 8.85
    assert complete["costs"]["recorded"]["perKmEur"] > 120

    partial = history(PARTIAL)
    assert partial["visits"] is None and partial["plannedStops"] is None
    assert partial["distancePartial"] and 0.06 < partial["measuredKm"] < 0.075, partial
    assert 3.8 < partial["reconstructedKm"] < 4.1
    unknown = history(UNKNOWN)
    assert unknown["distancePartial"] and unknown["reconstructedKm"] is None
    assert partial["costs"]["recorded"]["totalEur"] == 8.90
    assert partial["costs"]["recorded"]["perKmEur"] is None

    upcoming = history(SCHEDULED)
    assert upcoming["scheduleProgressPercent"] == 0
    assert upcoming["actualSeconds"] is None and upcoming["observedStops"] is None
    assert upcoming["visits"] == {"planned": 1, "visited": 0, "skipped": 0, "pending": 1}
    assert upcoming["costs"]["recorded"]["totalEur"] is None
    save(SCHEDULED, {**amounts, "plannedKm": "0"})
    assert history(SCHEDULED)["costs"]["estimated"]["perKmEur"] is None

    own = history(COMPLETE, driver, "phone")
    assert own["scheduleProgressPercent"] == 100 and own["plannedKm"] == 12.5
    assert own["visits"] == complete["visits"] and own["observedStops"] == 1
    assert "costs" not in own
    active = history(ACTIVE, driver, "phone")
    assert 32 <= active["scheduleProgressPercent"] < 100 and active["actualSeconds"] >= 1200
    assert active["visits"] is None and active["plannedStops"] is None
    assert active["measuredKm"] is None and "costs" not in active
    motion_history = api(f"/admin/trips/{MOTION}/history",token=admin)
    assert motion_history["motion"] == {"movingSeconds":10,"stoppedSeconds":10,
        "transitionSeconds":25,"unknownSpeedSeconds":20}, motion_history["motion"]
    assert motion_history["movingSeconds"] == 10 and motion_history["unknownSeconds"] == 40
    assert motion_history["points"][3]["speed"] is None and motion_history["points"][4]["speed"] == 0
    assert motion_history["efficiency"]["distancePartial"] and motion_history["efficiency"]["measuredKm"] > 0
    assert motion_history["efficiency"]["observedStops"] == 0
    assert any(row["late_closure"] and row["unusual_duration"] for row in api("/phone/work-hours",token=driver))
    path = f"/admin/trips/{COMPLETE}/efficiency"
    expect_status(403, path, amounts, driver, method="PUT")
    expect_status(400, path, {"recordedTollsEur": -1}, admin, method="PUT")
    expect_status(400, path, {"estimatedFuelEur": 0.001}, admin, method="PUT")
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external_admin = api("/login", {"email":"external-admin@fleettrack.local", "password":PASSWORD})["token"]
        external_driver = api("/login", {"email":"external-driver@fleettrack.local", "password":DRIVER_PASSWORD})["token"]
        expect_status(404, path, amounts, external_admin, method="PUT")
        expect_status(404, f"/admin/trips/{COMPLETE}/history", token=external_admin)
        expect_status(404, f"/phone/trips/{COMPLETE}/history", token=external_driver)
    print("Trip efficiency passed: measured vs. partial distance, structured visits vs. GPS stops, labour, costs, progress and isolation.")


if __name__ == "__main__":
    test_trip_efficiency()
