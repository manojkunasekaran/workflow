#!/usr/bin/env bash
# Isolated local/CI synthetic Nginx integration. No production services/config.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
scope="wap-edge-log-$$-${RANDOM}"
net="$scope-net"
upstream="$scope-api"
gateway="$scope-gateway"
cleanup() {
    docker rm -f "$gateway" "$upstream" >/dev/null 2>&1 || true
    docker network rm "$net" >/dev/null 2>&1 || true
    rm -rf -- "$tmp"
}
trap cleanup EXIT
cat > "$tmp/upstream.conf" <<'NGINX'
server {
    listen 8080;
    location / {
        add_header X-Synthetic-Request-ID $http_x_request_id always;
        return 204;
    }
}
NGINX
docker network create "$net" >/dev/null
# Same image line used by the documented production gateway. Upstream is a
# synthetic empty-response server only; no user data or deployed API.
docker run -d --name "$upstream" --network "$net" --network-alias api \
    -v "$tmp/upstream.conf:/etc/nginx/conf.d/default.conf:ro" nginx@sha256:65645c7bb6a0661892a8b03b89d0743208a18dd2f3f17a54ef4b76fb8e2f2a10 >/dev/null
docker run -d --name "$gateway" --network "$net" -p 127.0.0.1::80 \
    -v "$root/deploy/nginx/default.conf:/etc/nginx/conf.d/default.conf:ro" nginx@sha256:65645c7bb6a0661892a8b03b89d0743208a18dd2f3f17a54ef4b76fb8e2f2a10 >/dev/null
docker exec "$gateway" nginx -t
# Pin the exact CI-observed repository digest; report the actual image identity used.
docker image inspect --format 'Nginx image ID: {{.Id}}; known immutable repository digests: {{json .RepoDigests}}' "$(docker inspect --format '{{.Image}}' "$gateway")"
address="$(docker port "$gateway" 80/tcp)"
[[ "$address" =~ ^127\.0\.0\.1:([0-9]{1,5})$ ]] || { echo 'Expected loopback-only ephemeral port'; exit 1; }
port="${BASH_REMATCH[1]}"
python3 - "$port" "$gateway" <<'PY'
import http.client
import json
import re
import subprocess
import sys
import time

port, gateway = int(sys.argv[1]), sys.argv[2]
secrets = ("synthetic-path-token-91", "synthetic-query-token-92",
           "synthetic-referrer-token-93", "synthetic-auth-token-94",
           "synthetic-cookie-token-95", "synthetic-agent-token-96",
           "synthetic-request-id-97", "synthetic-body-token-98", "SYNTHETICMETHODTOKEN99")
headers = {
    "Referer": "https://example.invalid/" + secrets[2],
    "Authorization": "Bearer " + secrets[3],
    "Cookie": "session=" + secrets[4],
    "User-Agent": secrets[5],
    "X-Request-ID": secrets[6],
    "Content-Type": "text/plain",
}
def request(method, path, body=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request(method, path, body=body, headers=headers)
        response = conn.getresponse()
        result = (response.status, response.getheader("X-Synthetic-Request-ID"), response.getheader("Referrer-Policy"))
        response.read()
        return result
    finally:
        conn.close()

for _ in range(40):
    try:
        if request("GET", "/")[0] == 200:
            break
    except OSError:
        pass
    time.sleep(.25)
else:
    raise AssertionError("Synthetic gateway not ready")

query = "?code=" + secrets[1]
tests = [
    ("GET", "/rest/forms/public/" + secrets[0] + query, "form_public_api", 204),
    ("POST", "/rest/forms/public/test/" + secrets[0] + "/submit" + query, "form_test_api", 204),
    ("GET", "/rest/forms/public/test-share/landing/" + secrets[0] + query, "form_test_share_api", 204),
    ("POST", "/rest/forms/public/test-share/submit" + query, "form_public_api", 204),
    ("GET", "/rest/webhook-events/" + secrets[0] + query, "webhook_api", 204),
    ("POST", "/rest/webhook-events/" + secrets[0] + query, "webhook_api", 204),
    ("GET", "/rest/auth/sign-in" + query, "auth_api", 204),
    ("GET", "/rest/auth/callback" + query, "auth_api", 204),
    ("GET", "/rest/auth/me" + query, "auth_api", 204),
    ("GET", "/rest/oauth/callback" + query, "oauth_api", 204),
    ("GET", "/rest/unrecognized/" + secrets[0] + query, "other_api", 204),
    ("GET", "/rest/workflows/" + secrets[0] + query, "workflows_api", 204),
    ("GET", "/f/" + secrets[0] + query, "form_page", 200),
    ("GET", "/oauth-callback" + query, "oauth_page", 200),
]
correlations = {}
for method, path, route, expected_status in tests:
    status, request_id, referrer_policy = request(method, path, secrets[7] if method == "POST" else None)
    proof_route = path.partition("?")[0] in {"/rest/auth/sign-in", "/rest/auth/callback", "/rest/oauth/callback"}
    assert referrer_policy == ("no-referrer" if proof_route or route in {"form_test_share_api", "webhook_api"} else "strict-origin-when-cross-origin"), route
    assert status == expected_status, (route, status)
    if expected_status == 204:
        assert request_id and re.fullmatch("[a-f0-9]{32}", request_id)
        assert request_id not in correlations, "Generated request ID reused"
        correlations[request_id] = route

extension_status, _, _ = request(secrets[8], "/rest/unrecognized/" + secrets[0] + query)
assert extension_status in (204, 400, 405, 501), "Unexpected extension-method handling"

# Official Nginx image routes access logs to stdout, diagnostics to stderr.
# Check all stdout for synthetic secrets; error-log redaction is not claimed.
for _ in range(20):
    result = subprocess.run(["docker", "logs", gateway], check=True, capture_output=True, text=True)
    rows = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
    if len(rows) >= len(tests) + 2:
        break
    time.sleep(.25)
else:
    raise AssertionError("Missing access records")
for marker in secrets:
    assert marker not in result.stdout, "Synthetic secret found in access log"
columns = {"timestamp", "request_id", "method", "route", "status", "request_bytes",
           "response_bytes", "duration_seconds", "upstream_status"}
assert all(row.keys() == columns and re.fullmatch("[a-f0-9]{32}", row["request_id"]) for row in rows)
for method, _, route, status in tests:
    assert any(row["method"] == method and row["route"] == route and row["status"] == str(status) for row in rows), route
assert any(row["method"] == "OTHER" and row["status"] == str(extension_status) for row in rows), "Extension method not classified"
for request_id, route in correlations.items():
    assert any(row["request_id"] == request_id and row["route"] == route for row in rows), route
print("Verified live Nginx config, synthetic route categories, no access-log secrets, and generated upstream request IDs")
PY
