# Dormant deterministic checkpoint fixture

## Scope and contract

This closed proof builds on the stage-zero [task occurrence store](task-occurrence-store.md), using the same majority snapshot transaction, admission pin and fenced worker predicate. It is not a new workflow task type, not a business execution runtime and not a general result store. No Spring bean, HTTP route, message consumer, scheduler, task registry, effect adapter, external I/O or deployment changes. A fixture-only adapter in the persistence package exercises the storage contract without asserting the production core has integrated. Future real business execution must use the core layer and a narrow persistence contract.

The sole supported operation `FIXTURE_CONSTANT_TRUE_V1` returns a Boolean true independent of user data, request values, connector payload or graph inputs. The trusted synthetic caller supplies `VettedFixtureTask` with exact org/workflow/definition/version and opaque occurrence identity, after selecting the fixture's graph node. The tuple is a contract, not a credential or actual graph resolver. Preparation and commit compare the explicit tuple with the admitted root's scalar fields as well as the existing durable ledger and worker lease. Real immutable graph resolution/authorization is not implemented.

## Atomic result and evidence

The adapter obtains fresh PREPARED at most once, evaluates only the closed fixture, and uses the same attempt and active lease to write all of the following in one existing Mongo transaction:

- Occurrence `RESULT_COMMITTED`, typed BSON Boolean result and fixed `SYNTHETIC_NON_SENSITIVE_V1` classification, with resolution timestamp.
- Root cursor increment and pending occurrence/operation marker removal.
- Unique audit event `FIXTURE_TASK_RESULT_COMMITTED` and audit delivery record. Distinct actions and `evidenceKind=SYNTHETIC_FIXTURE` distinguish this from business execution; no result value is copied into the journal.

The preparation path also writes matching immutable operation on the occurrence and pending operation on the root; both must match exactly at transition. Generic metadata-only transitions reject fixture attempts. Fixture transitions reject metadata-only attempts or malformed/pre-existing result fields. Legacy metadata-only contract remains unchanged for legitimate metadata-only occurrences.

False from the adapter means it gained no fresh preparation and did not evaluate the fixture. A thrown unavailable error after preparation is not permission to rerun; the occurrence may remain PREPARED or a commit may have succeeded without a known response. No re-entry, retries by caller, stale completion, automatic reclaim or unknown reconciliation. A known OUTCOME_UNKNOWN retains pending markers and freezes advancement. The existing QA clock is evaluated before writes and is not a production time authority or guarantee of pre-expiry transaction completion.

## Verification and security gates

The isolated Mongo replica-set fixture exercises actual Java driver transactions from two clients and the constant-only adapter. Tests verify exact pin/tenant, one concurrent adapter winner, result type, cursor, matching audit/delivery, no second grant, previous metadata compatibility, actual server audit validator rollback at preparation and result commit, malformed operation/result fields, stale heartbeat and expired lease, unknown freeze, no quota re-charge. Tests deliberately edit synthetic rows only for fault injection, never production data.

Only bounded opaque identifiers, closed operation, classification and Boolean are accepted; no raw task results, request content, credentials or untrusted error text. The new adapter is package-private and dormant; it is not a remotely callable endpoint or a replacement for real tenant authorization. No dependencies, authentication, session handling, cookies, CSRF, CORS, URLs, network egress or external API behavior changed. The QA-only branch workflow uses a pinned isolated fixture and explicitly asserts all six actual non-skipped integration test reports, then tears down only the synthetic job fixture.

Fixture discriminators and FIXTURE_TASK_* actions are forbidden in live runtime routes, business reporting or production audit ingestion. Refactor and migrate to a closed, classified real adapter contract before any enablement; fixture code/actions remain test-only evidence. This synthetic non-sensitive value is not a precedent for plaintext business outputs. Production needs a typed classification catalog, managed authenticated envelope encryption with context-bound AAD, key rotation/retention and separately scoped output reference store, atomic reference/checkpoint consistency, authorized output retrieval and access audit. Immutable actual graph selection, primary clock, bounded I/O, slot/cancellation/wait/recovery and ACK cutover, schema migration and audit reconciliation, external-effect classification and idempotency/failure/load tests remain release gates. No exactly-once external effects or business result guarantee is implied.
