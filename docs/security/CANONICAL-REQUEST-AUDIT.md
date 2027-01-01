# Metadata-only sensitive HTTP request audit (v1)

This is a real API interceptor, attached to existing MVC methods through
`@AuditedRequestHandoff`. It covers:

| Handler | Closed resource ID |
| --- | --- |
| GET/HEAD /executions | EXECUTION_HISTORY |
| GET/HEAD /executions/{id} | EXECUTION_DETAIL |
| GET/HEAD /executions/{id}/tasks | EXECUTION_TASKS |
| GET/HEAD /executions/{id}/stream | EXECUTION_STREAM |
| GET/HEAD /audits | ORGANIZATION_AUDIT_LIST |

MVC metadata, not caller-supplied URL text, selects the route (including
normalized paths and implicit HEAD). Session authentication and organization
selection happen first in the existing session filter. The interceptor takes
only that verified context; a transaction rechecks the exact actor, active
organization and expiry on the same factory's current session row. It commits
an insert-only `REQUEST / REQUEST_HANDLER_ADMISSION / ACCEPTED` journal and
its `CANONICAL_PROJECTION` delivery outbox together *before* continuing to
the application handler. A rejected/expired/mismatched session gets 401, a
journal or delivery unavailable/uncertain gets fixed 503; neither runs the
handler. Explicit local DEMO mode is outside this OAuth audit policy and
must never be used for production. No additional OAuth audit-disable flag.

The event means a verified-context request was admitted toward a handler, not
that the resource exists, was authorized, read, transmitted or viewed, and
not that any execution action succeeded. Actual resource authorization still
happens in the existing handler/service. This does not solve concurrent
membership revocation or session switch beyond the observed snapshot and
does not grant a new lease or replace source-writer fencing. It is not a
claim that all routes or denied/authentication failures are audited.
An SSE internal async redispatch may reuse only the original server-owned
committed handoff marker; each externally initiated request starts fresh.

The only persisted request metadata are the closed route enum, authenticated
actor ObjectId representation and active organization ID, server-generated
UUID (event/operation/correlation ID), hash of a namespaced random UUID used
as event identity, fixed producer/domain/action/outcome, schema version and
server times. No raw path or target ID, query/filter values, request body,
headers, IP, cookie, session digest, user agent, exception text, credentials,
workflow graph, execution outputs or provider keys enter this record. Session
digest is used only for exact session verification, never persisted/logged
in this journal. The outbox contains only the fixed delivery metadata.
This action records no business payload, so no payload encryption exception
is needed; storage encryption at rest, tenant-scoped authorization, restricted
audit readers, retention and backups still apply to actor/organization IDs.

## Provisioning (operator-controlled; no runtime DDL)

Before OAuth access to these handlers, pre-provision existing canonical
collections and exact named unique, non-sparse, non-partial, non-hidden,
non-TTL indexes with simple collation:

- `canonical_audit_events`: `partitionType_1_partitionScopeId_1_operationEventKey_1`
  on (partitionType: 1, partitionScopeId: 1, operationEventKey: 1).
- `canonical_audit_events`: `eventId_1` on (eventId: 1).
- `audit_delivery_outbox`: `partitionType_1_partitionScopeId_1_eventId_1_sinkId_1`
  on (partitionType: 1, partitionScopeId: 1, eventId: 1, sinkId: 1).

Use a MongoDB replica set with snapshot transactions, majority-journaled
writes, bounded connection/server-selection/socket timeout and restrictive
Mongo users. The runtime performs read-only bounded index inspection, once per collection
per refresh (not per request); no indexes/markers are repaired automatically.
A single store per API application caches successful index verification for
60 seconds using a monotonic clock. At expiry, one request performs a refresh
(up to two metadata scans, 64 index rows each, 5-second server maxTime each);
concurrent callers fail closed immediately instead of queueing behind a
refresh. A refresh that returns after 12 seconds, an index verification error,
or a data transaction failure denies admission and imposes a 5-second retry
cooldown. Transactions also check that their verification lease is current
before inserts and before initiating commit. No authorization/session result
is cached. A confirmed commit is an actual request event, even if the lease
expires subsequently. Driver network calls must be bounded separately; a
slow blocking driver call cannot be cancelled merely by checking the elapsed
clock, and other callers remain denied while a refresh is in flight.
Collection validators must
accept the exact new REQUEST event schema. DDL must be frozen outside
controlled migration; cached reads are not protection against an out-of-band
administrator dropping/replacing indexes within the TTL. Runtime roles must
be unable to do that and migration must drain all writers. Missing or incompatible collections/indexes/validators
cause the affected requests to fail closed, not silently skip their audit.
Commit timeout is configured; driver operations still need the deployment's
bounded networking limits. There is no blind application retry after commit
uncertainty; reconcile canonical event + outbox operationally. A committed
event with no actual handler effect is valid if a process crashes after
commit. A new HTTP retry is a separate request observation.

Deploy canonical ingestion/projection, retention, index and write-capacity
monitoring before relying on this in production. Journal is append-only
by this producer; do not give application principals delete/update rights
on this journal. Projection delivery remains pending, not a UI delivery or
external sink success claim. The bounded cache removes routine metadata-scan amplification, but the
synchronous transaction still adds a deliberate availability and latency
dependency; measure steady-state and first-refresh p95/p99, transient denial
rate, and journal/outbox growth under load before release.
Do not bypass audit on load. Remaining work includes all other authenticated
and external request routes, denied-attempt security observations with
safe bounded aggregation, actual business action and execution lineage
records, immutable coordinated source writers, event correlation across
HTTP/broker/worker, audit retention/rotation, operational reconciliation
and read-only tenant projection APIs. Existing Antigravity workflow audit
and versioning stay separate and are not rewritten.

## Operator migration checklist (not run by the application)

1. Schedule a controlled maintenance window. Drain API ingress and canonical
   audit/outbox writers; verify a recent backup and restore procedure. Do
   not apply an ad hoc index drop, validator rewrite, or collection conversion
   on live writers. No deployment or production migration is implied here.
2. Verify the exact configured Mongo database, topology and privileges using
   an authorized maintenance principal. The current development URI defaults
   to `mongodb://localhost:27017` (not a production transaction topology).
   Configure the actual replica-set URI, database and bounded driver timeouts
   on all relevant services before admitting OAuth traffic. Ensure primary
   selection and majority/journal availability.
3. Inspect `db.getCollectionInfos({name: "canonical_audit_events"})` and
   `db.getCollectionInfos({name: "audit_delivery_outbox"})` in the verified
   target database, including current validators/options. If missing, create
   each explicitly with simple collation. If present, confirm a regular
   collection, expected validator and compatible schema; stop for reviewed
   reconciliation if invalid or incompatible. Example maintenance commands,
   only after verifying destination and absence:
   
   ```javascript
   db.createCollection("canonical_audit_events", {collation: {locale: "simple"}});
   db.createCollection("audit_delivery_outbox", {collation: {locale: "simple"}});
   ```
   
   Inspect `getIndexes()` on both collections. Create missing exact indexes
   using the reviewed key order and names, not a blanket rebuild. Never drop,
   automatically replace or silently weaken an existing conflicting index.

   ```javascript
   db.canonical_audit_events.createIndex(
     {partitionType: 1, partitionScopeId: 1, operationEventKey: 1},
     {name: "partitionType_1_partitionScopeId_1_operationEventKey_1",
      unique: true, collation: {locale: "simple"}});
   db.canonical_audit_events.createIndex({eventId: 1},
     {name: "eventId_1", unique: true, collation: {locale: "simple"}});
   db.audit_delivery_outbox.createIndex(
     {partitionType: 1, partitionScopeId: 1, eventId: 1, sinkId: 1},
     {name: "partitionType_1_partitionScopeId_1_eventId_1_sinkId_1",
      unique: true, collation: {locale: "simple"}});
   ```

   If a validator currently rejects the closed REQUEST event, review the
   versioned canonical schema migration explicitly. Do not disable validation
   or overwrite a deployed validator to make the test pass.
4. Disable general runtime index creation using the exact existing Spring
   property `workflow.persistence.indexes.ensure-on-startup=false` (for
   example in the production properties file), and separately provision the
   existing required workflow-version, account identity, membership and
   execution-history indexes that startup still verifies. The request-audit
   code does not extend the general startup DDL path or create these canonical
   indexes itself. Review other existing deployment writers before granting a
   production role; do not rely on the broad Mongo `readWrite` role to enforce
   append-only audit. Give this API producer the necessary `listIndexes`,
   exact session read and audit/outbox insert permissions, with no journal
   update/delete or collection/index administration. Give the separate outbox
   delivery principal only its required scoped privileges.
5. Restart the drained API processes after migration to discard any cached
   index verification. In an isolated non-production staging replica set,
   verify the actual handler with a synthetic verified session: one canonical
   event and one matching pending outbox, no raw request material, and fixed
   denial if a required index or the delivery writer is unavailable.
   Verify real role restrictions, backups and measured load. Do not mutate
   production audit records as a smoke test. The current general Spring
   health/readiness response is **not** a certificate of this route's audit
   readiness; before resuming real traffic operator deployment acceptance
   must explicitly establish these prerequisites.
6. Resume traffic only under approved rollout/rollback with monitoring.
   Rollback must keep already committed audit records and preserve the
   fail-closed policy; never revert to unaudited OAuth access as a workaround.

## Verification

MVC regressions use the actual handler classes and session filter, check
scope values and pre-handler ordering, route normalization/HEAD, no stream
subscription/data access on audit failure, separate closed route IDs, and
internal SSE redispatch and explicit DEMO/unauthenticated behavior.
Three deterministic cache unit regressions cover reuse, expiration/error
cooldown, one nonblocking refresh owner under concurrency, over-budget
refresh and invalidation generation isolation. Real isolated Mongo replica-set
integration verifies missing index denial, wrong/stale session denial,
exact canonical event and outbox, no session digest in either, bounded index
scan counts across multiple requests, stale index denial after controlled
fixture DDL at TTL, and real late
delivery collection-validator failure rolling back the journal. Add
`CanonicalRequestAuditMongoIT` to the existing CI real Mongo test list and
XML count assertion (exactly one test, admission package). These tests do
not certify production capacity, network deadlines, source fencing or
actual external canonical projection delivery.
