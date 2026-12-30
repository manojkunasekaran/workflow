# ADR: Centralized execution admission and tenant quotas

**Status:** Proposed, not implementation approval. **Baseline:** `8677b7cbace190cc5787890b6645a84abc843715`. Candidate PR #13 atomic claim (`619a69e`) and PR #15 SSE access (`87e48a6`) reviewed; not assumed merged.

## Decision

One server-side admission boundary owns all root execution creation and exact calendar quota accounting. A transaction is one accepted root run, not a task, HTTP request, delivery attempt or resume. MongoDB with majority transactions is the authoritative ledger; existing RabbitMQ dispatch and Redis signals/cache remain separate. Reuse Spring Data MongoDB, Mongo driver transactions, existing policy guards/index setup and messaging modules. No new paid service/provider.

An accepted root consumes one daily and monthly unit, even if it later fails or is cancelled. Rejected requests never consume either. Same-root retry/redelivery, task retry, WAIT/HITL/form resume and duplicate occurrence do not consume new units. Deliberate rerun of a completed/failed execution is a new root once per intentional action. Future subflows share root but consume task/resource budget. AI authoring/provider token and request budgets are separate, using user/org-supplied provider keys only. Studio node tests/test forms use separate bounded test pool; if configured, combined total ceiling is an additional counter. No user-controlled test flag.

Current tenant is Organization (name and settings); no Workspace entity exists. Start with org quota, do not invent workspace IDs. Future workspace/user/workflow policies narrow scope under verified server-side identity. Platform typed defaults and hard ceiling, platform admin controls ceiling/entitlement; org admin can lower cap within entitlement; missing override inherits, not unlimited. Explicit unlimited only if platform allows and never disables resource cap. Example daily 50, monthly 1000: both must allow same admission or neither increments. Effective calendar timezone is configured IANA zone, default UTC; injected trusted Clock, UTC start/end instants, DST-safe calendar periods. Stage timezone changes at reviewed old-zone month boundary; don't restart active counters on ordinary policy change. Lowering cap affects subsequent admissions; accepted runs continue.

## Verified baseline

- `WorkflowExecutionService.java`: manual/triggered/pinned version lookup converge at createQueuedExecution, but triggerTestExecution directly constructs/saves a root. Form/HITL resume saves status change and dispatches existing execution. No business quota or admission ID. Trigger routes: WorkflowExecutionController, WorkflowSchedulerService, WebhookInboundExecutionService, PollExecutionService, FormPublicOrchestrationService, McpToolInvocationService (sync/async), WorkflowDefinitionService (studio) and IntegrationInsightsOperationsService (failed-run replay).
- Schedule uses minute-bucket distributed lock, not durable event identity. Webhook check/record dedup surrounds dispatch, leaving races/crash gap. Poll dispatches once per item or per batch, requiring cursor discipline. Public form registration and MCP resolved definition own authoritative tenant; don't trust user IDs. Existing version pin must survive redispatch/publish.
- AsyncExecutionMessageDispatcher publishes Rabbit after persistence; SyncExecutionMessageDispatcher calls gRPC with deadline plus ExecutionSyncWaiter. Save/send gap can strand QUEUED. #13 atomic claim prevents competing workers winning initial eligible state transition but not stale PAUSED ABA/delivery, worker leases/fencing and durable dispatch. #15 tenant access before SSE subscribe protects reads; per-tenant SSE connection policy/payload DTO separate.
- OrganizationAdminAccess, PlatformAdminAccess and OrganizationAccess are existing role/context guards. PersistenceIndexConfiguration programs MongoTemplate indexes. No MongoTransactionManager configured. RATE_LIMITING.md explicitly says org/workflow business quota absent; Bucket4j existing pre-auth process-local limiter not a durable calendar ledger.
- API/core Mongo defaults localhost standalone, local Compose provisions no Mongo; QA/E2E compose starts standalone mongo:latest. Prod guide uses external MongoDB URI with majority writes. Rabbit/Redis are existing services. Transactions require replica set/sharded support: provision pinned replica-set QA/local profile, document production topology migration and fail readiness if unsupported; no silent standalone fallback. Verify actual user's Mongo deployment capability before enablement.

## Transactional contract and schema

Common module interfaces/contracts without API dependency: AdmissionCommand (verified principal+org, workflow/version, trigger/environment, root/test pool, normalized fingerprint/idempotency key), AdmissionResult (existing/new root ID, policy decision), AdmissionStore abstraction, typed policy version. API adapters authorize and validate before boundary; Mongo implementation in persistence, no dispatch inside transaction.

1. execution_admissions: unique compound (organizationId, originNamespace, idempotencyKeyHash); unique rootExecutionId. Accepted record includes workflow/version, principal reference/pool, fingerprint, accepted timestamp, policy version and windows. No raw event keys/secrets. Retain dedup identity at least provider/client retry window; document TTL and impact, never delete active records.
2. execution_usage_buckets: unique (scopeType, scopeId, metric, windowStartUtc, windowEndUtc, zone semantics); counter per applicable daily/monthly/test/combined ceiling. Policy revision audit only, not identity reset after edits.
3. workflow_executions: add root identity/pool/admission link, explicit version pin, QUEUED status. Legacy rows untouched until reviewed migration/cutover; never invent historical charges. Backfill only demonstrably trusted ledger records.
4. execution_dispatch_outbox: unique (executionId, wakeGeneration), initial generation 0; durable routing intent by IDs, due time, attempts, lease owner/fence, status, timestamps. No secrets/payload copies.

Transaction: authorize/principal/version/payload bounds, derive scope, period and fingerprint from trusted input + clock; get scoped immutable admission by key. Same fingerprint returns original ID and no counter change; mismatch 409. Read policy revision and serialize against policy edits via guard/CAS touched in same transaction, so stale limits cannot admit after change commits. Platform reductions staged to a defined effective boundary or serialized against affected orgs. Concurrent first-use creates unique counter; conflicts retry whole transaction. Conditionally increment all applicable buckets below cap; any denial aborts all. Insert admission, execution, outbox together; majority commit success only is acceptance. Handle transient write conflict/duplicate key with bounded retries/jitter. Unknown commit outcome retry commit through driver and resolve durable key rather than new ID. If indeterminate, 503 requiring retry same key. Policy unavailable fail closed. Reconciliation compares accepted ledger/counts and alerts drift, never auto-refunds unverified usage; restore consistent Mongo snapshot.

REST 429 RFC9457 decision codes DAILY_QUOTA/MONTHLY_QUOTA/TEST_QUOTA/QUEUE_CAP + Retry-After reset; 409 key payload mismatch; 503 POLICY_UNAVAILABLE with safe retry instruction. No raw errors, secrets or other tenants' usage. Rate limiting separate edge/auth/distributed guard; don't mistake IP or session request limits for quota.

## All root adapters

| Source | Stable identity and refusal semantics |
|---|---|
| Manual REST/UI | caller Idempotency-Key scoped to authorized org/principal/workflow + canonical fingerprint; UI generate once per intentional run, retries same key; missing stable key cannot promise dedup. |
| Schedule | persisted registration and intended UTC occurrence + schedule revision, not wall-clock minute. Denials record skipped or explicitly bounded catch-up, never accidental replay. |
| Webhook | verified registration and provider event ID/verified nonce/timestamp. If no trustworthy identity document limitation. Refusal 429/Retry-After where supported; never mark processed on refusal. Existing check/record optimization not authoritative. |
| Poll | durable registration+source item identity/version or cursor; stable batch occurrence; account once per accepted item/batch. Commit accepted subset and keep refused items retryable, no premature cursor advance; bounded retry. |
| Form landing | signed one-time submission nonce scoped to registration/test environment/session; deny without continuation token on rejection. |
| MCP | authenticated principal/registered tool + client idempotency token; JSON-RPC request IDs alone can repeat across sessions; structured safe quota error/reset. |
| Studio tests | authored invocation key + authorized definition/target; separate bounded test pool. |
| Deliberate rerun | action nonce + old root ID, one new admission, repeat request returns same new root. |
| Resume or worker/task retry | existing accepted root and current wake generation only; no quota charge. |

No legacy direct insert path when enabled. Partial fan-out acceptance must not falsely acknowledge refused or uncertain source records. Store dedup at same transaction as admission, not after dispatch or separate Redis lock.

## Dispatch and resource concurrency

Mongo outbox worker leases due intent with conditional CAS, publishes Rabbit with publisher confirms and mandatory returns, records delivered after confirm; ambiguous send retries allowed. Consumer validates tenant/root/generation before atomic claim (#13 foundation). Worker ownership lease and monotonic fence guard later checkpoint/terminal writes; stale paused wake/expired owner cannot win a later generation. Recovery of expired leases is fencing-aware, never TTL decrement alone. Outbox exhaustion visible and recoverable, not refunded. Root admission exactly-once accounting is not exactly-once external side effects; destination idempotency or at-least-once documented. Sync API waits on the same durable accepted root, no independent dispatch; subscribe/recheck and bounded wait, on timeout return accepted ID/202 or agreed compatible behavior; retry same ID cannot charge again. Pause releases runtime slot and keeps accepted charge; resume reacquires slot. Outstanding backlog cap separate from daily/monthly accepted count; guard queue occupancy atomically and release once with terminal transition. Runtime concurrent slot acquire in claim transaction with heartbeat lease/fence, expiry recovery. Cap paused backlog too.

Resource policies: queue/outstanding, concurrent roots, tasks/iterator expansion, retries, runtime, script CPU/memory, body/output size, per-tenant SSE connections and auth request limits. Apply at engine/edge irrespective of admission. Platform ceilings non-bypassable. Redis may cache policy/read views or rate limit but cannot be source of truth.

## Administration and observability

Platform admin entitlement edit; org-admin view/lower overrides; regular member only own permitted org summary. Scoped GET policy/usage (daily/monthly/test remaining, limit, resets, last updated) and revisioned PUT with audit actor/old/new/effective time. Org UI cannot view global tenant data. Expose accepted/denied by safe reason/trigger, transaction retries, queue/lease occupancy, outbox oldest lag, drift; no tenant ID high-cardinality metric labels or payload/keys in logs. Dashboard uses tenant-filtered usage reads. Threshold notifications opt-in. Accounting survives execution cleanup.

## Implementation sequence / coordination

1. Architecture and engine/deployment agreement (0.5–1 day): defaults, timezone, test accounting, sync response, real Mongo topology and migration.
2. Repository 2–3 days: atomic transaction store, unique indexes, manual idempotency and outbox, real replica contention tests. First vertical slice manual REST behind disabled development flag; not production-ready.
3. Shared adapters 2–3 days: migrate all eight root routes plus deliberate rerun, preserve tenant/version and trigger cursor/dedup semantics. Remove bypasses; never enable only manual quota while other triggers bypass.
4. Parallel engine 3–5 days: durable outbox/wake generation, fencing/leases, sync wait and crash recovery. Coordinate #13 and #15 and Antigravity version/audit paths.
5. Admin/UI and deployment 2 days plus review: scoped policy/usage, readiness/migration, CI load/fault tests, backup and rollback. Enable only after every adapter, engine and topology gate pass. Estimates are agent effort not guarantees. No provider cost.

## Acceptance tests (real replica set required for concurrency)

1. Daily 50, monthly 1000: 100 simultaneous distinct roots admit exactly 50. Daily>=1001/monthly 1000: 1001 simultaneous distinct roots admit exactly 1000 across API instances. Both counters, accepted ledger, roots and outbox match. Day/month independent denial creates no partial writes.
2. 100 concurrent same key/fingerprint return same root, exactly one increment; different fingerprint 409, separate org/principal/namespace independent.
3. Fault after first counter update/before insert/before commit: rollback all. Unknown commit response resolves same unique key without duplicate. Mongo outage returns 503 without dispatch; recovery same key.
4. Exercise actual adapters: schedule overlap, signed webhook replay, poll per-item/batch partial denial + cursor, form repeat, MCP, studio, rerun, WAIT/HITL/form resume + Rabbit redelivery. Stable version pin across publish. Rejected source records retryable, no false dedup/cursor ack.
5. Broker down after commit: durable outbox lag visible; confirm-loss/retry duplicate does not re-execute; expired worker/stale generation/fence rejects late writes. Sync timeout and retry same accepted ID. Concurrent runtime lease limit and recovery, terminal release once, pause/resume reacquire.
6. Real midnight/month reset including DST. Mid-window lower limit serializes; override above entitlement rejected; missing inherits; timezone staged; prior windows unchanged.
7. Tenant/role matrix: member cannot edit limits, org admin cannot exceed platform cap or foreign scope, platform explicit tenant. Input cannot forge scope/test pool; scoped reads 404 where appropriate, no foreign metadata/log secrets.
8. Load across orgs and within one hot org: agree p95 and admissions/sec target before release, measure transaction contention/fairness. Queue/paused/retry caps, outbox/lease/drift alert, consistent restore and unsupported standalone startup refusal.

## Alternatives rejected

Count execution documents: TOCTOU race and expensive. Redis atomic Lua: counters atomic within Redis but not with Mongo root/outbox or durable history; eviction/restore disagreement. Single Mongo document with all admissions: unbounded document/hot-spot, awkward dispatch and recovery. Bucket4j is request-rate burst limiter, not exactly-once calendar accounting. Mongo replica transactions have operational and hot-key contention cost; acceptable for strict ceilings, benchmark and evolve without weakening correctness.
