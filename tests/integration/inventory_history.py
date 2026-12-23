"""Movement history filtering, exact cursor, legacy behavior, and tenant isolation."""
import os
from urllib.parse import urlencode

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def check():
    if os.getenv("FLEET_TEST_INVENTORY_HISTORY") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_INVENTORY_HISTORY=1.")
    root = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    other = api("/login", {"email": "inventory-history-external@fleettrack.local", "password": PASSWORD})["token"]
    path = "/admin/inventory"
    endpoint = path + "/movements/page"
    snapshot = api(path, token=root)
    target = next(l["id"] for l in snapshot["locations"] if l["name"] == "Older history fixture")
    assert len(snapshot["movements"]) == 100
    assert all(m["locationId"] != target for m in snapshot["movements"]), "legacy cap must hide older target records"
    assert api(path + "?includeMovements=false", token=root)["movements"] == []

    def page(token=root, **params):
        return api(endpoint + "?" + urlencode(params), token=token)

    expect_status(401, endpoint)
    expect_status(403, endpoint, token=driver)
    for invalid in ("limit=0", "limit=101", "locationId=-1", "beforeId=0", "beforeId=not-a-number"):
        expect_status(400, endpoint + "?" + invalid, token=root)
    assert page(other, locationId=target) == {"items": [], "nextBeforeId": None}
    assert [r["reason"] for r in page(other)["items"]] == ["private-other"]
    assert all(r["reason"] != "private-other" for r in page()["items"])

    first = page(locationId=target)
    assert len(first["items"]) == 25
    assert first["nextBeforeId"] == str(first["items"][-1]["id"])
    second = page(locationId=target, beforeId=first["nextBeforeId"])
    last = page(locationId=target, beforeId=second["nextBeforeId"])
    records = first["items"] + second["items"] + last["items"]
    assert len(second["items"]) == 25 and len(last["items"]) == 8
    assert last["nextBeforeId"] is None
    assert [m["reason"] for m in records] == [f"old-{i}" for i in range(58, 0, -1)]
    assert len({m["id"] for m in records}) == 58
    assert all(m["locationId"] == target for m in records)
    assert page(locationId=target, limit=58)["nextBeforeId"] is None
    # Insertion of a newer row cannot shift the next page of an existing traversal.
    item = next(i["id"] for i in snapshot["items"] if i["sku"] == "history-test")
    api(path + "/movements", {"itemId": item, "locationId": target, "kind": "ENTRY", "quantity": 1,
                              "reason": "new-during-paging"}, root)
    assert page(locationId=target, beforeId=first["nextBeforeId"]) == second
    assert page(locationId=target)["items"][0]["reason"] == "new-during-paging"
    print("Inventory history: old location rows, deterministic cursor, concurrent append, legacy cap, parameters and org isolation OK")


if __name__ == "__main__":
    check()
