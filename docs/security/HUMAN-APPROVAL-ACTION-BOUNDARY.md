# Authenticated action-only human approval

The previous response endpoint accepted a user-supplied `respondedBy` string
and arbitrary unclassified form data, and returned the entire task execution
entity. A configured assignee was display-only. New policy-v1 human approval
pauses are action-only: optional exact internal member account ObjectId (or
blank/unassigned), at most 50 unique bounded ASCII action IDs and a known
outcome. Nonempty reviewer form schema, unsupported free-text/email/team
assignee or malformed actions fail the task with a fixed configuration error
before pausing. Configure structured data as a separate governed FORM task;
payload encryption/classification/retention is a separate release gate.

The response route accepts a JSON decision with bounded actionId only.
A legacy respondedBy field is deliberately ignored, never used as authority
or persisted. Nonempty formData is rejected, not silently dropped or captured.
The controller-scoped 4 KiB cap reads at most cap+1 raw bytes before Jackson;
deployment must also enforce ingress time/connection limits. The receipt
contains run/attempt/task identity, closed task/status/outcome, action ID,
actual server-authenticated account ID and response time, no task payload,
arbitrary error, configuration, title, email, assignee or session digest.
Successful responses are no-store; request validation diagnostics are fixed.

Authorization occurs at the action boundary: the server context from the
verified session filter is rechecked against the exact active session row,
actor and current explicit organization membership role (MEMBER or
ORGANIZATION_ADMIN) before loading any root. Platform-operator authority alone
is not membership. The existing root repository lookup is tenant-scoped;
the selected attempt must match exact root ID, workflow definition/current
task, HUMAN_TASK type, paused status and new action-only execution policy.
Assigned approval requires the exact current internal account ID; unassigned
approval still requires explicit membership. No lookup by user-supplied
identity, email or team label. Historical paused tasks without policy v1
cannot safely be relabeled as action-only; affected tasks require reviewed
operator reconciliation, not automatic migration or deletion. Historical
respondedBy values are not newly certified.

The frontend removes the editable responder name and extra-field capture,
preserves actual configured decision buttons only when the run carries the
new supported response policy and caller's current organization membership
matches. The backend remains authoritative even if the UI is bypassed.
On unconfirmed HTTP response it requires refresh/reopen before retry.
Studio guidance rejects legacy unclassified reviewer fields and ambiguous
assignment; it does not silently convert existing configured fields.

This is not durable exactly-once human continuation: the legacy task document
save, root transition and dispatch remain separate operations; concurrent
responses, session/member revocation, worker claim and continuation require
coordinated transactional source and generation fencing. The task response
metadata is not the canonical immutable change audit. Existing canonical
request handoff may cover the route independently (event means request
admitted toward handler, not successful response); do not claim a committed
business effect or delivery. Existing task detail GET, legacy execution
outputs/raw stored payloads, old approval records and form data retention
remain independent security work. No production data migrated or deployed.

Tests: actual core executor rejects unsafe assignment/schema; service
regressions verify actor, scope/membership, wrong task/assignee, unclassified
payload and historical policy rejection. Existing actual E2E pinned-version
approval now uses explicit unassigned fixture, rejects arbitrary form data
and oversized body while still paused, sends forged responder and checks
server account in closed response, then verifies original pinned routing.
Frontend signed-in/assignment regressions verify action-only request and
no responder input. Local Maven/Docker/JS test runners unavailable; actual CI
needed before judging outcome.
