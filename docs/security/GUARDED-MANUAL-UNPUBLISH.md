# Guarded MANUAL workflow unpublish

This is a deliberately narrow actual source writer. Existing workflow
publication/restore/version/draft and generic unpublish remain in the
legacy service, behind the existing source-writer interlock. A generic
unpublish can contact vendors, unregister webhooks, cancel in-memory
scheduled/poll jobs, revoke MCP tools, and deactivate public forms; a
Mongo transaction cannot atomically perform those external effects.
Do not activate them through this writer.

## HTTP contract and effects

`POST /rest/workflows/{id}/unpublish` in the explicit durable mode accepts
the observed current draftVersion, publishedVersion, and BSON millisecond
updatedAt as `expectedDraftVersion`, `expectedPublishedVersion`, and
`expectedUpdatedAt`. The client normalizes a valid observed timestamp to canonical UTC milliseconds; invalid observed timestamps stop before dispatch. A free-text note is rejected in guarded mode instead
of silently losing it or persisting unclassified payload. Legacy behavior
remains the preexisting service when explicitly selected and is not
production-ready evidence.

The resolved guarded handler independently checks trusted Origin and the
global source/root/manual DURABLE_REQUIRED modes and optional writer bean.
It binds only verified current server actor, organization and session
digest. Within one majority-journaled snapshot transaction, the writer
reauthorizes current OAuth non-platform explicit org admin with matching valid OIDC_ID_TOKEN_V1 session/account grant epoch, verifies the
exact mapped workflow identity and expected status PUBLISHED/revisions/
timestamp, confirms both current draft and exactly unique PUBLISHED pin
are explicitly MANUAL, and performs bounded indexed checks for **no**
trigger or form registration records whatsoever (even historical/inactive
or malformed alternate-BSON-ID references must be reconciled). Missing/
ambiguous snapshot authority, unavailable indexes, preparation/cutover
proof, or guards deny. Current draft trigger type different from MANUAL,
published pin trigger different from MANUAL, or any related registration
requires a different coordinated operation; it cannot use this route.

Both verified actor and organization READY source guards are fenced before
targeted compare-and-set changes only status to DRAFT, unsets
publishedVersion, marks unpublished changes and sets monotonic server
updatedAt and lastModifiedBy. DraftVersion stays unchanged. All numeric
WorkflowVersions, including published and backup snapshots, tasks,
variables, layout and trigger configuration remain untouched. No scheduler
or trigger service is called and no external effects or dispatch occur.
An already accepted run can still execute its authorized immutable pin;
this is not execution cancellation or reauthorization. Future durable
admission must validate the same current source and serialize on these
guards.

Exactly one existing Antigravity UNPUBLISHED audit-view row is written in
WorkflowAuditLogs, using its existing status-change/previous-version/
actor/timestamp contract. The same UUID correlates one canonical
WORKFLOW_UNPUBLISHED journal event and one pending audit delivery outbox;
all three inserts commit atomically with the source CAS and guard changes.
The canonical event and compatibility view omit workflow name/email, free
text note, graph, requests, secrets and session digest; existing display
uses workflow ID and actor ID where optional descriptive values are absent.
There is no second numeric version or second compatibility view row.
No projection-delivery success is claimed.

HTTP 200 is a no-store immutable receipt (eventId, status ACCEPTED,
draftVersion, previousPublishedVersion, committedUpdatedAt), not a current
workflow view. Studio supplies the revision it observed and refreshes the
current workflow separately. Stale expected revisions or unsupported trigger
state return fixed 409; denied scope 404; unavailable/ambiguous commit
fixed 503. Unknown outcome must be reconciled against current workflow and
scoped event+outbox; do not blindly retry. Each HTTP call creates a fresh
server operation UUID, not a client-selected replay key. A committed
unpublish cannot be accepted again using the old expected revision.

## Operator preconditions (no automatic activation)

```properties
workflow.api.source-writer-mode=DURABLE_REQUIRED
workflow.api.execution.root-admission-mode=DURABLE_REQUIRED
workflow.api.execution.manual-admission-mode=DURABLE_REQUIRED
workflow.api.guarded-manual-unpublish.enabled=true
workflow.api.guarded-manual-unpublish.audit-hmac-key-file=/run/secrets/manual-unpublish-audit-hmac
```

The separate guarded bean is default-off. It requires OAuth with secure
cookie, enabled origin/rate-limit defenses, disabled raw web and Mongo
command diagnostics, a protected mounted dedicated stable 32-byte HMAC
key, and the identical Spring-managed Mongo client/database used by source
and audit stores. Do not reuse the credential, external TEST or membership
key; no generated fallback. Use replica-set transactions, restrictive
runtime roles and bounded network/server-selection/socket limits. Schema
inspection has a bounded elapsed budget and at most 64 index descriptors
per collection per refresh, with explicit hints on all absence/authority
lookups; network calls still require deployment-level deadlines.

Before authorized migration, drain all old API/startup/scheduler/worker
and external registration writers across every process, verify backup/
rollback, reconcile malformed identity/index/history rows and enumerate
all authority writers (account/session, membership/org, definition/draft/
publish/unpublish/restore/delete, integration detach/assign, TEST/PROD
registration, vendor callbacks, scheduler, polling and MCP). No mixed
legacy/guarded writers. Existing other operations still deny in required
mode until a coordinated implementation exists. The marker is not
automatically installed, inferred from healthy CI, or considered proof
of all-writer coordination by itself.

Externally provision the following exact simple-collation, non-hidden,
non-sparse, non-partial, non-TTL indexes:
- existing unique membership `manual_admission_member_org_unique` and
  version `org_workflow_version_unique`;
- new nonunique TriggerRegistrations `trigger_workflow_definition_lookup`
  on `{workflowDefinitionId:1}` for bounded absence (no collection scan);
- existing unique FormRegistrations `workflow_env` on
  `{workflowDefinitionId:1,environment:1}`;
- existing nonunique WorkflowAuditLogs `org_workflow_timestamp_idx` on
  `{organizationId:1,workflowDefinitionId:1,timestamp:-1}` and
  `org_timestamp_idx` on `{organizationId:1,timestamp:-1}`;
- existing canonical unique journal partition-operation/eventId and delivery
  partition-event-sink indexes.

Runtime code does not create or repair collections/indexes. Review compatible
validators (existing UNPUBLISHED view, explicit new canonical event). Freeze
DDL outside drained controlled migration. The exact manual-unpublish-schema-v1
PREPARATION_SCHEMA row and manual-unpublish-cutover-v1 external certificate
in admission_schema_preparation must match the store contract. Only after
independent evidence of disabled/drained/coordinated legacy and future
affected source, registration, scheduler and external writers and proper
authority migration may an operator provision a READY certificate and
existing actor/org READY guards. PREPARED is denial-only. Do not set READY
from isolated test results. No production data or markers were changed here.

Tests cover actual mapped mode/origin/revision/receipt behavior, guarded
unsupported/conflict/uncertainty no fallback, real replica-set scoped
proofs, indexed absence, independent duplicate/incorrect revision rejection,
late outbox validator rollback of both audit views and source/fence state,
numerical history preservation and no new registration. CI must explicitly
include GuardedManualUnpublishMongoIT in the real Mongo test and XML count
gate (1 test, admission package). This is not a functioning complete
source cutover; publication, complex trigger unpublish, source identity/
session writers and all ingress still need independent migration proof.
