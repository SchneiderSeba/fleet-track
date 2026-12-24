"""Partial purchasing receipts and stock alerts: disposable stack only."""
from concurrent.futures import ThreadPoolExecutor
import os
import subprocess
from uuid import uuid4

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def check():
    if os.getenv("FLEET_TEST_INVENTORY") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_INVENTORY=1.")
    root = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    other = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
    prefix = "/admin/purchasing"
    alert_path = "/admin/alerts/inventory"
    label = "purchasing-" + uuid4().hex[:12]

    def sql(statement):
        return subprocess.check_output(["psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-c", statement], text=True).splitlines()[0]

    def alerts():
        return [a for a in api(alert_path, token=root) if a["itemName"] == label]

    item = int(sql(f"""INSERT INTO inventory_items(organization_id,sku,name,unit,minimum_stock)
        VALUES ('demo','{label}','{label}','ea',8) RETURNING id;"""))
    location = int(sql(f"""INSERT INTO inventory_locations(organization_id,name)
        VALUES ('demo','{label}') RETURNING id;"""))
    expect_status(403, prefix+"/options", token=driver)
    expect_status(403, alert_path, token=driver)
    supplier = api(prefix+"/suppliers", {"name": label}, root)
    expect_status(409, prefix+"/suppliers", {"name": label.upper()}, root)
    body = {"supplierId":supplier,"itemId":item,"locationId":location,"quantity":"10.000",
            "unitCost":"3.1250","expectedDate":"2030-01-02"}
    expect_status(404, prefix+"/orders", body, other)
    order = api(prefix+"/orders", body, root)
    expect_status(409, f"/admin/inventory/items/{item}", {
        "sku": label, "name": label, "unit": "box", "minimumStock": 8
    }, root, "PUT")
    assert next(o for o in api(prefix+"/orders",token=root) if o["id"]==order)["unit"] == "ea"
    path = prefix+f"/orders/{order}/receipts"
    first = {"operationId":str(uuid4()),"quantity":"6.000"}
    expect_status(403, path, first, driver)
    expect_status(404, path, first, other)
    sql("SELECT evaluate_inventory_alerts();")
    alert, = alerts()
    assert alert["quantity"] == 0 and alert["closedAt"] is None
    ack = alert_path+"/"+alert["id"]+"/acknowledge"
    expect_status(404, ack, {}, other)
    api(ack, {}, root)
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _:api(path, first, root), range(2)))
    assert results == [{"received":6,"remaining":4}]*2
    expect_status(409, path, {**first,"quantity":5}, root)
    expect_status(409, path, {"operationId":str(uuid4()),"quantity":5}, root)
    assert sql(f"SELECT quantity || ':' || avg_unit_cost FROM inventory_balances WHERE item_id={item} AND location_id={location}") == "6.000:3.12500000"
    sql("SELECT evaluate_inventory_alerts();")
    still_open, = alerts()
    assert still_open["id"] == alert["id"] and still_open["quantity"] == 6 and still_open["acknowledgedAt"]
    assert api(path, {"operationId":str(uuid4()),"quantity":4}, root) == {"received":10,"remaining":0}
    assert int(sql(f"SELECT count(*) FROM inventory_movements WHERE item_id={item} AND kind='PURCHASE'")) == 2
    sql("SELECT evaluate_inventory_alerts();")
    recovered, = alerts()
    assert recovered["id"] == alert["id"] and recovered["closedAt"] is not None
    assert not any(a["id"] == alert["id"] for a in api(alert_path,token=other))
    print("Purchasing: isolated permissions, idempotent partial delivery, costing and stock alert lifecycle OK")


if __name__ == "__main__":
    check()
