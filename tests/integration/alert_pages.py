"""Read-only API regression using disposable alert_pages.sql fixtures."""
from urllib.parse import urlencode
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def check():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    other = api("/login", {"email": "alerts-external@fleettrack.local", "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    for path, prefix in [("/admin/alerts", "f000"), ("/admin/alerts/inventory", "e000")]:
        def page(status, token, cursor=None):
            params = {"status": status, "limit": 25}
            if cursor:
                params.update(beforeAt=cursor["openedAt"], beforeId=cursor["id"])
            return api(path+"/page?"+urlencode(params), token=token)

        for status, expected in [("all",208),("open",205),("closed",3)]:
            cursor = None
            ids = []
            while True:
                batch = page(status, admin, cursor)
                assert batch["openCount"] == 205 and len(batch["items"]) <= 25, batch
                for item in batch["items"]:
                    assert item["id"].startswith(prefix), item
                    assert status == "all" or bool(item["closedAt"]) == (status == "closed")
                    ids.append(item["id"])
                cursor = batch["next"]
                if not cursor:
                    break
                assert ".123456" in cursor["openedAt"], cursor
            assert len(ids) == len(set(ids)) == expected, ids
            assert ids == sorted(ids, reverse=True)
        assert len(api(path, token=admin)) == 200
        assert page("all", other)["openCount"] == 1
        assert all(not x["id"].startswith(prefix) for x in page("all", other)["items"])
        assert page("closed", other)["items"] == []
        expect_status(403, path+"/page", token=driver)
        expect_status(400, path+"/page?status=unknown", token=admin)
        expect_status(400, path+"/page?limit=101", token=admin)
        expect_status(400, path+"/page?beforeId=00000000-0000-0000-0000-000000000001", token=admin)
        expect_status(400, path+"/page?beforeAt=invalid&beforeId=00000000-0000-0000-0000-000000000001", token=admin)
    print("Both alert lists passed: 205 open, 3 closed, tied timestamps, cursors, exact totals and tenant isolation.")


if __name__ == "__main__":
    check()
