# Public form ingress byte budget

Anonymous PROD and TEST form submission endpoints use the existing public API
contract, but a controller-scoped request-body advice now caps actual request
bytes before JSON deserialization. The default 1 MiB mirrors the existing
webhook ingress limit; deployment can explicitly configure
`WORKFLOW_FORM_MAX_BODY_BYTES` from 1 byte to 4 MiB. Invalid values fail startup;
unbounded configuration is not available. File uploads are already unsupported.
The new cap is lower than the coarse gateway's 20 MiB, and applies even when
the API is accessed without that gateway. Payloads at the configured byte
boundary remain supported; multi-byte text counts encoded bytes, not characters.

Oversize declared lengths are rejected early and absent/underreported lengths
cannot bypass the bound; at most max+1 bytes of the MVC message stream are
read before deciding. (MVC itself may peek one byte to select a converter.)
HTTP 413 returns fixed JSON/no-store, with no raw request detail, before the
controller can look up registration, create root, resume task, or persist
submission. Normal routes and successful bodies are unchanged. The existing
frontend's 413 guidance to shorten the response is now supported by an actual
API ingress check.

This does not limit aggregate concurrent request memory or execution rate;
JSON parser structural complexity, field schema/type/unknown-field enforcement,
per-tenant quota, root/step idempotency, and asynchronous public form settlement
remain separate gates. Registrations currently permit anonymous TEST links as
well as PROD, and both can create executions. No intentional link behavior is
changed here. Before enabling restricted TEST access, define whether test links
are owner-only, current organization member or explicitly shared expiring
capability; then verify auth/session binding without exposing production access
or assuming consent for breaking current test links.

Form submission records separately encrypt answer maps, but root execution inputs
and paused task execution answer data remain existing distinct plaintext storage
paths. A genuine production privacy cutover must classify/retain only required
inputs, and confirm that execution consumers, UI, queue, retry, audit, history,
and retention support the same protected representation. No blanket migration,
data purge, silent field stripping or claim of encrypted end-to-end payloads.

Regression: live MVC handler with scoped advice and real JSON binding;
oversized PROD/TEST landing and step deny without service calls, exact UTF-8
byte boundary succeeds, unknown/underreported length bounded stream and early
declared denial checked, invalid config rejected, unrelated handler unaffected.
Run normal PR CI. No production endpoint or data contacted.
