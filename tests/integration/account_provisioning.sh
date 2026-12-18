#!/usr/bin/env bash
# Runs against an isolated Compose project. Never points at a deployed service.
set -euo pipefail
cd "$(dirname "$0")/../.."
project="fleettrack-provisioning-${GITHUB_RUN_ID:-local}-$$"
dc=(docker compose --env-file /dev/null -p "$project")
export POSTGRES_PASSWORD=isolated-synthetic-database-password
export FLEET_JWT_SECRET=synthetic-isolated-test-jwt-key-only
export FLEET_DEVICE_SECRET=synthetic-isolated-test-device-key
export TRACCAR_PASSWORD=synthetic-isolated-test-traccar-password
export FLEET_BOOTSTRAP_ADMIN_EMAIL= FLEET_BOOTSTRAP_ADMIN_PASSWORD=
export FLEET_PASSWORD=fleettrack-demo FLEET_DRIVER_PASSWORD=fleettrack-driver
export FLEET_DEPLOYMENT_MODE=production
cleanup() {
  code=$?
  if [[ $code != 0 ]]; then "${dc[@]}" logs --tail 65 backend || true; fi
  "${dc[@]}" down -v --remove-orphans || true
}
trap cleanup EXIT
sql() { "${dc[@]}" exec -T postgres psql -v ON_ERROR_STOP=1 -At -U fleettrack -d fleettrack -c "$1"; }
recreate() {
  "${dc[@]}" up -d --force-recreate --wait --wait-timeout 120 backend
  local ip
  ip="$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$("${dc[@]}" ps -q backend)")"
  export FLEET_TEST_URL="http://$ip:8080"
}
assert_accounts() { [[ "$(sql 'SELECT count(*) FROM users')" == "$1" ]]; }
login() {
  python3 - "$@" <<'PY'
import json, os, sys, urllib.error, urllib.request
r = urllib.request.Request(os.environ["FLEET_TEST_URL"]+"/api/login",
    json.dumps({"email":sys.argv[1],"password":sys.argv[2]}).encode(),
    {"Content-Type":"application/json"})
try:
    with urllib.request.urlopen(r, timeout=10) as response:
        assert int(sys.argv[3]) == response.status
        print(json.load(response)["token"])
except urllib.error.HTTPError as error:
    assert error.code == int(sys.argv[3]), error.code
PY
}
"${dc[@]}" build backend
recreate
assert_accounts 0
FLEET_DEPLOYMENT_MODE=demo recreate
assert_accounts 2
old_demo_token="$(login admin@fleettrack.local fleettrack-demo 200)"
export FLEET_BOOTSTRAP_ADMIN_EMAIL=owner@example.test
export FLEET_BOOTSTRAP_ADMIN_PASSWORD=isolated-named-bootstrap-password
recreate
assert_accounts 3
[[ "$(sql 'SELECT count(*) FROM fleet_admin_bootstrap')" == 1 ]]
login admin@fleettrack.local fleettrack-demo 401
login owner@example.test "$FLEET_BOOTSTRAP_ADMIN_PASSWORD" 200 >/dev/null
[[ "$(curl -sS -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $old_demo_token" "$FLEET_TEST_URL/api/admin/users")" == 401 ]]
# The fixture can be backed up and restored without touching the application DB.
"${dc[@]}" exec -T postgres createdb -U fleettrack provisioning_restored
"${dc[@]}" exec -T postgres pg_dump -Fc -U fleettrack fleettrack |
  "${dc[@]}" exec -T postgres pg_restore --exit-on-error -U fleettrack -d provisioning_restored
[[ "$("${dc[@]}" exec -T postgres psql -At -U fleettrack -d provisioning_restored -c 'SELECT count(*) FROM users')" == 3 ]]
[[ "$("${dc[@]}" exec -T postgres psql -At -U fleettrack -d provisioning_restored -c 'SELECT count(*) FROM fleet_admin_bootstrap')" == 1 ]]
# Delete only synthetic users, then prove neither demo nor bootstrap accounts return.
sql "DELETE FROM users WHERE email IN ('owner@example.test','admin@fleettrack.local','driver@fleettrack.local')" >/dev/null
recreate
assert_accounts 0
[[ "$(sql 'SELECT count(*) FROM fleet_admin_bootstrap')" == 1 ]]
echo "Account provisioning passed: no implicit demo, named bootstrap once, no resurrection, demo JWT denied."
