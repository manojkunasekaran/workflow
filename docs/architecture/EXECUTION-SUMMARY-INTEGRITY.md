# Execution summary integrity and canonical task provenance

## Evidence and scope

The Phase4 ANY assertion on baseline failed where its unthreadsafe fixture lost a recorded task; its #33 test double fix is separate. A distinct regression against the unmodified 8677b7c engine (QA-only a2d0222, run 52879078846) proved a production-code bug: 120 distinct independent task saves completed, yet the shared ordinary ArrayList root held 119 summaries. The same test proved explicit canonical workflow definition ID was incorrectly stored as the legacy workflow ID, including through the real worker branch/join entry point. No database/payload was contacted; tests exercise the actual engine with an independent thread-safe task persistence recorder.

## Correction

Branch workers and main spine share an execution object. Guard summary initialization and append with that object's monitor, rather than assuming a specific persisted list subtype. Task record I/O remains outside this monitor. Final root save shares the same monitor to prevent this worker's concurrent summary mutation during synchronous repository serialization. Normal branches drain before finalization. Existing API-created synchronized lists and legacy null or ArrayList instances remain compatible, no database schema/index change. Canonical explicit workflowDefinitionId is written to new task records; legacy workflowId is the fallback only when canonical ID is absent/blank. Existing historical records are not rewritten or silently relabeled.

## Limits and verification

This is in-memory concurrency/provenance integrity for one execution object/worker, not a transaction between task save and root summary save, distributed lock, idempotent occurrence identity, worker lease, recovery, or exactly-once effect guarantee. A branch invalidation/late completion after terminal save, separate object/process writing the same root, existing terminal-task pre-check, and external task effects still require the durable engine work. This correction does not make every other WorkflowExecution field or reader thread-safe. It adds no endpoint, credentials, secrets, audit payload capture, or config changes.

Run `mvn -B -ntp -pl services/core -am -Dtest=WorkflowEngineTaskSummaryIntegrityTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0 test` from backend for four focused cases; full `mvn -B -ntp verify` is a separate gate. The exact same tests used for the red baseline check independent task save counts, all unique persisted IDs and statuses, null-init compatibility, canonical/legacy fallback, and actual branch/join root processor final save. No timing assertions or retries weakened.
