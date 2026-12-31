"""Local Nginx + synthetic upstream regression. No real network or credentials.

Run: NGINX_BINARY=/path/to/nginx python3 tests/integration/myadmin_proxy.py
"""
import http.client
import http.server
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time

TOKEN = "synthetic-fleet-token-0123456789012345"

def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]

def main():
    seen = []

    class Backend(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            seen.append((self.path, dict(self.headers)))
            data = b'{"ok":true}' if self.headers.get("Authorization") == "Bearer " + TOKEN else b""
            self.send_response(200 if data else 401)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *_):
            pass

    upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Backend)
    worker = threading.Thread(target=upstream.serve_forever, daemon=True)
    worker.start()
    port = free_port()
    binary = os.environ.get("NGINX_BINARY", "nginx")
    template = (Path(__file__).resolve().parents[2] / "frontend/nginx.conf.template").read_text()
    with tempfile.TemporaryDirectory(prefix="fleet-proxy-test-") as directory:
        root = Path(directory)
        rendered = (template.replace("${PORT}", str(port))
                    .replace("${NGINX_LOCAL_RESOLVERS}", "127.0.0.1")
                    .replace("${BACKEND_HOST}", f"127.0.0.1:{upstream.server_port}"))
        (root / "site.conf").write_text(rendered)
        for temp in ("client", "proxy", "fastcgi", "uwsgi", "scgi"):
            (root / temp).mkdir()
        (root / "nginx.conf").write_text(f"""
daemon off;
master_process off;
pid {root}/nginx.pid;
error_log stderr;
events {{ worker_connections 128; }}
http {{
    access_log off;
    client_body_temp_path {root}/client;
    proxy_temp_path {root}/proxy;
    fastcgi_temp_path {root}/fastcgi;
    uwsgi_temp_path {root}/uwsgi;
    scgi_temp_path {root}/scgi;
    include {root}/site.conf;
}}
""")
        args = [binary, "-p", directory, "-c", str(root / "nginx.conf")]
        subprocess.run(args + ["-t"], check=True, capture_output=True)
        with (root / "stderr.log").open("w+") as log:
            proxy = subprocess.Popen(args, stdout=log, stderr=log)
            try:
                def request(method, path, headers=None, body=None):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
                    try:
                        conn.request(method, path, body=body, headers=headers or {})
                        response = conn.getresponse()
                        return response.status, response.read()
                    finally:
                        conn.close()

                for _ in range(50):
                    try:
                        if request("GET", "/health")[0] == 200:
                            break
                    except OSError:
                        time.sleep(.1)
                else:
                    log.seek(0)
                    raise AssertionError(log.read())

                # No other private route, method or query reaches upstream.
                for method, path in [("POST", "/internal/traccar"),
                                     ("GET", "/internal/simulation"),
                                     ("POST", "/internal/telemetry"),
                                     ("GET", "/internal/telemetry?token=bogus"),
                                     ("GET", "/internal/telemetry/email-service"),
                                     ("GET", "/internal/telemetry/")]:
                    assert request(method, path)[0] == 404, (method, path)
                assert seen == []
                assert request("GET", "/internal/telemetry")[0] == 401
                status, body = request("GET", "/internal/telemetry", {
                    "Authorization": "Bearer " + TOKEN, "Cookie": "private=fixture",
                    "X-Fleet-Key": "private-fixture", "X-Extra": "private-fixture",
                    "Content-Type": "application/json",
                }, b"private synthetic body")
                assert status == 200 and body == b'{"ok":true}'
                assert len(seen) == 2 and seen[-1][0] == "/internal/telemetry"
                headers = {key.lower(): value for key, value in seen[-1][1].items()}
                assert headers["authorization"] == "Bearer " + TOKEN
                assert not ({"cookie", "x-fleet-key", "x-extra", "content-type", "content-length"} & headers.keys())
                assert request("GET", "/internal/telemetry", {"Authorization": "Bearer " + TOKEN})[0] == 200
                assert request("GET", "/internal/telemetry", {"Authorization": "Bearer " + TOKEN})[0] == 429
                print("Nginx syntax, private-route isolation, bearer-only forwarding and throttling verified")
            finally:
                proxy.terminate()
                proxy.wait(timeout=5)
                upstream.shutdown()
                upstream.server_close()

if __name__ == "__main__":
    main()
