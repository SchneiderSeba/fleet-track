"""Regression for uncertain inventory writes, against an isolated demo backend."""
from concurrent.futures import ThreadPoolExecutor
import os
from uuid import uuid4

from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

BASE = "/admin/inventory"
MOVE = BASE + "/movements/idempotent"
LEGACY = BASE + "/movements"


def check():
    if os.getenv("FLEET_TEST_INVENTORY") != "1":
        raise SystemExit("Use only a disposable database: set FLEET_TEST_INVENTORY=1.")
    root = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    other = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]

    def setup(token):
        name = "retry-" + uuid4().hex[:12]
        item = api(BASE + "/items", {"sku": name, "name": name, "unit": "each", "minimumStock": 0}, token)
        depot = api(BASE + "/locations", {"name": name}, token)
        target = api(BASE + "/locations", {"name": name + "-target"}, token)
        return item, depot, target

    item, depot, target = setup(root)
    external_item, external_depot, _ = setup(other)

    def draft(kind, quantity, location=depot, **extra):
        return {"operationId": str(uuid4()), "itemId": item, "locationId": location,
                "kind": kind, "quantity": quantity, "reason": "Idempotency regression", **extra}

    def balances(token=root, selected=item):
        return {b["locationId"]: b["quantity"] for b in api(BASE, token=token)["balances"] if b["itemId"] == selected}

    def ledger(token=root, selected=item):
        return [m for m in api(BASE, token=token)["movements"] if m["itemId"] == selected]

    entry = draft("ENTRY", 10, unitCost=2.5)
    expect_status(401, MOVE, entry)
    expect_status(403, MOVE, entry, driver)
    # Discard the first result as if its response was lost on the wire.
    api(MOVE, entry, root)
    assert api(MOVE, {**entry, "quantity": "10.000", "unitCost": "2.5000"}, root) is None
    assert balances() == {depot: 10} and len(ledger()) == 1
    for changes in ({"quantity": 11}, {"reason": "different"}, {"unitCost": 3},
                    {"locationId": target}, {"kind": "CONSUME"}, {"destinationId": target}):
        expect_status(409, MOVE, {**entry, **changes}, root)
    assert balances() == {depot: 10} and len(ledger()) == 1

    # Unique key is scoped to the organization. Foreign IDs still fail normally.
    expect_status(404, MOVE, entry, other)
    api(MOVE, {**entry, "itemId": external_item, "locationId": external_depot}, other)
    assert balances(other, external_item) == {external_depot: 10}
    assert balances() == {depot: 10}

    def twice(body):
        with ThreadPoolExecutor(max_workers=2) as pool:
            assert list(pool.map(lambda _: api(MOVE, body, root), range(2))) == [None, None]

    transfer = draft("TRANSFER", 3, destinationId=target)
    twice(transfer)
    assert balances() == {depot: 7, target: 3}
    assert sorted(m["kind"] for m in ledger()) == ["ENTRY", "TRANSFER_IN", "TRANSFER_OUT"]
    consume = draft("CONSUME", 2, target)
    twice(consume)
    assert balances() == {depot: 7, target: 1} and len(ledger()) == 4
    count = draft("ADJUST", 6)
    twice(count)
    assert balances() == {depot: 6, target: 1} and len(ledger()) == 5

    # A rejected incomplete transfer must roll back both its debit and its claim.
    rejected = draft("TRANSFER", 2, destinationId=999999999)
    expect_status(404, MOVE, rejected, root)
    assert balances() == {depot: 6, target: 1} and len(ledger()) == 5
    corrected = {**rejected, "destinationId": target}
    twice(corrected)
    assert balances() == {depot: 4, target: 3} and len(ledger()) == 7

    # Requests lacking operationId still work for existing clients.
    legacy = draft("ENTRY", 1)
    legacy.pop("operationId")
    expect_status(400, MOVE, legacy, root)
    api(LEGACY, legacy, root)
    assert balances() == {depot: 5, target: 3} and len(ledger()) == 8
    # The same operation may also be confirmed via the earlier route when a key is supplied.
    api(LEGACY, entry, root)
    assert balances() == {depot: 5, target: 3} and len(ledger()) == 8
    print("Inventory idempotency: lost acknowledgement, concurrent duplicate transfer/consumption/count, "
          "payload mismatch, organization isolation, rollback and legacy API OK")


if __name__ == "__main__":
    check()
