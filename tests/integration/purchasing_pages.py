"""Purchased orders: filter before limit, exact counts, stable keyset, receipt and isolation."""
import os
from urllib.parse import urlencode
from uuid import uuid4
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def check():
    if os.getenv("FLEET_TEST_PURCHASING_PAGES") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_PURCHASING_PAGES=1.")
    root = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    other = api("/login", {"email": "purchase-page-external@fleettrack.local", "password": PASSWORD})["token"]
    endpoint = "/admin/purchasing/orders/page"
    prefix = "/admin/purchasing"
    opts = api(prefix+"/options", token=root)
    alpha = next(x["id"] for x in opts["suppliers"] if x["name"] == "Pages Alpha")
    beta = next(x["id"] for x in opts["suppliers"] if x["name"] == "Pages Beta")
    item = next(x["id"] for x in opts["items"] if x["name"] == "Paged purchase filter fixture")
    loc = next(x["id"] for x in opts["locations"] if x["name"] == "Pages depot")

    def page(token=root, **params):
        return api(endpoint+"?"+urlencode({"search":"pages-sku", **params}), token=token)

    expect_status(401, endpoint)
    expect_status(403, endpoint, token=driver)
    for invalid in ("limit=0", "limit=101", "status=closed", "supplierId=0", "beforeId=0",
                    "from=2030-01-03&to=2030-01-01", "from=not-date", "beforeId=not-a-number", "search="+"x"*121):
        expect_status(400, endpoint+"?"+invalid, token=root)
    assert page(other)["totalCount"] == 1
    assert page(other, supplierId=alpha)["items"] == []
    first = page(status="pending")
    assert len(first["items"]) == 25
    assert (first["totalCount"],first["pendingCount"],first["receivedCount"]) == (215,215,12)
    assert first["nextBeforeId"] == str(first["items"][-1]["id"])
    ids = [r["id"] for r in first["items"]]
    cursor = first["nextBeforeId"]
    while cursor:
        current = page(status="pending",beforeId=cursor)
        ids.extend(r["id"] for r in current["items"])
        assert current["totalCount"] == 215
        cursor = current["nextBeforeId"]
    assert len(ids) == len(set(ids)) == 215 and ids == sorted(ids,reverse=True)
    oldest = ids[-1]
    assert oldest not in [r["id"] for r in api(prefix+"/orders",token=root)], "legacy endpoint truncated this old pending order"
    completed = page(status="received")
    assert len(completed["items"]) == 12 and completed["totalCount"] == 12 and completed["nextBeforeId"] is None
    assert all(r["received"]==r["ordered"] for r in completed["items"])
    filtered = page(status="pending",supplierId=alpha,search="PaGeD",**{"from":"2030-01-02","to":"2030-01-02"})
    assert (filtered["totalCount"],filtered["pendingCount"],filtered["receivedCount"]) == (108,108,6)
    assert all(r["supplier"]=="Pages Alpha" and r["expectedDate"]=="2030-01-02" for r in filtered["items"])
    assert page(status="pending",supplierId=beta,**{"from":"2030-01-02","to":"2030-01-02"})["totalCount"] == 0
    assert page(search="%")["totalCount"] == 0, "search must treat wildcards as literal text"
    assert page(search="Pages DEPOT")["totalCount"] == 227
    assert [r["id"] for r in page(search="#"+str(oldest))["items"]] == [oldest]
    assert page(other,search="#"+str(oldest))["totalCount"] == 0

    # A newer order must not shift an existing cursor or duplicate visible rows.
    second = page(status="pending",beforeId=first["nextBeforeId"])["items"]
    newest = api(prefix+"/orders",{"itemId":item,"supplierId":alpha,"locationId":loc,
                "quantity":5,"unitCost":2,"expectedDate":"2030-01-02"},root)
    assert page(status="pending",beforeId=first["nextBeforeId"])["items"] == second
    assert page(status="pending")["items"][0]["id"] == newest
    # The previously inaccessible order can be received, including lost-response retry.
    receipt = {"operationId":str(uuid4()),"quantity":5}
    path = prefix+f"/orders/{oldest}/receipts"
    expect_status(404,path,receipt,other)
    assert api(path,receipt,root) == api(path,receipt,root) == {"received":5,"remaining":0}
    assert page(status="pending",search="#"+str(oldest))["items"] == []
    assert page(status="received",search="#"+str(oldest))["items"][0]["received"] == 5
    totals = page()
    assert (totals["totalCount"],totals["pendingCount"],totals["receivedCount"]) == (228,215,13)
    # Receipt and retry must produce one stock increment only.
    snap = api("/admin/inventory",token=root)
    assert next(b["quantity"] for b in snap["balances"] if b["itemId"]==item and b["locationId"]==loc)==5
    print("Purchasing: 215 pending orders, filters, exact counts, keyset, org isolation and receipt retry OK")


if __name__ == "__main__":
    check()
