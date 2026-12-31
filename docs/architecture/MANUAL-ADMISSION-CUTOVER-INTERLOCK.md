# Manual execution admission cutover interlock

**Status:** isolated safety interlock on baseline `8677b7c`. This is not the durable root API or a quota enforcement rollout. No application/production deployment config changed. No user, token, graph, provider or database contacted. The staged source-backed manual admission contract [b4070fc](https://github.com/manojkunasekaran/workflow/blob/b4070fc5fbdd80bd6c90940cbb40d6f04ff98069/docs/architecture/DORMANT-MANUAL-ADMISSION-SOURCE-AUTHORITY.md) and isolated QA composition `49c8b42` are prerequisite evidence; never merge the QA branch.

## Why no live adapter yet

The current `POST /rest/executions/{definitionId}` delegates to a caller-scoped service that saves an ordinary root and immediately dispatches (SYNC or ASYNC). It does not carry a verified actor binding into the staged authority adapter, pin the current publication for this manual entry, atomically validate and persist full inputs and execution graph, record quota/admission/idempotency, or guarantee durable dispatch/claim/ACK. The staged source-backed adapter accepts only a tightly bounded OAUTH member and empty-input ASYNC manual root in an isolated transaction, with no live auth/session or runtime worker. Plugging that into the controller now would break semantics or create inconsistent legacy/durable mixed writers. Reading a membership and pin in a primary snapshot is not enough to serialize concurrent revocation/publication writes across documents.

Use existing typed `WorkflowApiProperties.Execution.manualAdmissionMode`. This is a narrow service policy, not a new auth mechanism or caller-provided capability:

| Value | What happens in this code |
| --- | --- |
| `LEGACY` (existing compatibility default) | Existing legacy manual operation unchanged. **Not** protected by the staged quota or durable admission system. |
| `DURABLE_REQUIRED` | Reject legacy manual creation at all guarded entrances, before resource or actor lookup, driver save or dispatch; no durable provider/bean is installed. Fixed 503 `MANUAL_ADMISSION_UNAVAILABLE`, `Manual execution admission is unavailable.`, `Cache-Control: no-store`. No resource/caller detail, no Retry-After guess, no fallback. |
| Any unsupported value | Typed enum binding fails startup; an unexpected null in code fails closed. No enabled-durable mode exists. |

Administrative configuration only, not an API setting: e.g. `--workflow.api.execution.manual-admission-mode=DURABLE_REQUIRED` on an isolated test API. Do **not** deploy that setting expecting quotas to work. On the existing deployment, leaving it at LEGACY is unchanged and does not imply enterprise safety. Do not accept header/body identity, organization, idempotency token or requested version as proof of authority. The selected mode is static for deployments; no rolling mixed-mode or dynamic feature toggle protocol is claimed.

## Covered boundary and limitations

- Existing manual POST, both SYNC and ASYNC: guard at `WorkflowExecutionService.triggerExecution` (all overloads). Caller-scoped sync helper also guarded regardless of supplied source label. `triggerExecutionForOrganization` and `triggerSyncExecutionWithTimeoutForOrganization` guard explicit MANUAL or null (null becomes MANUAL). A caller-supplied alternate label in caller-scoped code cannot bypass this.
- Existing Studio `POST /rest/workflows/test-node`: guard before saving a temporary draft; direct `triggerTestExecution` independently guards. No test root is silently moved into a production pool.
- Existing `POST /rest/integrations/{id}/insights/retry-failed`: guard before batch/source reads/copies. Do not hide unavailability in a successful HTTP batch result. The explicit old pin retry is not a new authorized durable manual admission until policy supports this operation.
- Read endpoints, legacy auth (including org scope), and existing explicitly organization-scoped **non-manual** background ingress remain unchanged. Form/human continuation is not new root admission and is unchanged. The manual interlock is **not** a global quiescence switch; do not market this as complete quota protection or safe live cutover while alternate paths remain.

Tests use real MVC controllers, actual services and general controller advice with isolated repository/transport mocks. They prove fixed 503/no reads/writes/dispatch with syntactically valid requests regardless of synthetic auth context/headers, both ASYNC/SYNC, Studio temp draft and batch retry rejection; direct overload and null-mode checks; exact legacy dispatch, read and explicit background contracts preserved; unknown config fails binding. Standalone tests intentionally do not run auth filters; they prove interlock denial independent of authentication, not verified OAuth session/CSRF or tenant authorization. Actual cross-tenant membership+pin evidence remains the isolated source adapter tests, not a live API test.

## Future cutover sequence, not implemented

1. Inventory and quiesce **every** new root ingress and continuation/retry producer (old API nodes, timers, broker consumers and in-flight writers must be drained or fenced). Use a coordinated authoritative gate; the current manual-only interlock cannot establish global quiescence. Prevent all legacy writes and dispatch from coexisting with durable admitted roots.
2. Validate/prepare indexes, org and membership/authority revisions, migration of existing roots and immutable published snapshot mappings. Bind a trusted actor only from the real server session OAUTH principal and selected authorized org (no ambient platform-admin bypass). Guard-serialized account/session/membership revocation and publish/unpublish/edit/delete/transfer writers must share the admission transaction's fences. Snapshot reads alone cannot guarantee revocation ordering.
3. Define explicit ingress request contracts and validate bounded inputs, graph and exact current/pinned published version before charging. Persist immutable execution intent plus classified/envelope-protected requested input data separately where needed. Store keyed idempotency fingerprint and actor/tenant/scope, not raw payload, token or attacker-controlled labels. Manual ASYNC must produce minimal accepted/replay DTO, old SYNC waits for the same admitted root or explicitly declines until safe; unavailable means 503, no legacy fallback. Hidden foreign or revoked resources use generic denial/not found, authorized quota exhausted uses documented 429, idempotency conflict 409, unknown commit reconciliation never a second charge.
4. Converge new roots to same durable transaction once per intent. Distinct authority/idempotency sources are mandatory:

| Ingress | Required authority/identity |
| --- | --- |
| Manual API | Verified current OAUTH actor membership, exact current immutable publication, bounded payload/schema, stable retry key. |
| Scheduler | Verified registration owner/pin/revision, intended UTC occurrence; no current-draft/global fallback. |
| Webhook | Signed/replay-checked exact registration, stable event id; no external ACK ahead of durable admission. |
| Poll/reprocess | Verified owner/config/pin, stable source item or batch cursor; no cursor advancing ahead of accepted root. |
| Landing form | Verified registration/env and signed nonce; durable new root once. |
| MCP invoke ASYNC/SYNC | Verified scoped service credential/registration/pin, stable request identity, recheck same transaction; no ambient org. |
| Studio/node test | Verified member, immutable draft snapshot/input policy and separate TEST pool; do not masquerade as production. |
| Insights user retry | Explicit distinct authorized new root/key, correct historical authority/pin and input retention, not accidental redispatch. |
| Form step, human action, worker wake/resume/retry | Same authorized root and occurrence, generation/fence + durable wait record, no new root charge and no hidden duplicate external effect. |

5. Bring up real worker ownership/concurrency slots, broker-confirmed dispatch, durable occurrence/attempt/checkpoint, immutable terminal/cancel/wait/wake/recovery and slot release (only authoritative terminal state). Unknown external side effect remains blocked for reconciliation, not retried automatically. Real broker ACK, crash/lease/failover/unknown commit and audited quota/serialization/load/security gates before readiness can ever become true. Production operator rollback must first quiesce all ingress/workers, reconcile accepted intents/outbox/held slots/fenced attempts and prove no durable root can later be reclaimed by a legacy writer; never toggle LEGACY after ambiguous admission. Historical accepted roots must remain inspectable consistent with retention/authorization.
6. Only then introduce a real durable provider and readiness contract; change this interlock to route exclusively to that provider after the whole-run approval. No provider here is simulated as ready. Revisit external effects, crypto/key management/classification, ops runbooks and UI bounded error states.

## Verification and security scope

No new dependencies, no authentication/session/cookie/CORS/CSRF changes, no raw request data captured and no network, token or product data handled. No explicit new HTTP routes or role permissions, no database or broker config. Changed behavior is only an administrative denial switch, fixed error, and early rejection of manual retries/tests while required. Existing LEGACY scope is deliberately unchanged, not a security certification.

OWASP API checks for this change: (1) object-level: required mode denies before any lookup regardless of ID; existing scoped read/legacy not changed. (2) authentication: no new trust accepted, unchanged filter, synthetic context no authority. (3) properties: no new input/output DTO or caller switch; fixed 503 only. (4) resource: denial before reads/writes/dispatch/temp drafts/batch, future bounded size/rate/quota gates not implemented. (5) function authorization: no new functions enabled, existing role rules unchanged. (6) sensitive business flows: no new manual root/worker via guarded path in required mode, alternate paths explicitly out of scope. (7) SSRF: no egress. (8) configuration: exact typed modes, invalid fails startup, required mode cannot enable an unverified provider. (9) inventory: existing routes and all ingress gap list above, no duplicated endpoint. (10) unsafe API consumption: no new outbound API or connector intake. Existing request parser and auth issues are separate changes; no raw details in new rejection path.
