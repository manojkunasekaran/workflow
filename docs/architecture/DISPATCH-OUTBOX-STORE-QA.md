# Dormant fenced dispatch ownership QA

This store is stacked on the verified admission schema. No Spring bean, route,
Rabbit client, publisher process, root state mutation, external side effect or
automatic dispatch is introduced. Point CAS claims only exact organization,
execution ID and generation, with schemaVersion 1, bounded nonnegative
Int64 counters, due time, PENDING or expired LEASED state; returns owner,
incremented fence and attempt, expiry. A majority-written single-document CAS
sets lease state. Same-generation record remains immutable in identity; no
upsert/new admission. Ambiguous operation responses are generic unavailable;
caller does not send on uncertain claim. Future reconciliation must establish
current durable state and ownership with majority read, not blind send.

SENT requires the caller's correlated positive routed confirmation AND no
mandatory return, represented by an explicit synthetic evidence enum in this
dormant contract. It does not establish that a broker really confirmed. Failure
records only bounded reason, clears ownership, schedules capped exponential
jitter or quarantines at configured attempt/fence limit. Exact active owner,
fence, attempt, generation and nonexpired lease are required for mutations.
Expiry boundary is inclusive for takeover and exclusive for old owner. Due
expired/exhausted quarantine is explicit; no active lease stolen, no silent
deletion or reset. QUARANTINED is visible for future authorized repair;
reannounce-SENT reconciliation is not implemented. Counters aren't reset.

The clock is an injected trusted QA clock, not production primary-clock
readiness. Production must establish non-regressing trusted primary/server time,
bounded skew and fail-closed readiness before using leases. There is no lease
renewal; production send deadline must fit within valid lease and stale owners
must halt new sends. Fenced DB updates cannot undo a broker send already made.
No exactly-once effect claims. No broker confirmations/returns, actual publishers,
fair bounded scan, recovery loop, audit/event transaction integration, root worker
claim or consumer acknowledgement, real failover or unknown-commit reconciliation
are proven. Index helper is fixture-only for (organizationId,status,dueAt,_id)
and (organizationId,status,leaseUntil,_id); existing unique execution/generation
index installed by admission fixture. Production readiness requires exact
index verification and measured tenant scheduling limits.

The isolated replica-set QA integration uses two independent Mongo clients
and actual generation-0 intent from ManualAdmissionStore; concurrent claim,
exact expiry, stale fence including reused owner ID, wrong org/generation,
due backoff, positive synthetic routed evidence, terminal record, quarantine
after exhaustion/last owner death, overflow/wrong counter type, and unchanged
stored root. No real user database, credentials or broker accessed.
