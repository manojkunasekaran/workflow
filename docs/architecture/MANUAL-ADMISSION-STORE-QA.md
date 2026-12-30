# Dormant manual admission transaction slice

This stacked candidate is deliberately not a Spring bean, route, migration, policy
API, or dispatcher. Only verified manual asynchronous production-pool roots with
**empty inputs** are represented; no external effect occurs. The trusted future
adapter must authorize organization/actor before constructing Command and implement
same-session new snapshot resolution and existing-root authorization. The test
adapter is synthetic, not production authorization. Pin IDs/version are explicit;
no current-version lookup on replay. A policy guard must be provisioned as ACTIVE
with an effective settled named zone, positive revision, finite Long daily/monthly
and test limits, and Long admissionSequence. A staged transition is refused.
Policy change must CAS and write this very guard; no policy/DST change writer yet.

One snapshot/majority transaction checks both counters, touches the revision guard,
increments both buckets, inserts accepted identity, WorkflowExecutions root,
canonical audit journal, audit delivery intent and generation-0 dispatch intent.
Quota rejection mutates none. All keys are bounded and domain-separated, HMAC
length-delimited version 1; scoped digest covers verified org, actor, workflow and
manual key; fingerprint covers explicit requested version (or latest marker).
Only HMAC digests, not the raw key, are stored. Stable managed HMAC key and rotation
protocol are mandatory before enablement. The same key must remain stable across
retained ledger and counter identities; no rotation feature is provided. Uncertain
outcomes are UNAVAILABLE; a caller must retry the identical key rather than
generate another. A fresh transaction checks existing scoped admission and root
before resolving a new pin. Durable-majority resolution after uncertain commit,
request/correlation context, payload support, and cross-source contract remain
follow-up work.

Collections: execution_policy_guards _id=org; execution_usage_buckets _id=HMAC of
org/pool/zone/metric/window bounds plus unique explicit compound identity;
execution_admissions _id=scoped HMAC, unique rootExecutionId; WorkflowExecutions
preserves existing entity's mapped fields with additive admissionId/pool/
wakeGeneration/workerFence; canonical_audit_events globally unique eventId and
unique partition/operationEventKey; audit_delivery_outbox unique partition/event/
sink; execution_dispatch_outbox unique executionId/wakeGeneration. New root gen 0,
workerFence 0, outbox PENDING, attempts/publisherFence 0, dueAt. Fixture-only
package-private schema helper creates fresh collections and unique indexes; it
is not a live migration or readiness verification. Existing engine does not yet
preserve or fence additive fields on legacy save; DO NOT dispatch these rows.
Audit envelope is bounded, manual acceptance only, separate downstream intent;
no external publisher, deny-event journal, retention, key rotation, signed
checkpoint or audit authorization is implemented.

Real isolated single-node Mongo CI opt-in test uses the same verified fixture
and loopback safeguards as Java runner integration test. It exercises concurrent
same-key replay, latest-version movement and authorization refusal, missing guard,
1001 distinct root attempts for 1000 slots, daily/monthly denial, cap edits without
counter reset, independent tenant scope, and a server-side journal validation
failure after provisional state changes. No real production database is involved.
Synthetic guard/direct policy edit fixtures do not establish real policy API
authorization. No failover/unknown-commit, mixed writer cutover, live application
route, service concurrency/SLO/load, cryptographic key custody, root entity
mapping roundtrip or runtime worker claims are proven by this slice.
