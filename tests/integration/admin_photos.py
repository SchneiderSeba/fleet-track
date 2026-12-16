"""Exercise private photo persistence against a disposable DB with trip_organizations.sql."""
import struct
import uuid
import zlib
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from phone_gps import api, expect_status, BASE, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD


def png(color):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"\0" + color)) + chunk(b"IEND", b""))


def upload(path, token, photo, expected):
    boundary = uuid.uuid4().hex
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="photo"; filename="sample.png"\r\n'
            'Content-Type: image/png\r\n\r\n').encode() + photo + f"\r\n--{boundary}--\r\n".encode()
    try:
        with urlopen(Request(BASE+"/api"+path, body, {
            "Content-Type": "multipart/form-data; boundary="+boundary,
            "Authorization": "Bearer "+token,
        }, method="PUT"), timeout=15) as result:
            assert result.status == expected
    except HTTPError as error:
        assert error.code == expected, error


if __name__ == "__main__":
    admin = api("/login", {"email": EMAIL, "password": PASSWORD})["token"]
    driver = api("/login", {"email": DRIVER_EMAIL, "password": DRIVER_PASSWORD})["token"]
    external = api("/login", {"email": "external-admin@fleettrack.local", "password": PASSWORD})["token"]
    user_id = next(item["id"] for item in api("/admin/users", token=admin) if item["email"] == EMAIL)
    for resource, identifier in (("fleets", "dublin"), ("vehicles", "history-fixture"),
                                 ("devices", "history-fixture"), ("users", user_id)):
        path = f"/admin/{resource}/{identifier}/photo"
        def metadata():
            return next(item["card_photo_revision"] for item in api(f"/admin/{resource}", token=admin)
                        if item["id"] == identifier)
        api(path, token=admin, method="DELETE")
        expect_status(404, path, token=admin)
        assert metadata() is None
        upload(path, driver, png(b"\x10\x20\x30"), 403)
        upload(path, external, png(b"\x10\x20\x30"), 404)
        upload(path, admin, b"<svg></svg>", 400)
        upload(path, admin, b"x" * (2 * 1024 * 1024 + 1), 413)
        assert metadata() is None
        upload(path, admin, png(b"\x10\x20\x30"), 204)
        revision = metadata()
        assert revision
        with urlopen(Request(BASE+"/api"+path, headers={"Authorization":"Bearer "+admin})) as photo:
            assert photo.headers.get_content_type() == "image/jpeg"
            assert "no-store" in photo.headers["Cache-Control"]
            assert photo.read().startswith(b"\xff\xd8")
        expect_status(403, path, token=driver)
        expect_status(404, path, token=external)
        expect_status(404, path, token=external, method="DELETE")
        upload(path, admin, png(b"\x30\x20\x10"), 204)
        assert metadata() != revision
        api(path, token=admin, method="DELETE")
        assert metadata() is None
    print("Photo create, replace, delete, limits and tenant/role isolation verified in all four tabs.")
