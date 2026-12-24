"""Verify the admin stock API against an isolated database."""
from concurrent.futures import ThreadPoolExecutor
import os
from urllib.error import HTTPError
from uuid import uuid4

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def check():
    if os.getenv("FLEET_TEST_INVENTORY") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_INVENTORY=1.")
    root = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    other = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
    label = "inventory-" + uuid4().hex[:12]
    path = "/admin/inventory"
    expect_status(401, path)
    expect_status(403, path, token=driver)
    item = api(path+"/items", {"sku": label, "name": label, "unit": "each", "minimumStock": 3}, root)
    edit_path = path+f"/items/{item}"
    initial = {"sku": label, "name": label, "unit": "each", "minimumStock": 3}
    expect_status(409, edit_path, {**initial, "unit": "box", "name": "must not save"}, root, "PUT")
    assert next(i for i in api(path,token=root)["items"] if i["id"]==item)["name"] == label
    updated = {**initial, "name": label+" renamed", "minimumStock": 4}
    api(edit_path, updated, root, method="PUT")
    assert next(i for i in api(path,token=root)["items"] if i["id"]==item)["minimumStock"] == 4
    depot = api(path+"/locations", {"name": label}, root)
    api("/admin/vehicles/"+label, {"name": label}, root, method="PUT")
    van = api(path+"/locations", {"vehicleId": label}, root)
    expect_status(409, path+"/locations", {"vehicleId": label}, root)
    expect_status(404, path+"/locations", {"vehicleId": label}, other)
    expect_status(404, path+f"/items/{item}", {
        "sku": label, "name": label, "unit": "each", "minimumStock": 3,
    }, other, "PUT")
    assert not any(i["id"] == item for i in api(path,token=other)["items"])

    def movement(kind, quantity, location=depot, **extra):
        return {"itemId": item, "locationId": location, "kind": kind, "quantity": quantity,
                "reason": "Inventory regression", **extra}

    def quantities():
        return {b["locationId"]:b["quantity"] for b in api(path, token=root)["balances"] if b["itemId"]==item}

    def add(data):
        return api(path+"/movements", data, root)

    add(movement("ENTRY", 10, unitCost=2.5))
    supplier = api("/admin/purchasing/suppliers", {"name": label}, root)
    purchase = api("/admin/purchasing/orders", {"supplierId":supplier, "itemId":item, "locationId":depot,
        "quantity":2, "unitCost":3, "expectedDate":"2030-01-02"}, root)
    before = api(path, token=root)
    expect_status(409, edit_path, {**updated, "unit": "box"}, root, "PUT")
    assert next(o for o in api("/admin/purchasing/orders",token=root) if o["id"]==purchase)["unit"] == "each"
    after = api(path, token=root)
    for field in ("items", "balances", "movements"):
        assert before[field] == after[field], field
    add(movement("TRANSFER", 3, destinationId=van))
    assert quantities() == {depot:7, van:3}
    expect_status(409, path+"/movements", movement("TRANSFER", 8, destinationId=van), root)
    expect_status(404, path+"/movements", movement("TRANSFER", 2, destinationId=999999999), root)
    expect_status(404, path+"/movements", movement("ENTRY", 2), other)
    assert quantities() == {depot:7, van:3}, "failed inbound transfer must roll back the debit"

    def consume():
        try:
            add(movement("CONSUME", 2, van))
            return 204
        except HTTPError as error:
            return error.code
    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(lambda _: consume(), range(2))) == [204,409]
    assert quantities() == {depot:7, van:1}
    cost = next(c for c in api(path,token=root)["vehicleCosts"] if c["vehicleId"]==label)
    assert cost["knownCost"] == 5 and not cost["unpricedMovements"]
    add(movement("ADJUST", 0))
    assert quantities() == {van:1}
    expect_status(409, edit_path, {**updated, "unit": "litre"}, root, "PUT")
    assert next(i for i in api(path,token=root)["items"] if i["id"]==item)["unit"] == "each"
    ledger = [m for m in api(path,token=root)["movements"] if m["itemId"]==item]
    assert len(ledger)==5 and all(m["actor"]==EMAIL and m["reason"] for m in ledger)
    print("Inventory: tenant isolation, atomic transfer, concurrent balance checks and vehicle costing OK")


if __name__ == "__main__":
    check()
