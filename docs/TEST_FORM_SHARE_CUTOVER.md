# TEST form share cutover

Published forms keep their existing anonymous PROD behavior. Signed-in TEST forms
require a valid current-organization membership, and cookie-authenticated
submissions require a trusted Origin or Referer. A copied predictable TEST URL is
not an external authorization capability.

## Source and immutable graph boundaries

The TEST registration `sourceDraftVersion` is candidate provenance, not an access
grant. Legacy rows, inactive TEST registrations and PROD registrations have no
candidate revision. A positive marker identifies the saved draft revision
observed by registration sync. Concurrent legacy writers may produce the same
draft revision; the marker alone is not a concurrency fence.

The separate `test_form_draft_snapshots` collection stores opaque TEST_DRAFT pins.
It must not enter the published/backup workflow version collection, numeric
version allocation, history list, get-version or restore semantics. Snapshot
capture must use the same verified client and snapshot transaction as the
current actor/organization authority, exact registration/draft read, issuance,
link/pin persistence and canonical audit/delivery writes. The writer is insert
only; an uncertain commit requires authorized idempotent reconciliation.
Schema must be provisioned explicitly. No application startup, request or
candidate marker creates READY authority.

The stored graph fields are classified workflow data. They may include sensitive
task parameters, variable values or other literal inputs. This is not a
secret-free metadata store. Before enabling capture, provision managed
encryption at rest (including backups), narrow service/database access,
metadata-only audit logging, access authorization, size limits, retention and
deletion policy. Preserve snapshots for live/running/historical executions and
unexpired shares; do not silently delete pins for already accepted runs.
Never store a form session signing secret, external bearer token or arbitrary
request metadata in this snapshot collection.

## Coordinated writers

The legacy source writer interlock uses `workflow.api.source-writer-mode`.
LEGACY is the backward-compatible default. DURABLE_REQUIRED or unknown/missing
mode must reject covered legacy mutations before persistence, trigger calls or
audit side effects. It does not enable guarded writes. Denial-only coverage:

- WorkflowDefinitionService create, update, publish, unpublish, restore, delete
  and ephemeral Studio test-node document creation/deletion.
- IntegrationService create, update, publish, deprecate, delete (including
  use-case bulk detach), assign and remove use cases. Integration metadata
  changes can increment draftVersion without syncing the TEST registration.
  Until a coordinated resync, sharing must deny stale candidate revisions.
- FormRegistrationService TEST/PROD sync and registration delete/deactivate.
- Existing organization member mutation interlock remains independent.

Before READY, inventory and coordinate all other source writers and background
or administrative paths (account and session lifecycle, organization lifecycle
including bulk membership deletion, member/role writes, direct repository
writers/migrations, workflow cleanup, trigger activation/registrar state). Drain
in-flight legacy writers and mixed-version pods; prohibit direct unfenced
production data writes. Coordinated writes must use exact actor/tenant scopes,
shared source guard mutation, actual source change and canonical audit in the
same transaction. Reconcile existing source rows, future pinned-source records,
indexes and schema in a separately approved migration; never make READY from a
read-only observation. Do not flip DURABLE_REQUIRED to test production unless
the outage/rollback is explicitly planned.

## Runtime and exposure gates

An accepted TEST root must carry a dedicated opaque snapshot tuple: snapshot
ID, registration ID, positive source draft revision and exact BSON-millisecond
registration timestamp; same tenant/workflow and FORM trigger, never a numeric
published version. All runtime graph consumers must resolve that exact tuple
with no mutable fallback. Any partial/mixed pin or missing snapshot is denied.
Existing unpinned internal TEST runs remain legacy until explicit cutover.

Share creation, revocation, access and root acceptance require canonical
metadata-only audit and delivery records; raw form answers and bearer tokens
must not enter these events. Never expiry is permitted only by tenant policy;
all shares remain independently revocable. Share verification must use current
policy, source readiness and token digest inside the actual operation's fenced
transaction. Re-check the selected share and pin on every external GET and POST;
queued/root side effects must not precede durable authorization and TEST quota
accounting. A revoked link must not revive after reconfiguration.

Historical TEST graph reads are denial-only until a canonical committed
authorized-access event and delivery record precede projection (not a claim the
browser received or viewed data). Use the existing masked workflow DTO contract
and exact current tenant membership; public bearer links must not read the
historical graph endpoint. Missing graph or authorization must never fallback to
the current draft in Studio.

Release requires actual Mongo replica-set transaction and failure tests,
source-writer drain/rollback, negative tenant/auth/expiry/revoke tests, immutable
pin across edits, runtime worker execution and paused-step resume on the exact
snapshot, quota and audit evidence, managed graph data protection, and real
browser acceptance. The candidate marker, isolated READY fixture and staged
reader/writer are not proof of a production-enabled share flow.
