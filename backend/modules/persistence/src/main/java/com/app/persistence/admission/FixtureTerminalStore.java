package com.app.persistence.admission;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoCollection;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant closed-fixture proof only. No business terminal authority, route, recovery, untrusted plan
 * resolver, or live data. FIXTURE_COMPLETED is intentionally not a WorkflowExecution business status.
 */
final class FixtureTerminalStore {
    static final String PLAN = "fixtureTerminalPlan";
    static final String TERMINAL_STATUS = "FIXTURE_COMPLETED";
    private static final String KIND = "SYNTHETIC_SEQUENTIAL_FIXTURE_V1";
    // This is a bound for the proof's metadata reads, not a tenant policy or business engine task limit.
    private static final int MAX_STEPS = 64;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;

    FixtureTerminalStore(MongoClient client, String database, Clock clock, AdmissionTransactionRunner.Limits limits) {
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock = Objects.requireNonNull(clock);
        this.runner = new AdmissionTransactionRunner(client, clock, limits);
    }

    /**
     * The internal, trusted synthetic graph resolver supplies the exact ordered fixture references once,
     * before any execution. Never construct from a caller request, result, broker message, or draft.
     * This record is not a production graph resolver or authentication credential.
     */
    record VettedFixturePlan(String workflowId, String definitionId, int version, List<String> taskRefs) {
        VettedFixturePlan {
            if (!opaque(workflowId) || !opaque(definitionId) || version < 1 || taskRefs == null
                    || taskRefs.isEmpty() || taskRefs.size() > MAX_STEPS
                    || taskRefs.stream().anyMatch(ref -> !opaque(ref))
                    || new HashSet<>(taskRefs).size() != taskRefs.size())
                throw new IllegalArgumentException("Invalid sequential fixture plan");
            taskRefs = List.copyOf(taskRefs);
        }
    }

    static final class StoreUnavailable extends RuntimeException {
        StoreUnavailable() { super("Fixture terminal checkpoint unavailable"); }
    }

    /** Write-once plan binding. Never grants a new plan on retry or after any preparation. */
    boolean registerPlan(Lease lease, VettedFixturePlan plan) {
        Objects.requireNonNull(plan);
        if (!supported(lease)) return false;
        boolean registered = transaction((session, evaluatedAt) -> {
            Bson filter = and(eligible(lease, Date.from(evaluatedAt)), exists(PLAN, false),
                    exists("taskOccurrenceCursor", false), exactString("workflowId", plan.workflowId()),
                    exactString("workflowDefinitionId", plan.definitionId()),
                    eq("workflowVersion", plan.version()));
            Document root = collection(ROOTS).find(session, filter).first();
            if (root == null || !admitted(session, root, lease) || heldGuard(session, root, lease) == null
                    || collection(OCCURRENCES).find(session, scopedOccurrences(lease)).limit(1).first() != null)
                return false;
            Document binding = binding(lease, root, plan);
            Date writeTime = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(writeTime.toInstant())) return false;
            if (collection(ROOTS).updateOne(session, and(filter, active(lease, writeTime)),
                    combine(set(PLAN, binding), set("updatedAt", writeTime))).getModifiedCount() != 1)
                throw new IllegalStateException("Fixture plan changed");
            audit(session, lease, root, "FIXTURE_PLAN_BOUND", plan.taskRefs().size(), null, writeTime);
            return true;
        });
        // A known late commit is not a fresh execution grant; no blind re-bind.
        if (registered && !lease.expiresAt().isAfter(clock.instant())) throw new StoreUnavailable();
        return registered;
    }

    /** Only a complete immutable fixture plan with exact classified results can release a held slot. */
    boolean complete(Lease lease) {
        if (!supported(lease)) return false;
        return transaction((session, evaluatedAt) -> {
            Bson eligible = eligible(lease, Date.from(evaluatedAt));
            Document root = collection(ROOTS).find(session, and(eligible,
                    scalar(PLAN, BsonType.DOCUMENT), scalar("taskOccurrenceCursor", BsonType.INT64))).first();
            if (root == null || !admitted(session, root, lease)) return false;
            VettedFixturePlan plan = readPlan(root, lease);
            if (plan == null || root.getLong("taskOccurrenceCursor") != plan.taskRefs().size()) return false;
            Held held = heldGuard(session, root, lease);
            if (held == null || !completedResults(session, root, lease, plan, Date.from(evaluatedAt))) return false;

            Date writeTime = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(writeTime.toInstant())) return false;
            long epoch = root.getLong("concurrencySlotEpoch");
            long revision = held.guard().getLong("revision");
            long inUse = held.guard().getLong("concurrencyInUse");
            Bson guardFilter = and(readyConcurrencyGuard(lease.intent().organizationId()),
                    eq("revision", revision), eq("concurrencyEpoch", epoch),
                    eq("concurrencyCap", held.guard().getLong("concurrencyCap")), eq("concurrencyInUse", inUse));
            if (collection(GUARDS).updateOne(session, guardFilter, inc("concurrencyInUse", -1L)).getModifiedCount() != 1)
                throw new IllegalStateException("Fixture concurrency guard changed");
            if (collection(CONCURRENCY_SLOTS).updateOne(session,
                    and(held.slotFilter(), eq("policyRevision", held.slot().getLong("policyRevision")),
                            eq("acquiredAt", held.slot().getDate("acquiredAt"))),
                    combine(set("status", "RELEASED"), set("releasedAt", writeTime),
                            set("releasePolicyRevision", revision), set("releaseEvidenceKind", KIND)))
                    .getModifiedCount() != 1)
                throw new IllegalStateException("Fixture slot changed");
            if (collection(ROOTS).updateOne(session, and(eligible, active(lease, writeTime),
                            eq(PLAN, root.get(PLAN)), eq("taskOccurrenceCursor", (long) plan.taskRefs().size()),
                            eq("concurrencySlotEpoch", epoch), eq("admissionId", root.getString("admissionId"))),
                    combine(set("status", TERMINAL_STATUS), set("concurrencySlotHeld", false),
                            set("fixtureCompletedAt", writeTime), set("updatedAt", writeTime),
                            unset("workerLeaseUntil"), unset("workerOwner"))).getModifiedCount() != 1)
                throw new IllegalStateException("Fixture root changed");
            audit(session, lease, root, "FIXTURE_TERMINAL_RELEASE", plan.taskRefs().size(), revision, writeTime);
            return true;
        });
    }

    /**
     * If a plan is bound, all subsequent occurrence transitions must agree with the persisted
     * trusted binding. Existing plan-free checkpoint fixtures retain their existing semantics
     * but cannot use this terminal protocol.
     */
    static boolean allowsOccurrence(Document root, Lease lease, TaskOccurrenceStore.Occurrence occurrence,
                                    boolean syntheticFixture) {
        if (!root.containsKey(PLAN)) return true;
        VettedFixturePlan plan = readPlan(root, lease);
        return syntheticFixture && plan != null && occurrence.ordinal() < plan.taskRefs().size()
                && plan.taskRefs().get((int) occurrence.ordinal()).equals(occurrence.taskRef());
    }

    private boolean completedResults(ClientSession session, Document root, Lease lease, VettedFixturePlan plan, Date now) {
        int size = plan.taskRefs().size();
        // Expected count + one bounds materialized result metadata. Extra scoped rows fail closed.
        var rows = collection(OCCURRENCES).find(session, scopedOccurrences(lease))
                .projection(com.mongodb.client.model.Projections.include("_id", "organizationId", "rootExecutionId",
                        "schemaVersion", "admissionId", "workflowId", "workflowDefinitionId", "workflowVersion",
                        "wakeGeneration", "workerFence", "workerOwner", "ordinal", "taskRef", "state",
                        "fixtureOperation", "fixtureResultClassification", "fixtureBooleanResult", "preparedAt", "resolvedAt"))
                .limit(size + 1).into(new ArrayList<Document>());
        if (rows.size() != size) return false;
        boolean[] seen = new boolean[size];
        for (Document row : rows) {
            if (!(row.get("ordinal") instanceof Long ordinal) || ordinal < 0 || ordinal >= size
                    || seen[ordinal.intValue()] || !validResult(row, root, lease, plan, ordinal, now)) return false;
            seen[ordinal.intValue()] = true;
        }
        return true;
    }

    private static boolean validResult(Document row, Document root, Lease lease, VettedFixturePlan plan,
                                       long ordinal, Date now) {
        return (lease.intent().executionId() + ":" + ordinal).equals(row.get("_id"))
                && lease.intent().organizationId().equals(row.get("organizationId"))
                && lease.intent().executionId().equals(row.get("rootExecutionId"))
                && Integer.valueOf(1).equals(row.get("schemaVersion"))
                && root.getString("admissionId").equals(row.get("admissionId"))
                && plan.workflowId().equals(row.get("workflowId")) && plan.definitionId().equals(row.get("workflowDefinitionId"))
                && Integer.valueOf(plan.version()).equals(row.get("workflowVersion"))
                && Long.valueOf(lease.intent().wakeGeneration()).equals(row.get("wakeGeneration"))
                && Long.valueOf(lease.fence()).equals(row.get("workerFence")) && lease.owner().equals(row.get("workerOwner"))
                && plan.taskRefs().get((int) ordinal).equals(row.get("taskRef"))
                && "RESULT_COMMITTED".equals(row.get("state"))
                && DeterministicFixtureTaskAdapter.OPERATION.equals(row.get("fixtureOperation"))
                && DeterministicFixtureTaskAdapter.CLASSIFICATION.equals(row.get("fixtureResultClassification"))
                && Boolean.TRUE.equals(row.get("fixtureBooleanResult"))
                && row.get("preparedAt") instanceof Date prepared && row.get("resolvedAt") instanceof Date resolved
                && !resolved.before(prepared) && !resolved.after(now);
    }

    private static Bson scopedOccurrences(Lease lease) {
        // Equality deliberately includes malformed array matches; Java exact checks then deny them.
        return and(eq("organizationId", lease.intent().organizationId()), eq("rootExecutionId", lease.intent().executionId()));
    }

    private static Document binding(Lease lease, Document root, VettedFixturePlan plan) {
        return new Document("schemaVersion", 1).append("kind", KIND)
                .append("organizationId", lease.intent().organizationId()).append("rootExecutionId", lease.intent().executionId())
                .append("admissionId", root.getString("admissionId"))
                .append("workflowId", plan.workflowId()).append("workflowDefinitionId", plan.definitionId())
                .append("workflowVersion", plan.version()).append("wakeGeneration", lease.intent().wakeGeneration())
                .append("workerFence", lease.fence()).append("workerOwner", lease.owner())
                .append("slotEpoch", root.getLong("concurrencySlotEpoch")).append("taskRefs", plan.taskRefs());
    }

    private static VettedFixturePlan readPlan(Document root, Lease lease) {
        if (!(root.get(PLAN) instanceof Document stored) || !(stored.get("taskRefs") instanceof List<?> refs)
                || refs.size() > MAX_STEPS || refs.stream().anyMatch(ref -> !(ref instanceof String))
                || !(root.get("concurrencySlotEpoch") instanceof Long epoch) || epoch < 1
                || !Boolean.TRUE.equals(root.get("concurrencySlotHeld"))) return null;
        try {
            var plan = new VettedFixturePlan(root.getString("workflowId"), root.getString("workflowDefinitionId"),
                    root.getInteger("workflowVersion"), refs.stream().map(String.class::cast).toList());
            return binding(lease, root, plan).equals(stored) ? plan : null;
        } catch (RuntimeException invalid) { return null; }
    }

    private record Held(Document guard, Document slot, Bson slotFilter) {}

    private Held heldGuard(ClientSession session, Document root, Lease lease) {
        long epoch = root.getLong("concurrencySlotEpoch");
        Bson slotFilter = and(eq("_id", lease.intent().executionId()), scalar("schemaVersion", BsonType.INT32),
                eq("schemaVersion", 1), exactString("organizationId", lease.intent().organizationId()),
                exactString("rootExecutionId", lease.intent().executionId()), scalar("wakeGeneration", BsonType.INT64),
                eq("wakeGeneration", lease.intent().wakeGeneration()), scalar("workerFence", BsonType.INT64),
                eq("workerFence", lease.fence()), exactString("status", "HELD"),
                scalar("inventoryEpoch", BsonType.INT64), eq("inventoryEpoch", epoch),
                scalar("policyRevision", BsonType.INT64), gt("policyRevision", 0L), lt("policyRevision", Long.MAX_VALUE),
                scalar("acquiredAt", BsonType.DATE_TIME), exists("releasedAt", false),
                exists("releasePolicyRevision", false), exists("releaseEvidenceKind", false));
        Document slot = collection(CONCURRENCY_SLOTS).find(session, slotFilter).first();
        if (slot == null) return null;
        Document guard = collection(GUARDS).find(session, and(readyConcurrencyGuard(lease.intent().organizationId()),
                eq("concurrencyEpoch", epoch), gt("concurrencyInUse", 0L),
                gte("revision", slot.getLong("policyRevision")))).first();
        return guard == null ? null : new Held(guard, slot, slotFilter);
    }

    private boolean admitted(ClientSession session, Document root, Lease lease) {
        String admission = root.getString("admissionId");
        if (!admission.matches("[0-9a-f]{64}") || !opaque(root.getString("workflowId"))
                || !opaque(root.getString("workflowDefinitionId"))) return false;
        return collection(ADMISSIONS).find(session, and(eq("_id", admission),
                exactString("organizationId", lease.intent().organizationId()),
                exactString("rootExecutionId", lease.intent().executionId()),
                exactString("workflowId", root.getString("workflowId")),
                exactString("workflowDefinitionId", root.getString("workflowDefinitionId")),
                exactString("pool", "PRODUCTION"), scalar("workflowVersion", BsonType.INT32),
                eq("workflowVersion", root.getInteger("workflowVersion"))))
                .projection(new Document("_id", 1)).first() != null;
    }

    private static Bson eligible(Lease lease, Date now) {
        return and(active(lease, now), exactString("pool", "PRODUCTION"),
                scalar("concurrencySlotHeld", BsonType.BOOLEAN), eq("concurrencySlotHeld", true),
                scalar("concurrencySlotEpoch", BsonType.INT64), gt("concurrencySlotEpoch", 0L),
                scalar("admissionId", BsonType.STRING), scalar("workflowId", BsonType.STRING),
                scalar("workflowDefinitionId", BsonType.STRING), scalar("workflowVersion", BsonType.INT32),
                gt("workflowVersion", 0), exists("fixtureCompletedAt", false),
                exists("pendingTaskOccurrenceId", false), exists("pendingTaskFixtureOperation", false),
                exists("taskOccurrenceBlocked", false), exists(NativeClassifiedResultStore.PLAN, false));
    }

    private void audit(ClientSession session, Lease lease, Document root, String action, int steps, Long revision, Date now) {
        String event = UUID.randomUUID().toString();
        String org = lease.intent().organizationId(), run = lease.intent().executionId();
        Document entry = new Document("_id", event).append("eventId", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org).append("organizationId", org)
                .append("operationEventKey", action + ":" + run + ":0:1").append("operationId", run)
                .append("correlationId", run).append("domain", "EXECUTION").append("action", action).append("source", "ENGINE")
                .append("producer", "fixture-terminal").append("actorKind", "SERVICE").append("actorRef", lease.owner())
                .append("resourceType", "WORKFLOW_EXECUTION").append("resourceId", run).append("rootRunId", run)
                .append("workflowId", root.getString("workflowId")).append("workflowVersion", root.getInteger("workflowVersion"))
                .append("wakeGeneration", 0L).append("workerFence", 1L).append("inventoryEpoch", root.getLong("concurrencySlotEpoch"))
                .append("expectedFixtureSteps", steps).append("evidenceKind", "SYNTHETIC_FIXTURE")
                .append("outcome", "ACCEPTED").append("occurredAt", now).append("recordedAt", now);
        if (revision != null) entry.append("policyVersion", revision);
        collection(JOURNAL).insertOne(session, entry);
        collection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", now).append("attempts", 0L).append("publisherFence", 0L));
    }

    private boolean transaction(AdmissionTransactionRunner.Work<Boolean> work) {
        var result = runner.run(work);
        if (result instanceof AdmissionTransactionRunner.Committed<Boolean> committed) return committed.value();
        throw new StoreUnavailable(); // uncertain commits never authorize a repeat or guessed release
    }

    private static boolean supported(Lease lease) {
        Objects.requireNonNull(lease);
        return lease.intent().wakeGeneration() == 0 && lease.fence() == 1;
    }
    private static boolean opaque(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static Bson exactString(String field, String value) { return and(scalar(field, BsonType.STRING), eq(field, value)); }
    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
}
