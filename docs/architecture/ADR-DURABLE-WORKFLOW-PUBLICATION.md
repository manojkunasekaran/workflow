# Runtime publication pin integrity and durable publication cutover

## Implemented boundary

A workflow version is a history record, not automatically an executable
publication. Both `PUBLISHED` and `PRE_RESTORE_BACKUP` are legitimate
historical snapshot types. Previously `PinnedWorkflowDefinitionResolver`
passed either to `WorkflowVersionSnapshotMapper.toReadOnlyDefinition`,
which intentionally constructs a read-only definition with status PUBLISHED.
A malformed or stale execution pin could therefore execute a restore backup
that was never published.

The runtime resolver now requires a positive explicit pin, a nonblank
definition identifier, snapshot type PUBLISHED, matching workflow/version,
and a nonblank snapshot tenant. Scoped executions must match their tenant
exactly. No invalid pin falls back to a draft. This check precedes the
engine's RUNNING claim, event publication and task processing. It does not
compare the pin with the **current** published pointer: already admitted
executions must continue to use their original valid snapshot after
republish or unpublish. The shared history mapper and restore operation
retain their behavior, including restoring pre-restore backups into a draft
or explicitly publishing a *new* immutable version.

Compatibility retained: unpinned test/draft execution still follows the
existing draft lookup; existing executions with no org still use the
legacy resolver lookup, but only a valid PUBLISHED tuple with a nonblank
snapshot org is accepted for a pin. No new callers should create org-less
or unpinned production executions. Without trusted tenant identity the
legacy path is not a complete authorization boundary; retire it only after
proven migration and admission cutover. Malformed queued rows are left
unclaimed, not executed or silently repaired; reconcile them from
authoritative evidence (never substitute current draft content). Admission
should also validate the snapshot **type** before charging quota or
dispatch; the present change is a defense-in-depth runtime guard only.

This candidate changes no REST endpoint, registration, active pointer,
authentication, external provider call, data migration, or schema. Existing
tenant-scoped query and error class are retained, no raw content or new
credentials are logged, no new library dependencies. Tests cover the exact
tuple, missing/backup type, owner mismatch, invalid numeric pin, legitimate
draft and legacy paths, and the real engine entry before claim/task/event.
The additional unit tests do not establish real MongoDB atomicity or
distributed delivery guarantees.

## Proposed durable publication architecture (not active)

### Observed failure windows at development baseline 8677b7c

- `WorkflowDefinitionService.publishWorkflow` and restore-with-publish
  allocate a snapshot, save the mutable pointer, then synchronously call
  trigger activation, PROD/TEST form synchronization and the audit service.
  Unpublish/delete do the reverse external operations first. A MongoDB
  transaction cannot cover provider HTTP effects, scheduler runtime state,
  or another process's in-memory catalog refresh. Verify the actual Mongo
  transaction manager/topology, not just annotations, before cutover.
- Concurrent draft/save/publish/unpublish/restore can overwrite mutable
  definition state via whole-document save. A unique version index
  prevents duplicate version keys, not stale pointer writes. Duplicate
  key retry in an already aborted Mongo transaction cannot safely allocate
  a fresh version within that transaction.
- `TriggerActivationServiceImpl.sync` disables non-target runtime types
  then activates the target. Old working external subscriptions may be
  disabled or new ones created even when a later form validation/audit
  or database commit fails. Local registration keyed only by workflow id
  does not prove current generation or tenant/snapshot consistency.
- `WebhookSubscribeService.onSync` uses the new definition/config to
  unsubscribe an existing external subscription when its fingerprint
  changed. Deactivation resolution can select the current publish/draft
  before matching the old fingerprint and, on absence, choose another
  historical subscribe configuration. These windows can unsubscribe at a
  wrong endpoint or discard evidence of an unresolved remote subscription.
  Do not silently retry or substitute historical/current data. Do not
  partially move only one call to after-commit: that creates a lost-intent
  window instead of durable reconciliation.
- PR #17's snapshot-first migration and required unique compound index
  are prerequisites, not a multi-instance publication transaction.
  MCP tenant/pin catalog migration remains an independent prerequisite;
  do not enable its old global catalog.

### Source of truth and command transaction

Use the proven Mongo replica-set transaction/majority infrastructure
from the admission work and append-only canonical journal. Normalize
stable tenant, actor/authorization revision, workflow id and idempotency
key plus request fingerprint (no raw payload). A command carries expected
draft/edit revision and publication generation, not a client-selected
version number. Compare-and-set a monotonic control revision and expected
publication state in the same transaction. Validate current authorization,
definition, workflow inputs, registration constraints (including unique
name/slug ownership), and immutable snapshot. Allocate the next monotonic
positive version under that control revision, explicitly reject exhaustion,
and **insert** the immutable snapshot. A restore with backup/publish writes
all required snapshots atomically. Do not replace existing versions.

The same transaction records:
1. Updated definition pointer/status, control revision, desired monotonic
   trigger generation and operation-idempotency ledger.
2. Desired registration state for that generation, exact tenant/workflow/
   PUBLISHED pin, and preflight uniqueness reservations as needed. TEST and
   PROD form state have distinct identities and generation rules.
3. Immutable journal action/outcome for publication desired state,
   audit delivery record and unique trigger reconciliation outbox intent.
   No provider callback HTTP or scheduler refresh in this transaction.
4. On unpublish/delete, a tombstone and disabled desired state, retaining
   immutable snapshots and the prior applied registration until cleanup
   reconciles. Already admitted pinned executions keep their original
   scope; reject new ingress immediately at commit.

A transaction abort writes none of these records. Retry a transient
transaction from the beginning with fresh reads; a stale expected revision
returns a conflict rather than silently publishing the changed draft.
Unknown commit retries the same session/transaction commit within budget,
then majority lookup of the scoped command ledger before representing
the state as failed or inviting another command. Idempotency conflicts
return a bounded safe error; replay yields the original accepted operation
and publication version without repeating audit or external effects.
Separate validation failure and security audit policy follows the canonical
audit ADR; never store raw secrets, request bodies or provider responses.

### Applied state and generation-fenced convergence

Run a bounded dedicated reconciler over a durable due-intent index with
conditional lease, fencing token, bounded attempts/backoff, and
quarantine. For every update verify exact tenant/workflow/generation,
desired pin, operation id, current lease owner and monotonic fence.
Use trusted-primary clock/lease readiness before enabling. No stale
completion may overwrite a newer registration. Expose desired versus
applied status separately (pending, active/disabled, retryable, uncertain,
operator action); an accepted publish command is not a promise of working
external subscriptions.

Persist an applied external-subscription binding with exact old immutable
snapshot and config fingerprint, provider identity and encrypted remote
subscription identifier (if needed), and operation correlation. Resolve
**only** this binding for destructive cleanup; never pick a draft, newest
history record, or unmatched fingerprint. Pin config/provenance safely:
no raw credential/secret in outbox, journal, or status UI. Use current
authorization and versioned key references from the credential service.
If the authoritative binding is missing, disable local ingress and
quarantine cleanup for reconciliation without guessing the remote target.
When provider supports verified idempotency, use stable operation identity.
For ambiguous remote success without an idempotent provider/reconcile
operation, do not blindly retry; persist OUTCOME_UNKNOWN and retain
evidence for audited operator recovery. Network failure is not proof that
the provider did nothing. Keep separate durable applied-intent outcomes
and immutable audit records; do not rewrite the desired-publication audit.

At every production ingress (schedule, poll, webhook, PROD form, MCP,
manual published run), revalidate exact current desired/applied tenant,
workflow, generation and PUBLISHED pin. Generation stale, inactive or
unknown applied state fails closed. Bind auth/replay and execution quota
admission atomically to this tuple. A callback token/signing key alone
cannot authorize a superseded publication. Existing roots retain their
admitted snapshot and never recharge on resume. Scheduler/cache and catalog
must be reconstructible from durable state; distinguish registration
availability from immutable execution pin validity.

### Migration and evidence gates

1. Inventory actual write/read paths and legacy producers, verify
   snapshot-first migration and named unique binary index. Detect
   missing/ambiguous tenant/pin, duplicates and stale external references.
   Back up and quiesce trigger traffic/edits before authoritative mapping.
   No reconstruction from mutable drafts and no guessed unsubscribe.
2. Add compatible staged control, intent, journal, ledger and
   applied-binding stores with exact tenant/index/validator contracts.
   Load only verified matching historical records. Reconcile ambiguous
   old registrations in disabled/quarantined state. Document reversible
   migration and backup/restore; do not drop older data to pass readiness.
3. Prove transaction and reconciler independently in isolated Mongo/Rabbit
   infrastructure (no real provider credentials); fake provider with
   controllable effect, timeout, duplicate, delayed response. Verify
   worker/process replacement and restart, failpoint rollback and majority
   replay. No mixed old/new writers; shadow compare read-only before
   disabling legacy paths, then a controlled cutover of **all** ingress and
   writers. Do not turn on a subset of new routes beside unfenced legacy
   writers. Rollback must keep traffic closed unless durable state is
   reconciled, not revert to accepting stale registrations.
4. Required concurrency cases: simultaneous publish with same/different
   idempotency keys and expected revision; concurrent edit/restore/unpublish
   racing publish; one committed pointer and unique immutable version(s)
   with journal plus intent; same-key replay no duplicate snapshot/event;
   stale revision returns conflict and no remote mutation.
5. Failure cases: abort between snapshot, pointer, journal and outbox;
   unknown commit label and successful commit/lost response; crash after
   commit before reconciliation; remote success/lost reply; stale lease
   finishing after new generation; wrong tenant/pin/fingerprint; callback
   from old generation after unpublish. All must deny or converge without
   stale local mutation, tenant leak, duplicate quota charge, unsafe
   destructive remote retry or logical audit duplication. Provider lack of
   idempotency explicitly limits automated recovery.
6. Verify form TEST versus PROD isolation, scheduler and poll restart,
   webhook subscription change to different endpoint using the *old*
   authoritative binding, orphan cleanup quarantine, disabled MCP until
   tenant-aware auth/registration, execution resume after republish and
   deletion. Run real three-node failover and bounded concurrency/latency
   tests; instrument queue age, reconciliation lag, attempts, uncertain
   counts, audit delivery lag and tenant denials, with no secret labels.

These are release prerequisites, not completed production features. Review
the control model with execution admission/worker and MCP owners before
implementing live cutover. No production infrastructure or external service
was modified by this candidate.
