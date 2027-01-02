"""Employee and fleet management against a disposable FleetTrack backend."""
import json
import os
import urllib.error
import urllib.request
import uuid

from phone_gps import api, expect_status, BASE, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD

PDF = b"%PDF-1.4\n% synthetic integration attachment\n%%EOF"


def record_request(path, token, body, file=None, status=200):
    boundary = f"fleettest-{uuid.uuid4()}"
    chunks = [f'--{boundary}\r\nContent-Disposition: form-data; name="record"\r\n'
              f'Content-Type: application/json\r\n\r\n{json.dumps(body)}\r\n'.encode()]
    if file is not None:
        chunks += [f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="demo.pdf"\r\n'
                   'Content-Type: application/pdf\r\n\r\n'.encode(), file, b"\r\n"]
    chunks.append(f"--{boundary}--\r\n".encode())
    request = urllib.request.Request(BASE + "/api" + path, b"".join(chunks),
                                     {"Authorization": f"Bearer {token}",
                                      "Content-Type": f"multipart/form-data; boundary={boundary}"},
                                     method="PUT")
    try:
        with urllib.request.urlopen(request, timeout=12) as result:
            assert result.status == status, result.status
    except urllib.error.HTTPError as error:
        assert error.code == status, (error.code, error.read())


def assert_file(path, token):
    request = urllib.request.Request(BASE + "/api" + path, headers={"Authorization": f"Bearer {token}"})
    with urllib.request.urlopen(request, timeout=12) as result:
        assert result.headers["Cache-Control"] == "no-store"
        assert result.headers["Content-Type"] == "application/octet-stream"
        assert result.headers["Content-Disposition"].startswith("attachment;")
        assert result.read() == PDF


def test_fleet_records():
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    other = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    key = uuid.uuid4().hex[:12]
    email = f"records-{key}@fleettrack.local"
    password = "test-driver-records-123"
    api("/admin/users/new", {"name": "Synthetic driver", "email": email, "password": password, "role": "DRIVER"},
        admin, method="PUT")
    driver = api("/login", {"email": email, "password": password})["token"]
    user_id = next(user["id"] for user in api("/admin/users", token=admin) if user["email"] == email)
    profile = f"/admin/employee-profiles/{user_id}"
    driver_path = "/phone/my-profile"
    assert api(driver_path, token=driver)["employee"]["employee_number"] is None
    vehicle = f"records-vehicle-{key}"
    fleet = f"records-fleet-{key}"
    device = f"records-device-{key}"
    employee_records = f"/admin/fleet-records/employees/{user_id}"
    vehicle_records = f"/admin/fleet-records/vehicles/{vehicle}"
    doc_id = str(uuid.uuid4())
    doc = f"{employee_records}/{doc_id}"
    driver_file = f"{driver_path}/records/{doc_id}/file"
    permit_id = str(uuid.uuid4())
    permit_path = f"{vehicle_records}/{permit_id}"

    data = {"employeeNumber": key, "phone": "+353 00 000 0000", "jobTitle": "Delivery driver",
            "employmentStart": "2025-02-01"}
    api(profile, data, admin, method="PUT")
    assert api(profile, token=admin)["job_title"] == "Delivery driver"
    expect_status(403, profile, data, driver, method="PUT")
    expect_status(403, driver_path, token=admin)

    api(f"/admin/fleets/{fleet}", {"name": "Test fleet"}, admin, method="PUT")
    vehicle_data = {"name": "Test van", "fleetId": fleet, "driverUserId": user_id,
                    "registration": f"test-{key}", "make": "Test make", "model": "Test model"}
    api(f"/admin/vehicles/{vehicle}", vehicle_data, admin, method="PUT")
    api(f"/admin/devices/{device}", {"vehicleId": vehicle}, admin, method="PUT")

    licence = {"kind": "LICENSE", "title": "Synthetic licence", "reference": "TEST-1", "expiresOn": "2030-01-31"}
    record_request(doc, admin, licence, b"<svg>fake</svg>", 415)
    record_request(doc, admin, licence, PDF)
    record_request(doc, admin, {**licence, "title": "Updated licence", "expiresOn": "2025-01-31"})
    record_request(permit_path, admin, licence, status=400)
    record_request(permit_path, admin, {"kind": "PERMIT", "title": "Vehicle permit", "expiresOn": "2030-03-01"}, PDF)
    record_request(f"{vehicle_records}/{doc_id}", admin, {"kind": "PERMIT", "title": "Wrong owner"}, status=404)
    record_request(doc, driver, licence, status=403)
    result = api(driver_path, token=driver)
    assert result["employee"]["phone"] == data["phone"] and result["employee"]["employee_number"] == key
    assert result["records"][0]["id"] == doc_id and result["records"][0]["title"] == "Updated licence"
    assert result["records"][0]["expires_on"] == "2025-01-31" and result["records"][0]["file_name"] == "demo.pdf"
    assert result["vehicles"][0]["vehicle"]["registration"] == f"TEST-{key}".upper()
    assert result["vehicles"][0]["vehicle"]["device_id"] == device and result["vehicles"][0]["vehicle"]["fleet_name"] == "Test fleet"
    assert result["vehicles"][0]["permits"][0]["id"] == permit_id
    assert "file_name" not in result["vehicles"][0]["permits"][0]
    expect_status(409, f"/admin/vehicles/{vehicle}", token=admin, method="DELETE")
    assert_file(doc + "/file", admin)
    assert_file(driver_file, driver)
    expect_status(404, driver_file, token=other)
    expect_status(404, f"{driver_path}/records/{permit_id}/file", token=driver)
    assert all(v["vehicle"]["id"] != vehicle for v in api(driver_path, token=other)["vehicles"])

    if os.getenv("FLEET_TEST_CROSS_ORG"):
        external = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
        expect_status(404, profile, token=external)
        expect_status(404, profile, data, external, method="PUT")
        expect_status(404, doc + "/file", token=external)
        expect_status(404, doc, token=external, method="DELETE")
        expect_status(404, vehicle_records, token=external)
        record_request(doc, external, licence, status=404)

    api(f"/admin/vehicles/{vehicle}", {**vehicle_data, "driverUserId": None}, admin, method="PUT")
    assert not api(driver_path, token=driver)["vehicles"]
    api(doc, token=admin, method="DELETE")
    expect_status(404, driver_file, token=driver)
    api(permit_path, token=admin, method="DELETE")
    api(f"/admin/devices/{device}", token=admin, method="DELETE")
    api(f"/admin/vehicles/{vehicle}", token=admin, method="DELETE")
    api(f"/admin/fleets/{fleet}", token=admin, method="DELETE")
    revision = next(user["account_revision"] for user in api("/admin/users", token=admin) if user["id"] == user_id)
    api(f"/admin/users/{user_id}?accountRevision={revision}", token=admin, method="DELETE")
    print("Fleet records passed: CRUD, expiry, private attachments, assignments and access boundaries.")


if __name__ == "__main__":
    test_fleet_records()
