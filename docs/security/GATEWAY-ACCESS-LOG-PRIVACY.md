# Gateway metadata-only access logging

The gateway now emits JSON records with a fixed schema: timestamp, server-generated request
ID, closed route category, closed HTTP method category, status, request/response byte counts,
request duration, and upstream status. Values are strings so unusual/missing diagnostic values remain valid JSON. Unknown routes use other_api or frontend_other; they
never fall back to a raw URI. Public form test/prod routes, browser form links, webhook
callbacks, auth and OAuth callbacks, and other API requests are classified only. No capture,
raw URI or query, referrer, user-agent, cookie, authentication header, client IP or username
is copied into the access log. An edge-generated X-Request-ID overwrites any caller-supplied ID
for upstream requests; application-side auditing must deliberately accept and correlate this
trusted gateway metadata before end-to-end correlation can be claimed.

Routing, limits, proxy request payloads and response headers are unchanged. The category is
based on the original URI rather than Nginx's URI after internal SPA fallback. Unrecognized
encoded paths may be coarsely classified, but still never expose their raw content. Request
length and latency are operational metadata, not captured request bodies.

This is access-log minimization for the repository reference gateway, not a complete log
redaction or data retention certification. Nginx's separate diagnostic error log may contain
raw request paths, upstream addresses and referrers; container/runtime error diagnostics,
application logs, earlier retained gateway files and external load-balancer logs are
independent risks. Restrict access, minimize retention, do not enable verbose logs, and
rehearse approved diagnostic redaction/retention before release. This code does not delete
logs, disable security diagnostics, touch running gateways, or change tenant authorization.
Existing downstream trusted request-ID propagation and canonical application audit remain gates.

Test locally or in CI from the repository using `bash test-fixtures/nginx/access-log-smoke.sh`.
It launches isolated synthetic containers using a verified immutable Nginx repository digest, records the actual image ID and known repository digests, and verifies the
actual config with nginx -t, exercises form, webhook, auth, OAuth, ordinary API and SPA routes
through a loopback-only ephemeral port, checks the fixed JSON schema and verifies that path,
query, referrer, auth, cookie, user-agent, caller request ID, body and unknown extension-method markers never appear in
access logs. A synthetic upstream echoes the generated request ID to prove the edge overwrite.
Cleanup is limited to that run's own containers/network. No production service is contacted.

The synthetic CI fixture now pins the immutable repository digest observed in the successful [gateway test](https://github.com/manojkunasekaran/workflow/actions/runs/52915596347) (`nginx@sha256:65645c7bb6a0661892a8b03b89d0743208a18dd2f3f17a54ef4b76fb8e2f2a10`). This pins test reproducibility only; the deployment guide's mutable image tag and production image/advisory review remain a separate release gate.
