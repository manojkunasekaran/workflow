package com.app.persistence.admission;

import java.util.Objects;

/**
 * Closed constant-true fixture operation. Package-private, no route, Spring bean,
 * task registry, user input, I/O, or business effect. This is an atomic-checkpoint
 * proof tool, never a substitute for the workflow executor.
 */
final class DeterministicFixtureTaskAdapter {
    static final String OPERATION = "FIXTURE_CONSTANT_TRUE_V1";
    static final String CLASSIFICATION = "SYNTHETIC_NON_SENSITIVE_V1";

    private final TaskOccurrenceStore store;

    DeterministicFixtureTaskAdapter(TaskOccurrenceStore store) {
        this.store = Objects.requireNonNull(store);
    }

    /**
     * The trusted synthetic pinned-graph resolver supplies this tuple, never a request or
     * broker message. The store rechecks its tenant and pin against the durable admission.
     * This contract is not itself a graph resolver or an authorization credential.
     */
    record VettedFixtureTask(String organizationId, String workflowId, String definitionId, int version,
                             TaskOccurrenceStore.Occurrence occurrence) {
        VettedFixtureTask {
            if (!opaque(organizationId) || !opaque(workflowId) || !opaque(definitionId)
                    || version < 1 || occurrence == null) {
                throw new IllegalArgumentException("Invalid fixture graph identity");
            }
        }

        private static boolean opaque(String value) {
            return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
        }
    }

    // No arbitrary value, error string, map, payload, or future user-selected adapter.
    enum Result {
        CONSTANT_TRUE;

        boolean value() {
            return true;
        }
    }

    /**
     * True only when this invocation obtained new preparation and a known committed result.
     * False means no fresh preparation: this invocation did not evaluate the fixture.
     * A failure after preparation may leave it pending, or (ambiguous commit) already
     * resolved. No re-entry or automatic retry, even for this non-business fixture.
     */
    boolean execute(WorkerLeaseStore.Lease lease, VettedFixtureTask task) {
        Objects.requireNonNull(task);
        if (!store.prepareFixture(lease, task)) return false;

        // A pure deterministic computation by definition: evaluate the only supported
        // operation, a constant Boolean, without deriving any value from graph/user data.
        Result result = Result.CONSTANT_TRUE;
        if (!store.commitFixtureResult(lease, task, result)) {
            throw new TaskOccurrenceStore.StoreUnavailable();
        }
        return true;
    }
}
