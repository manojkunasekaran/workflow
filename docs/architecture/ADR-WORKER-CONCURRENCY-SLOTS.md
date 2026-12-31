# Dormant tenant worker-concurrency slots

## Scope

Daily/monthly admission quotas charge accepted roots once. Worker
concurrency is a distinct simultaneous occupancy constraint, not another
execution transaction charge. This slice adds a strict initial claim
method to the dormant Mongo worker lease store. It is not a Spring bean,
live consumer, admission route, billing feature, recovery process, or
policy administration API.

Use `claimWithTenantConcurrencySlot` only from a future trusted broker
consumer after complete readiness and cutover. Generation-zero admitted
PRODUCTION root and matching durable admission/due dispatch must agree;
same root/tenant/version/fence invariant as the initial worker store.
Tenant is the stored admitted organization, not a broker-provided
authorization grant. No rejected claim mutates root, quota, slot or audit
state. Both a confirmed SENT intent and a legitimately delivered
pre-confirm LEASED intent are supported by the dormant worker design.

## Guard and inventory contract

The existing organization-scoped `execution_policy_guards` row is the
shared serialization document. The established `_id` is the tenant
identity; optional redundant `organizationId` must be the same scalar
string if present (absence is valid legacy schema). Both staged and
marker-free fixture guard queries reject inconsistent or malformed
tenant identity and nonpositive, non-int64 or exhausted policy
revisions (Long.MAX_VALUE), rather than proceeding with an unusable
control revision. In addition to active state and absence of staged
policy/entitlement transitions, strict claims require these **scalar BSON**
fields:

- `concurrencyState: "READY"` (set only by trusted migration/operations
  after authoritative inventory verification).
- `concurrencyEpoch: int64 > 0` (stable inventory generation; no automatic
  resetting or change on a cap edit).
- `concurrencyCap: int64 >= 0` and `concurrencyInUse: int64 >= 0`.
  Zero cap denies a new worker; if lowered below current use, existing
  occupancy remains and new claims deny. A cap writer must advance the
  policy revision under the same guard CAS and preserve inventory/count.
  There is no automatic cap initialization/default or live writer.

Provision `execution_concurrency_slots` in an explicit migration, no
automatic upsert or production bootstrap. Unique built-in scalar root
`_id` identifies one held slot per root; persist tenant, root id, generation,
worker fence, HELD status, inventory epoch and policy revision, acquiredAt.
The root has explicit matching `concurrencySlotHeld` and
`concurrencySlotEpoch` fields. A pre-existing row (including malformed
or unexpected tenant) denies, never replaces or silently reuses.
Additional indexed/scoped introspection and collection validators for
tenant/epoch/status and lifecycle are migration gates. Never derive
current in-use count from an unverified inventory or reset it to zero
to permit traffic. Bounded point queries avoid an unbounded scan per
claim; trusted READY asserts consistency established under a quiesced,
audited migration and preserved by the atomic writers.

In the same primary snapshot/majority transaction, CAS the shared guard
on observed revision, epoch, cap, occupancy and readiness; increment
occupancy once, insert immutable initial HELD inventory record, update
the exact QUEUED root to RUNNING with worker fence and slot markers,
append canonical WORKER_CLAIM journal including effective policy revision,
and its delivery outbox. No external work in callback. Concurrent
admissions/claims/policy edits write the same guard, so a competing
transaction conflicts/re-evaluates instead of using a stale cap.
Duplicate/re-delivery cannot consume a second slot. Quota buckets and
admission sequence are unchanged by slot claims. Uncertain or failed
commits return no worker authority, never retry an external effect,
and preserve a possibly HELD slot until authoritative reconciliation.

The original marker-free `claim` remains solely for isolated
pre-slot fixtures. It denies if any concurrency marker exists (including
malformed). It now serializes under the same active policy guard CAS,
incrementing a separate `fixtureLegacyClaimSequence` (not admission or
quota counters) to ensure concurrent marker provisioning cannot race a
legacy claim that writes only the root. Require quiescence and verified
inventory before READY; a live cutover must remove marker-free consumers
rather than relying on this fixture control, including all old
deployments and delivery paths.

## Deliberately unavailable lifecycle

There is no decrement/release, auto-reclaim, expiry reaper, wait, cancel,
terminal transition, or lease recovery here. Lease expiry or an uncertain
effect does not prove a worker stopped. HELD remains HELD and root stays
RUNNING even after expiry; fail closed instead of admitting more work.
Existing heartbeat renews only the exact root token, does not alter
occupancy. Future routes must validate slot identity alongside active
lease/fence in every state mutation. Recovery needs authoritative terminal
or quiescence/effect evidence; release once in the same guard/root/slot/
audit transaction with exact fence and inventory epoch, not merely
decrement based on duplicate completion, expired lease, cancellation
request or uncertain provider response. Paused/wait handling, slot
retention/release semantics and wake-generation reacquisition must be
specified before enabling production.

No mixed legacy/slot writers, global or workspace quotas, queue ACK/NACK,
fairness, backpressure or global scheduling is implemented. Capacity
denial leaves the root eligible but does not prescribe broker ACK; future
retry/requeue must be bounded and disposition-specific. Driver deadlines,
clock trust, partial failure/unknown commit reconciliation and policy
writer migration are prerequisites. Guard hot spots and load/SLO
capacity remain measurable release gates.

## Verification

The isolated Java Mongo fixture verifies two independent clients racing
two admitted roots for one tenant's cap of one, exactly one durable
HELD inventory/root/worker claim; duplicate, wrong tenant, legacy
fallback and cap-zero denial; second tenant independent; cap lowered
below existing occupancy retains inventory after worker expiry.
Malformed tenant/revision/cap, unfinished inventory and conflicting slot rows
deny without changing root or count. Real Mongo validator rejecting
WORKER_CLAIM after provisional guard/slot/root writes proves full
rollback including delivery outbox; subsequent valid claim succeeds.
Daily/monthly bucket documents are compared before and after all claims.
All data synthetic and disposable, no real provider, broker delivery,
live application path or production performance claim.
