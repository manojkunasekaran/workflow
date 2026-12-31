# Dormant atomic publication desired-state proof (not enabled)

## Boundary, purpose and current authoritativeness

This stack builds on the existing majority Mongo transaction foundation and
`workflowDefinitionId + organizationId + version` immutable snapshot contract.
Read also the publication cutover ADR in PR #31 and pre-effect pin guards in
PR #34. Existing `WorkflowDefinitionService`, mapped `WorkflowDefinition` and
`WorkflowVersion`, and the current mutable production publication pointer are
unchanged. No bean, API, current workflow update, snapshot insert/overwrite,
trigger/form/scheduler/MCP change, reconciliation worker, external vendor call,
or production schema provisioning is introduced.

`DormantPublicationControlStore` is a proof of a separate, staged desired-state
control, not the current system's source of truth and not evidence of an
applied external publication. Trusted provisioning must set an explicit
READY control with verified scoped source status, current published version,
positive draft revision, monotone shadow control revision/generation,
last-published high-water and expected approved immutable snapshot ID/version.
This slice intentionally requires an already-materialized, positively reviewed
new PUBLISHED snapshot. It accepts only the exact approved ID/version greater
than the recorded high-water, reads and validates the original source's
published pin/current draft revision in the transaction, and never reconstructs
an older definition, advances from a restore backup, or republishes a previous
version under a fresh generation. Actual snapshot construction and approval
fingerprint remain future parts of the authoritative publication transaction.
A trusted staging authority, not client-proposed version, establishes that the
approved snapshot corresponds to the reviewed draft. A caller cannot infer
approval from a row merely labeled PUBLISHED. Approval is consumed even on
unpublish, and no approval writer is implemented.

An UNPUBLISH transition moves only the shadow desired pointer to null, retaining
its high-water and original applied-binding role. It requires a trustworthy
previous published desired pin; invalid/missing historical evidence fails closed.
The root/current definition is not changed. Existing applications must not read
the staged pointer or expose it as current state.

## Transaction and security

The existing transaction runner uses primary snapshot reads, majority+journal
writes and bounded transient/same-session commit retries. No additional
dependencies or bespoke cryptographic protocol: the shared HMAC-SHA-256
length-delimited identity encoding uses a separately managed stable publication
key and domain-separated command/control/grant/event/intent identities. Store
only a scoped keyed command identity and fingerprint; no raw idempotency key,
payload, draft, note, token, credential, provider response or external target.

Trusted ingress (not a DTO) supplies verified actor/org/workflow and expected
authority revision. A narrowly scoped staged authority row with explicit
ACTIVE, canPublish, matching revision and bounded monotone fence is required;
missing/malformed/foreign identities deny. No ambient tenant, global privilege
fallback, guessed authority, or new public authorization semantics. The same
transaction touches that authority row with a CAS fence, then CASes the exact
scoped control revision/generation, records desired state and high-water,
and inserts all three independent immutable/mutable evidence records plus a
dedicated reconciliation intent. Authority, control, command ledger,
canonical journal, audit delivery and reconciliation intent are transactionally
all-or-nothing. Accepted audit and intent timestamps use the injected trusted
clock; a clock-readiness requirement remains ahead of external activation.

Replay reads the prior exact scope and fingerprint after authorization from its
current snapshot, checks the actual scoped definition still exists, verifies
the historical PUBLISHED snapshot when present plus original journal/delivery
and BLOCKED intent evidence, including exact prior/new generation and desired pins,
accepted timestamp, fixed canonical action/outcome/actor/resource and matching
metadata, and no due/claimability on the blocked intent. It returns the prior revision/generation/event ID
without modifying any row, recapturing quota or dispatching another operation.
Same-key/different-command is a conflict. No raw integrity/driver diagnostics
or target IDs from a rejected cross-tenant command escape. An unknown commit
returns generic UNAVAILABLE; caller may reconcile with the exact same scoped
command, same key/revision/generation and current authorization. No arbitrary
new key, rebase, assumed failure or external replay. This proof does not
inject commit-success/response-loss faults; see existing transaction label
injection gate, not assurance of all partition outcomes.

Scope includes exact scalar types after Mongo equality (arrays and numerically
equal wrong types do not pass). The existing actual version unique binary
compound index is inspected before constructing the store and hinted in
bounded exact lookups. Controls have a unique scoped identity; staging helper
only creates known-empty fixture collections and canonical indexes. The
stage assumes DDL frozen, schema validation, authenticated server context,
and provisioning that verified version high-water/source/pin and approval.
Production cannot simply insert a READY row. The source definition/version
rows are read-only in this proof: actual concurrent definition writes or old
snapshot mutations **must** be fenced by the same transactional control
boundary before enabling. Actual authority grants/revocations must also
serialize with the authority/control writer for this tenant/workflow; a
snapshot replay authorization check is not instantaneous revocation of an
already-returned read. The staged grant rows are synthetic proof, not
application membership mapping or authentication.

## External reconciliation remains BLOCKED

Every accepted generation inserts a uniquely scoped immutable desired intent
with previous **desired** generation/version and the desired version/state.
Status BLOCKED and reason APPLIED_BINDING_UNVERIFIED; no due time, lease,
provider target, credential or dispatcher. This is durable evidence/enqueue
boundary, not an executable vendor command or evidence of actual activation.
Previous desired is not previous *applied*. No automatic transition out of
BLOCKED, no external effects. Applied state must be separately proven from the
exact old immutable registration snapshot/config fingerprint/tenant/generation,
provider, encrypted remote subscription identifier if needed, and current
authorized credential reference before any external cleanup. Never substitute a
draft/newest version or infer successful activation from a desired event.
Unknown prior binding or external outcome must stay quarantined for
operator reconciliation. Future generation-fenced leased outbox with typed
provider idempotency and outcome uncertainty, separate applied counters and
full ingress gate, no old registration fallback, actual atomic
definition/snapshot+canonical desired write, authorization and source writer
serialization, entity/index migration and rollback after quiescing are release
requirements. TEST and PROD form/schedule/MCP states must remain separately
identified. Nothing here enables current routes or accepts production traffic.

## Verification

Branch-only hosted isolated replica-set Mongo fixture runs the exact new Java
IT together with the existing five transaction/admission/quota/source-authority
ITs (explicit XML assertions, no silent skip). Real Spring-mapped definition/
immutable snapshot, missing/nonunique/partial index denial, exact expected
revision/generation/source draft+pointer, invalid type and foreign pin denial,
two independent clients at same revision exactly one winner, same-key
conflict/replay reauthorization and evidence corruption refusal, real server
validator rejects final audit delivery insert and rolls back every previous
write, unpublish monotone high-water and preserved immutable source definition
and version. Revocation/source checks sequential in the synthetic fixture, not
proof of real application authority writer race serialization or vendor behavior.
No new endpoint, credentials, session handling, HTTP action or real production
data. Existing auth, CSRF, CORS, egress, API and deployment controls unchanged;
this stage bounds object/property/function scope, typed metadata, lookups and
database retries rather than implementing a public API.
