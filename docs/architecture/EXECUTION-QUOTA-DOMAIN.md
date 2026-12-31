# Execution quota domain: first non-enforcing slice

This common-module slice implements finite, effective calendar limit values and UTC
calendar intervals. See the proposed execution admission and quotas ADR
([historical design ADR](https://github.com/manojkunasekaran/workflow/blob/c7cc53100f0327172514eb78c0728251f4cc7604/docs/architecture/ADR-EXECUTION-ADMISSION-QUOTAS.md)). The existing Organization.settings
map and API token-bucket request limiter remain unchanged; neither provides
authoritative admission accounting. No route, persistence mapping, dependencies,
feature flag, credential handling, or operational configuration is changed.

* Production and test are distinct server-authorized pools. Each has explicit
  finite daily/monthly ceilings; zero denies new roots. Do not map an omitted
  override to zero or unlimited. Entitlement resolution and optional total
  ceilings are later guard responsibilities, not modeled in this slice.
* The named Java/IANA accounting zone and trusted server evaluation instant define
  both periods. Windows use half-open UTC intervals, including DST/offset changes
  and skipped days; policy revision and cap changes never change normal window
  identity. Use organization, metric, pool, zone semantics and window bounds to
  identify counters. The earliest valid start-of-day defines the durable reset.
  A historical backward transition that briefly restores the previous local
  date after that boundary (for example Newfoundland in November 2009) remains
  in the new daily/monthly interval; it never reopens the prior bucket. The
  calculation checks that the chosen interval contains the supplied instant and
  fails closed if future timezone rules cannot be represented by the local
  or adjacent period. The pure calculation does not validate tenant identity,
  clock health, or choose a pool.
* No retry/resume/redelivery should call new-root accounting; accepted deliberate
  reruns use the common idempotent admission boundary. The future transactional
  service must freeze the evaluation instant for commit retry but re-evaluate
  on whole-transaction retry.
* Arbitrary changes of zone are **not** supported by this slice. Use the ADR's
  staged half-open UTC cutover and transition caps before changing an active
  organization's accounting zone. Also require guard CAS, majority transactions,
  idempotency, atomic counter+root+outbox and replica-set/failover evidence.
  The canonical audit event must preserve the accepted operation identity and policy
  revision without changing counters on replay (see enterprise audit ADR).
  This model does not count, reserve, authorize, admit or enforce a quota.

Focused tests cover boundary inclusion/exclusion, leap months, year rollover,
local offset, DST forward/backward, midnight gaps/overlaps, cross-midnight/month rollback, skipped date, separate
pools, invalid limits/revision/zone and stable period windows after cap edits.
