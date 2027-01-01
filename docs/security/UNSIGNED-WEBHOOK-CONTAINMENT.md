# Unsigned webhook containment

Historical NONE verification mode is retained in stored definitions and
published version history, but is unavailable for execution. A callback URL,
a recorded historical acceptance actor/time and a stored organization
preference are not current coordinated admission, tenant quota, replay or
canonical audit authority. The current legacy ingress dispatches separately
from deduplication and canonical quota admission. Its pre-authenticated
rate limiter is not a durable tenant execution quota.

Active unsigned callbacks are rejected by the resolver before body reading,
verification diagnostics or dispatch. The verifier and direct inbound
execution service also reject unsigned delivery. Challenge mode remains
GET-only and its successful text/JSON response bytes/content type are
unchanged. HEADER_SECRET and HMAC_SHA256 verification behavior is preserved,
including body-only legacy signatures and optional timestamp-signed delivery;
timestamp arithmetic now rejects overflow rather than bypassing the replay
window. This does not certify verified legacy delivery as durable replay-safe:
atomic admission/idempotency, tenant quota and canonical accepted-event
journal/delivery still require coordinated rollout.

NONE is unavailable for authoring/save/publish/restore and the Studio shows a
disabled option. Existing historical acceptance data is not erased; explicitly
changing a candidate to a verified mode clears stale unsigned acceptance in
that candidate only. Organization settings report effective unsigned delivery
false separately from the saved preference. A previously stored preference
may be explicitly disabled, but enabling is refused before repository effects.
There is no feature switch, preference value or historical actor that bypasses
these denial boundaries.

Unauthorized invalid signature/body requests no longer mutate registration
lifecycle, increment the lifecycle failure count or disable a legitimate
verified webhook. They update a fixed closed-reason, saturating aggregate on
the exact ACTIVE registration/workflow/callback-hash identity; no new failure
log row per untrusted request, raw request/body/event id, token/hash or secret
in diagnostics. Aggregate has one bounded record per registration and no
overflow; legacy stored historic diagnostic logs are preserved. Successful
inbound telemetry updates only its timestamp and legacy success error fields
using the same current identity, never a full stale registration save. If
rotated/deactivated after resolution, telemetry cannot resurrect its prior
token/config/status. This is not cancellation of an already-dispatched
request. Public error responses use fixed messages/status and no-store; raw
duplicate event ID/workflow diagnostics are removed.

Lossless authoritative execution and security audit still need the canonical
transactional admission/outbox architecture. Before reconsidering unsigned
delivery, prove exact current admin/tenant policy, admission rate and quotas,
capability revocation/rotation, replay and authoritative audit with actual
database/worker tests, plus explicit user-facing policy. Do not re-enable via
legacy preference or claim runtime readiness from this containment patch.
