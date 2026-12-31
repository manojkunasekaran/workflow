package com.app.persistence.admission;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.active;
import static com.app.persistence.admission.WorkerLeaseStore.scalar;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant generation-zero checkpoint store for a trusted, sequential pinned-graph executor.
 * A closed synthetic fixture result is optional; no business adapter, external effects,
 * raw payloads, reclaim or production wiring.
 */
public final class TaskOccurrenceStore {
    static final String OCCURRENCES = "execution_task_occurrences";
    private static final String CURSOR = "taskOccurrenceCursor";
    private static final String PENDING = "pendingTaskOccurrenceId";
    private static final String PENDING_FIXTURE = "pendingTaskFixtureOperation";
    private static final String FIXTURE_OPERATION = "fixtureOperation";
    private static final String FIXTURE_CLASSIFICATION = "fixtureResultClassification";
    private static final String FIXTURE_VALUE = "fixtureBooleanResult";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;
    private final int maxOccurrences;

    public TaskOccurrenceStore(MongoClient client, String database, Clock trustedQaClock,
                               AdmissionTransactionRunner.Limits limits, int maxOccurrences) {
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock = Objects.requireNonNull(trustedQaClock);
        this.runner = new AdmissionTransactionRunner(client, clock, limits);
        if (maxOccurrences < 1) throw new IllegalArgumentException("Positive occurrence budget required");
        this.maxOccurrences = maxOccurrences;
    }

    /** Task reference is an opaque ID from trusted pinned-graph resolution, not a label or input. */
    public record Occurrence(long ordinal, String taskRef) {
        public Occurrence {
            if (ordinal < 0 || taskRef == null || !taskRef.matches("[A-Za-z0-9_-]{1,128}"))
                throw new IllegalArgumentException("Invalid occurrence identity");
        }
    }

    /** An ambiguous transaction never returns permission to repeat a step. */
    public static final class StoreUnavailable extends RuntimeException {
        StoreUnavailable() { super("Task checkpoint unavailable"); }
    }

    /** Known newly prepared metadata only. Existing PREPARED is never granted again. */
    public boolean prepare(WorkerLeaseStore.Lease lease, Occurrence occurrence) {
        return prepareInternal(lease, occurrence, null);
    }

    // Package-private synthetic path. No generic result field or user-provided result accepted.
    boolean prepareFixture(WorkerLeaseStore.Lease lease, DeterministicFixtureTaskAdapter.VettedFixtureTask fixture) {
        Objects.requireNonNull(fixture);
        return prepareInternal(lease, fixture.occurrence(), fixture);
    }

    private boolean prepareInternal(WorkerLeaseStore.Lease lease, Occurrence occurrence,
                                    DeterministicFixtureTaskAdapter.VettedFixtureTask fixture) {
        if (!supported(lease, occurrence) || !fixtureTenantMatches(lease, fixture)) return false;
        String id = id(lease, occurrence);
        boolean committed = transaction((session, evaluatedAt) -> {
            Date now = Date.from(evaluatedAt);
            Bson expectedCursor = and(scalar(CURSOR, BsonType.INT64), eq(CURSOR, occurrence.ordinal()));
            if (occurrence.ordinal() == 0) expectedCursor = or(exists(CURSOR, false), expectedCursor);
            Bson rootFilter = and(rootActive(lease, now), expectedCursor, exists(PENDING, false),
                    exists(PENDING_FIXTURE, false));
            if (fixture != null) rootFilter = and(rootFilter, fixturePin(fixture));
            Document root = collection(ROOTS).find(session, rootFilter).first();
            if (root == null || !admitted(session, lease, root)
                    || !FixtureTerminalStore.allowsOccurrence(root, lease, occurrence, fixture != null)) return false;
            if (root.containsKey(FixtureTerminalStore.PLAN))
                rootFilter = and(rootFilter, eq(FixtureTerminalStore.PLAN, root.get(FixtureTerminalStore.PLAN)));

            // Root write serializes the ordinal with heartbeat and competing workers.
            Date writeTime = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(writeTime.toInstant())) return false;
            Bson rootUpdate = combine(set(CURSOR, occurrence.ordinal()), set(PENDING, id), set("updatedAt", writeTime));
            if (fixture != null) rootUpdate = combine(rootUpdate, set(PENDING_FIXTURE, DeterministicFixtureTaskAdapter.OPERATION));
            if (collection(ROOTS).updateOne(session, and(rootFilter, active(lease, writeTime)), rootUpdate)
                    .getModifiedCount() != 1)
                throw new IllegalStateException("Occurrence root changed");

            Document prepared = new Document("_id", id)
                    .append("schemaVersion", 1).append("organizationId", lease.intent().organizationId())
                    .append("rootExecutionId", lease.intent().executionId())
                    .append("admissionId", root.getString("admissionId"))
                    .append("workflowId", root.getString("workflowId"))
                    .append("workflowDefinitionId", root.getString("workflowDefinitionId"))
                    .append("workflowVersion", root.getInteger("workflowVersion"))
                    .append("wakeGeneration", lease.intent().wakeGeneration())
                    .append("workerFence", lease.fence()).append("workerOwner", lease.owner())
                    .append("ordinal", occurrence.ordinal()).append("taskRef", occurrence.taskRef())
                    .append("state", "PREPARED").append("preparedAt", writeTime);
            if (fixture != null) prepared.append(FIXTURE_OPERATION, DeterministicFixtureTaskAdapter.OPERATION);
            collection(OCCURRENCES).insertOne(session, prepared);
            audit(session, lease, root, occurrence, id, State.PREPARED, writeTime, fixture != null);
            return true;
        });
        // A late commit may have recorded PREPARED, but is not a live authority token.
        if (committed && !lease.expiresAt().isAfter(clock.instant())) throw new StoreUnavailable();
        return committed;
    }

    /**
     * Metadata-only success marker; no result values or external effects.
     * The future executor must atomically persist classified durable output references before use.
     */
    public boolean commitResult(WorkerLeaseStore.Lease lease, Occurrence occurrence) {
        return transition(lease, occurrence, State.RESULT_COMMITTED, null, null);
    }

    /** Freeze this cursor permanently until an independently designed reconciliation protocol exists. */
    public boolean markOutcomeUnknown(WorkerLeaseStore.Lease lease, Occurrence occurrence) {
        return transition(lease, occurrence, State.OUTCOME_UNKNOWN, null, null);
    }

    boolean commitFixtureResult(WorkerLeaseStore.Lease lease, DeterministicFixtureTaskAdapter.VettedFixtureTask fixture,
                                DeterministicFixtureTaskAdapter.Result result) {
        Objects.requireNonNull(fixture);
        if (result != DeterministicFixtureTaskAdapter.Result.CONSTANT_TRUE) return false;
        return transition(lease, fixture.occurrence(), State.RESULT_COMMITTED, fixture, result);
    }

    /** Synthetic test/reconciliation denial path: freeze, never authorize repeat. */
    boolean markFixtureOutcomeUnknown(WorkerLeaseStore.Lease lease,
                                      DeterministicFixtureTaskAdapter.VettedFixtureTask fixture) {
        Objects.requireNonNull(fixture);
        return transition(lease, fixture.occurrence(), State.OUTCOME_UNKNOWN, fixture, null);
    }

    private boolean transition(WorkerLeaseStore.Lease lease, Occurrence occurrence, State target,
                               DeterministicFixtureTaskAdapter.VettedFixtureTask fixture,
                               DeterministicFixtureTaskAdapter.Result result) {
        if (!supported(lease, occurrence) || !fixtureTenantMatches(lease, fixture)) return false;
        String id = id(lease, occurrence);
        return transaction((session, evaluatedAt) -> {
            Date now = Date.from(evaluatedAt);
            Bson rootFilter = and(rootActive(lease, now), scalar(CURSOR, BsonType.INT64),
                    eq(CURSOR, occurrence.ordinal()), scalar(PENDING, BsonType.STRING), eq(PENDING, id),
                    fixture == null ? exists(PENDING_FIXTURE, false)
                            : exactString(PENDING_FIXTURE, DeterministicFixtureTaskAdapter.OPERATION));
            if (fixture != null) rootFilter = and(rootFilter, fixturePin(fixture));
            Document root = collection(ROOTS).find(session, rootFilter).first();
            if (root == null || !admitted(session, lease, root)
                    || !FixtureTerminalStore.allowsOccurrence(root, lease, occurrence, fixture != null)) return false;
            if (root.containsKey(FixtureTerminalStore.PLAN))
                rootFilter = and(rootFilter, eq(FixtureTerminalStore.PLAN, root.get(FixtureTerminalStore.PLAN)));

            Bson attemptFilter = and(eq("_id", id), scalar("schemaVersion", BsonType.INT32), eq("schemaVersion", 1),
                    exactString("organizationId", lease.intent().organizationId()),
                    exactString("rootExecutionId", lease.intent().executionId()),
                    exactString("admissionId", root.getString("admissionId")),
                    exactString("workflowId", root.getString("workflowId")),
                    exactString("workflowDefinitionId", root.getString("workflowDefinitionId")),
                    scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", root.getInteger("workflowVersion")),
                    scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", lease.intent().wakeGeneration()),
                    scalar("workerFence", BsonType.INT64), eq("workerFence", lease.fence()),
                    exactString("workerOwner", lease.owner()),
                    scalar("ordinal", BsonType.INT64), eq("ordinal", occurrence.ordinal()),
                    exactString("taskRef", occurrence.taskRef()), exactString("state", "PREPARED"),
                    scalar("preparedAt", BsonType.DATE_TIME), exists("resolvedAt", false),
                    exists(FIXTURE_CLASSIFICATION, false), exists(FIXTURE_VALUE, false),
                    fixture == null ? exists(FIXTURE_OPERATION, false)
                            : exactString(FIXTURE_OPERATION, DeterministicFixtureTaskAdapter.OPERATION));
            if (collection(OCCURRENCES).find(session, attemptFilter).projection(new Document("_id", 1)).first() == null)
                return false;

            Date writeTime = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(writeTime.toInstant())) return false;
            Bson rootUpdate = target == State.RESULT_COMMITTED
                    ? combine(inc(CURSOR, 1L), unset(PENDING), unset(PENDING_FIXTURE), set("updatedAt", writeTime))
                    : combine(set("taskOccurrenceBlocked", true), set("updatedAt", writeTime));
            if (collection(ROOTS).updateOne(session, and(rootFilter, active(lease, writeTime)), rootUpdate)
                    .getMatchedCount() != 1)
                throw new IllegalStateException("Occurrence root changed");
            Bson attemptUpdate = combine(set("state", target.name()), set("resolvedAt", writeTime));
            if (result != null) {
                attemptUpdate = combine(attemptUpdate,
                        set(FIXTURE_CLASSIFICATION, DeterministicFixtureTaskAdapter.CLASSIFICATION),
                        set(FIXTURE_VALUE, result.value()));
            }
            if (collection(OCCURRENCES).updateOne(session, attemptFilter, attemptUpdate).getModifiedCount() != 1)
                throw new IllegalStateException("Occurrence changed");
            audit(session, lease, root, occurrence, id, target, writeTime, fixture != null);
            return true;
        });
    }

    private static boolean fixtureTenantMatches(WorkerLeaseStore.Lease lease,
                                                DeterministicFixtureTaskAdapter.VettedFixtureTask fixture) {
        return fixture == null || lease.intent().organizationId().equals(fixture.organizationId());
    }

    private static Bson fixturePin(DeterministicFixtureTaskAdapter.VettedFixtureTask fixture) {
        return and(exactString("organizationId", fixture.organizationId()),
                exactString("workflowId", fixture.workflowId()),
                exactString("workflowDefinitionId", fixture.definitionId()),
                scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", fixture.version()));
    }

    private Bson rootActive(WorkerLeaseStore.Lease lease, Date now) {
        return and(active(lease, now), scalar("admissionId", BsonType.STRING),
                scalar("workflowId", BsonType.STRING), scalar("workflowDefinitionId", BsonType.STRING),
                scalar("workflowVersion", BsonType.INT32), gt("workflowVersion", 0),
                exists("taskOccurrenceBlocked", false), exists(NativeClassifiedResultStore.PLAN, false));
    }

    private boolean admitted(ClientSession session, WorkerLeaseStore.Lease lease, Document root) {
        if (!root.getString("admissionId").matches("[0-9a-f]{64}")
                || !opaque(root.getString("workflowId")) || !opaque(root.getString("workflowDefinitionId"))) return false;
        return collection(ADMISSIONS).find(session, and(eq("_id", root.getString("admissionId")),
                exactString("organizationId", lease.intent().organizationId()),
                exactString("rootExecutionId", lease.intent().executionId()),
                exactString("workflowId", root.getString("workflowId")),
                exactString("workflowDefinitionId", root.getString("workflowDefinitionId")),
                scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", root.getInteger("workflowVersion"))))
                .projection(new Document("_id", 1)).first() != null;
    }

    private void audit(ClientSession session, WorkerLeaseStore.Lease lease, Document root,
                       Occurrence occurrence, String id, State state, Date now, boolean fixture) {
        String event = UUID.randomUUID().toString();
        String org = lease.intent().organizationId();
        String run = lease.intent().executionId();
        Document entry = new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG")
                .append("partitionScopeId", org).append("organizationId", org)
                .append("operationEventKey", (fixture ? "fixture-task-occurrence:" : "task-occurrence:") + id + ":" + state.name())
                .append("operationId", run).append("correlationId", run)
                .append("domain", "EXECUTION").append("action", (fixture ? "FIXTURE_TASK_" : "TASK_") + state.name())
                .append("source", "ENGINE").append("producer", "task-occurrence")
                .append("actorKind", "SERVICE").append("actorRef", lease.owner())
                .append("resourceType", "TASK_OCCURRENCE").append("resourceId", id)
                .append("rootRunId", run).append("workflowId", root.getString("workflowId"))
                .append("workflowVersion", root.getInteger("workflowVersion"))
                .append("taskRef", occurrence.taskRef()).append("occurrenceOrdinal", occurrence.ordinal())
                .append("wakeGeneration", lease.intent().wakeGeneration()).append("workerFence", lease.fence())
                .append("outcome", state == State.OUTCOME_UNKNOWN ? "UNKNOWN" : "ACCEPTED")
                .append("occurredAt", now).append("recordedAt", now);
        if (fixture) entry.append("evidenceKind", "SYNTHETIC_FIXTURE");
        collection(JOURNAL).insertOne(session, entry);
        collection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", now).append("attempts", 0L).append("publisherFence", 0L));
    }

    private boolean transaction(AdmissionTransactionRunner.Work<Boolean> work) {
        var result = runner.run(work);
        if (result instanceof AdmissionTransactionRunner.Committed<Boolean> committed) return committed.value();
        // No retries from caller on an uncertain response. Existing attempt must be reconciled.
        throw new StoreUnavailable();
    }

    private boolean supported(WorkerLeaseStore.Lease lease, Occurrence occurrence) {
        Objects.requireNonNull(lease);
        Objects.requireNonNull(occurrence);
        return lease.intent().wakeGeneration() == 0 && lease.fence() == 1
                && occurrence.ordinal() < maxOccurrences;
    }

    private static String id(WorkerLeaseStore.Lease lease, Occurrence occurrence) {
        return lease.intent().executionId() + ":" + occurrence.ordinal();
    }
    private static boolean opaque(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }
    private static Bson exactString(String field, String value) {
        return and(scalar(field, BsonType.STRING), eq(field, value));
    }
    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }

    /** Fixture only; migration and collection validation remain release gates. */
    void createSchemaForVerifiedEmptyFixture() {
        db.createCollection(OCCURRENCES);
        collection(OCCURRENCES).createIndex(ascending("organizationId", "rootExecutionId", "ordinal"),
                new IndexOptions().unique(true));
    }

    private enum State { PREPARED, RESULT_COMMITTED, OUTCOME_UNKNOWN }
}
