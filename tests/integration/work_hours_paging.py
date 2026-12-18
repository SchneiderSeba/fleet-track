"""Bounded summaries, stable cursors, on-demand details, and role isolation."""
import os
from urllib.parse import urlencode

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_PASSWORD

FIRST = "aef01960-11e1-4c55-8188-000000000205"
SECOND = "aef01960-11e1-4c55-8188-000000000204"
PREFIX = FIRST[:-12]
SUMMARY_KEYS = {"id", "organization_id", "user_id", "gps_permission_denied", "closure_received_at",
    "started_at", "ended_at", "reviewed_at", "reviewed_by", "paid_at", "paid_by", "payment_reference",
    "driver_name", "declared_started_at", "declared_ended_at", "has_corrections", "seconds", "late_closure",
    "unusual_duration"}
CORRECTION_KEYS = {"id", "shift_id", "actor_id", "reason", "old_start", "old_end", "new_start", "new_end", "created_at"}


def page(scope, token, limit, cursor=None):
    query = {"limit": limit}
    if cursor:
        query.update(beforeAt=cursor["startedAt"], beforeId=cursor["id"])
    return api(f"/{scope}/work-hours/page?{urlencode(query)}", token=token)


def test_paging():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": "paging-driver@fleettrack.local", "password": DRIVER_PASSWORD})["token"]

    first = page("phone", driver, 1)
    while first["items"][0]["id"] != FIRST:
        assert first["next"]
        first = page("phone", driver, 1, first["next"])
    summary = first["items"][0]
    assert summary["has_corrections"] and summary["started_at"].endswith(".123456Z")
    assert set(summary) == SUMMARY_KEYS
    assert summary["paid_at"] is None and summary["reviewed_by"] is None
    assert set(first["next"]) == {"startedAt","id"}
    next_page = page("phone", driver, 1, first["next"])
    assert next_page["items"][0]["id"] == SECOND
    assert next_page["items"][0]["started_at"] == summary["started_at"]

    batch = page("phone", driver, 23)
    keys = []
    while True:
        assert len(batch["items"]) <= 23
        keys += [row["id"] for row in batch["items"] if row["id"].startswith(PREFIX)]
        if not batch["next"]:
            break
        batch = page("phone", driver, 23, batch["next"])
    assert len(keys) == len(set(keys)) == 205 and keys[:2] == [FIRST, SECOND]

    details = api(f"/phone/work-hours/{FIRST}/details", token=driver)
    assert details["corrections"][0]["reason"] == "Paging fixture"
    assert details["interruptions"][0]["seconds"] == 390
    assert set(details) == {"interruptions","corrections"}
    assert set(details["interruptions"][0]) == {"last_signal","resumed_at","seconds"}
    assert set(details["corrections"][0]) == CORRECTION_KEYS
    assert details["corrections"][0]["shift_id"] == FIRST
    assert api(f"/admin/work-hours/{FIRST}/details", token=admin) == details
    assert api(f"/phone/work-hours/{SECOND}/details", token=driver)["corrections"] == []
    legacy = api("/phone/work-hours", token=driver)
    assert len(legacy) == 200
    legacy_shift = next(row for row in legacy if row["id"] == FIRST)
    assert legacy_shift == {**summary,**details}

    expect_status(400, "/phone/work-hours/page?limit=101", token=driver)
    expect_status(400, "/phone/work-hours/page?beforeId=" + FIRST, token=driver)
    expect_status(400, "/phone/work-hours/page?beforeAt=invalid&beforeId=" + FIRST, token=driver)
    expect_status(403, f"/admin/work-hours/{FIRST}/details", token=driver)
    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external_admin = api("/login", {"email":"external-admin@fleettrack.local", "password":PASSWORD})["token"]
        external_driver = api("/login", {"email":"external-driver@fleettrack.local", "password":DRIVER_PASSWORD})["token"]
        for scope, token in [("admin",external_admin),("phone",external_driver)]:
            assert all(not row["id"].startswith(PREFIX) for row in page(scope,token,100)["items"])
            expect_status(404,f"/{scope}/work-hours/{FIRST}/details",token=token)
    print("Work hours paging passed: 205 fixtures, tied timestamps, partial details, invalid cursors and scoped access.")


if __name__ == "__main__":
    test_paging()
