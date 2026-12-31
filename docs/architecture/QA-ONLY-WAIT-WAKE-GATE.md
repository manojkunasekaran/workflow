# QA-only deterministic WAIT/wake contract and generation interlock

Never merge this isolated test composition. The current immutable graph resolver supports only literal native hash tasks (and its worker path still runs synthetic Boolean fixtures); **WAIT is not a compatible operation**. Worker claim, occurrence preparation and terminal completion are generation zero only, and a slot is currently keyed uniquely by root. A later-generation pending broker outbox row, even if correctly shaped and due, is not authority. This branch contains that gap: the dormant publisher store denies all later-generation claim, preflight, sent/failure and quarantine operations. Existing generation-zero dispatch remains unchanged. No new production route, task adapter, schema or waiting status is enabled.

## Proposed typed boundary (not implemented, not a grant)

The following are exact conceptual storage/contract types, not a new serialized API:

| field | type and bound |
|---|---|
| organizationId, rootId, admissionId, definitionId, taskRef | verified opaque IDs, scope and exact identity from trusted persisted source |
| version | positive int32, immutable PUBLISHED snapshot only |
| ordinal / cursor / generation / workerFence | nonnegative int64, monotonic, checked overflow; bounded plan ordinals |
| slotEpoch / policyRevision | positive int64, exact guard and slot evidence |
| workerOwner | trusted opaque identity, not from broker payload |
| leaseUntil / scheduledAt / dueAt | BSON Date millis, primary-clock authority, no caller timestamp |
| waitDurationMillis | positive int64, >= native minimum and <= configured technical/tenant bound, exact literal WAIT parameter, no expressions |
| waitState | closed enum WAIT_SCHEDULED, WAIT_ELAPSED; no generic external payload |
| rootState | closed RUNNING -> WAITING -> RUNNING transition; never a user-settable field |
| occurrence identity | unique (organizationId, rootId, ordinal), distinct mandatory WAIT kind and immutable pin |
| wake intent identity | unique (organizationId, rootId, generation), same trusted pin and wait occurrence |
| slot acquisition identity | unique (organizationId, rootId, generation); prior root-only slot schema is incompatible, migration required |
| audit event key | deterministic scoped operation/event key for schedule and resume, duplicate replay cannot produce second action |

A trusted graph resolver must first prove exact native WAIT, not backup/draft or generic delay input. Re-read admission, graph, authority, root, held slot, guard, and bounded occurrence frontier in the schedule transaction. Require the exact active worker fence/owner and lease at primary time; previously committed prefix must be authoritative classified results, no unresolved PREPARED, OUTCOME_UNKNOWN, external effects lacking proof, pending occurrence, malformed fields or mixed legacy writers. For the first permitted slice limit graph to WAIT only (or proven deterministic prefix) until native effect proof exists. Calculate dueAt via checked millisecond addition in configured bounds, reject overflow or expiry. Atomically write WAIT_SCHEDULED once at cursor, set root WAITING and next generation, revoke/tombstone worker ownership, release exactly one held slot/decrement guard, and insert one durable wake intent dueAt plus canonical audit and projection intent. Cursor does not advance until WAIT_ELAPSED. Admission quota and global root ID unchanged; no timer thread or in-memory task. A known replay must recheck exact immutable wait evidence and return prior outcome, not reschedule. Unknown transaction commit only permits an exact scoped lookup, never a new wake or duplicate release.

For wake, publisher must revalidate exact durable WAITING generation + WAIT_SCHEDULED intent and primary due time (the current publisher cannot), remain bounded by retry budget and reject stale messages. A future transaction rechecks same scope/pin/frontier, dueAt, trusted authority and guard revision, requires no active owner and cap capacity, acquires next-generation slot exactly once and increments worker fence atomically; mark WAIT_ELAPSED, advance cursor once, set RUNNING, and journal/projection in same transaction. At cap leave wake pending, not acknowledged as processed. Distinct generation and fence block old worker heartbeat, result, completion or old duplicate. Unknown effects never automatically resume. Define transport ACK as post-transaction known result; ambiguous commit reconciles exact state/pin, never trusts broker alone.

## Acceptance gates

1. Actual immutable WAIT snapshot accepted only after resolver proves bounds and topology (currently explicitly denied by test). Source authorization/publication/revocation writers, schema and primary clock readiness must coordinate.
2. Slot ledger migration and indexed bounded generation-specific queries, exact per-generation release/acquire evidence, guard reconciliation; no legacy mixed-mode writes.
3. Real Mongo tests for due boundary, cap contention, two clients scheduling/waking once, validator abort on journal/projection restoring all rows, unknown commit, expired old worker, malformed/foreign/stale/exhausted intent, duplicate broker and no quota recharge. Real Rabbit confirms/redelivery/ACK and primary failover with no re-entry. Current tests prove only fail-closed gate and prior synthetic generation-zero chain.
4. No production route until all capabilities expected by API, worker, retention and monitoring verified. No waiting status invented in existing mapped enum.
5. Use standard Spring auth, existing Mongo driver transaction runner and Rabbit transport; no new dependencies or provider credentials. Metadata only, no raw requests/results, network changes, external providers or user secrets. OWASP API release checks remain mandatory; no endpoint changed here.

The red test intentionally plants valid PENDING, LEASED and exhausted positive-generation rows; these are isolated synthetic fixtures, not a real scheduled wait. It checks no row/root change, no claim, no send (instrumented port call count zero), no stale transition/quarantine; actual mapped WAIT snapshot remains denied. This is containment evidence, not a WAIT execution implementation.
