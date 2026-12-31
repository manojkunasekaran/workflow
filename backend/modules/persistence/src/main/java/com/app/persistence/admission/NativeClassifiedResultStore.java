package com.app.persistence.admission;

import com.app.crypto.payload.NativeHashResult;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.crypto.payload.NativeHashResult.Identity;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.app.persistence.admission.WorkerLeaseStore.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * QA-only single-occurrence native ciphertext staging. No business completion,
 * no live route, recovery, read/decrypt endpoint or slot release. Sender must
 * independently verify the immutable published graph and exact typed operation.
 */
final class NativeClassifiedResultStore {
    static final String PLAN = "nativeClassifiedProofPlan";
    static final String STAGED = "NATIVE_CIPHERTEXT_STAGED";
    static final String TERMINAL = "NATIVE_PROOF_COMPLETED";
    private static final String KIND = "NATIVE_HASH_CIPHERTEXT_PROOF_V1";
    private final MongoClient client;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;
    private final Duration maximumRetention;

    NativeClassifiedResultStore(MongoClient client, String database, Clock clock,
                                AdmissionTransactionRunner.Limits limits, Duration maximumRetention) {
        this.client = Objects.requireNonNull(client);
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock = Objects.requireNonNull(clock);
        if (maximumRetention == null || maximumRetention.isZero() || maximumRetention.isNegative())
            throw new IllegalArgumentException("Positive staging retention required");
        this.maximumRetention = maximumRetention;
        this.runner = new AdmissionTransactionRunner(client, clock, limits);
    }

    static final class StoreUnavailable extends RuntimeException {
        StoreUnavailable() { super("Native ciphertext checkpoint unavailable"); }
    }

    /**
     * Write-once plan and PREPARED marker, only ordinal zero in this proof.
     * Actual graph authorization is a separate prerequisite; this is not a resolver.
     */
    boolean prepare(Lease lease, Identity identity) {
        if (!matches(lease, identity)) return false;
        boolean prepared = transaction((session, evaluatedAt) -> {
            Bson filter = and(eligible(lease, identity, Date.from(evaluatedAt)), exists(PLAN, false),
                    exists("taskOccurrenceCursor", false), exists("pendingTaskOccurrenceId", false));
            Document root = collection(ROOTS).find(session, filter).first();
            if (root == null || !admittedAndHeld(session, root, lease)
                    || collection(OCCURRENCES).find(session, and(eq("organizationId", identity.organizationId()),
                        eq("rootExecutionId", identity.rootExecutionId()))).limit(1).first() != null) return false;
            Document binding = binding(root, lease, identity);
            Date written = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(written.toInstant())) return false;
            String attemptId = attemptId(identity);
            if (collection(ROOTS).updateOne(session, and(filter, active(lease, written)),
                    combine(set(PLAN, binding), set("taskOccurrenceCursor", 0L),
                            set("pendingTaskOccurrenceId", attemptId), set("updatedAt", written))).getModifiedCount() != 1)
                throw new StoreUnavailable();
            collection(OCCURRENCES).insertOne(session, new Document("_id", attemptId)
                    .append("schemaVersion", 1).append("organizationId", identity.organizationId())
                    .append("rootExecutionId", identity.rootExecutionId()).append("admissionId", root.getString("admissionId"))
                    .append("workflowId", root.getString("workflowId")).append("workflowDefinitionId", identity.definitionId())
                    .append("workflowVersion", identity.version()).append("snapshotId", identity.snapshotId())
                    .append("wakeGeneration", identity.wakeGeneration()).append("workerFence", identity.fence())
                    .append("workerOwner", lease.owner()).append("ordinal", identity.ordinal()).append("taskRef", identity.taskRef())
                    .append("nativeEvidenceKind", KIND).append("state", "PREPARED").append("preparedAt", written));
            audit(session, root, lease, identity, "NATIVE_PROOF_PREPARED", written, "ACCEPTED");
            return true;
        });
        if (prepared && !lease.expiresAt().isAfter(clock.instant())) throw new StoreUnavailable();
        return prepared;
    }

    /**
     * Accept only the in-process typed artifact produced by the classified
     * crypto seal factory. No deserialize-from-bytes or accepting a bare Envelope.
     * No key calls inside the replayable Mongo callback. Producer provenance,
     * current policy/retention and authorized source remain wiring gates.
     */
    boolean stage(Lease lease, Identity identity, NativeHashResult candidate, Instant expiresAt) {
        if (!matches(lease, identity) || candidate == null || !identity.equals(candidate.identity())
                || expiresAt == null) return false;
        Document ciphertext = encrypted(candidate);
        return ciphertext != null && transition(lease, identity, ciphertext, expiresAt);
    }

    private static Document encrypted(NativeHashResult candidate) {
        var envelope = candidate.envelope();
        if (envelope.formatVersion() != 1 || envelope.ciphertext().length != 80) return null;
        return new Document("formatVersion", 1).append("keyVersion", envelope.keyVersion())
                .append("wrappedDataKey", new Binary(envelope.wrappedDataKey()))
                .append("nonce", new Binary(envelope.nonce())).append("ciphertext", new Binary(envelope.ciphertext()))
                .append("classification", "CLASSIFIED_WORKFLOW_DATA").append("purpose", "WORKFLOW_RECOVERY")
                .append("payloadId", "native-sha256-result-v1");
    }

    /**
     * QA-only completion of one actual immutable native task. Caller must be trusted core producer;
     * in-process artifact identity and exact envelope equality are mandatory, not mere BSON shape.
     * No recovery from a stored envelope alone or business terminal state.
     */
    boolean complete(Lease lease, Identity identity, NativeHashResult candidate, Instant expectedExpiry, MongoDurableGraphResolver graph) {
        if (!matches(lease, identity) || candidate == null || !identity.equals(candidate.identity()) || expectedExpiry == null || graph == null
                || !graph.isBoundTo(client, db.getName())) return false;
        Document ciphertext = encrypted(candidate);
        if (ciphertext == null) return false;
        return transaction((session, now) -> {
            Date evaluated = Date.from(now);
            Bson rootFilter = and(eligible(lease, identity, evaluated), scalar(PLAN, BsonType.DOCUMENT),
                    scalar("taskOccurrenceCursor", BsonType.INT64), eq("taskOccurrenceCursor", 1L),
                    exists("pendingTaskOccurrenceId", false), exists("nativeCompletedAt", false));
            Document root = collection(ROOTS).find(session, rootFilter).first();
            if (root == null || !binding(root, lease, identity).equals(root.get(PLAN))
                    || !admittedAndHeld(session, root, lease)) return false;
            var pin = new DurableLinearGraphValidator.Pin(identity.organizationId(), identity.definitionId(), identity.version());
            var snapshot = graph.resolveSnapshotForNativeProof(session, pin).orElse(null);
            if (snapshot == null || !identity.snapshotId().equals(snapshot.getId())) return false;
            var plan = DurableLinearGraphValidator.validate(pin, snapshot).orElse(null);
            if (plan == null || !plan.orderedTaskIds().equals(java.util.List.of(identity.taskRef()))) return false;
            var rows = collection(OCCURRENCES).find(session, and(eq("organizationId", identity.organizationId()),
                    eq("rootExecutionId", identity.rootExecutionId()))).limit(2).into(new java.util.ArrayList<Document>());
            if (rows.size() != 1) return false;
            Document row = rows.getFirst();
            if (!attemptId(identity).equals(row.get("_id")) || !Integer.valueOf(1).equals(row.get("schemaVersion"))
                    || !identity.organizationId().equals(row.get("organizationId"))
                    || !identity.rootExecutionId().equals(row.get("rootExecutionId"))
                    || !root.getString("admissionId").equals(row.get("admissionId"))
                    || !root.getString("workflowId").equals(row.get("workflowId"))
                    || !identity.definitionId().equals(row.get("workflowDefinitionId"))
                    || !Integer.valueOf(identity.version()).equals(row.get("workflowVersion"))
                    || !identity.snapshotId().equals(row.get("snapshotId"))
                    || !Long.valueOf(identity.wakeGeneration()).equals(row.get("wakeGeneration"))
                    || !Long.valueOf(identity.fence()).equals(row.get("workerFence"))
                    || !lease.owner().equals(row.get("workerOwner")) || !Long.valueOf(0).equals(row.get("ordinal"))
                    || !identity.taskRef().equals(row.get("taskRef")) || !KIND.equals(row.get("nativeEvidenceKind"))
                    || !STAGED.equals(row.get("state")) || !ciphertext.equals(row.get("nativeCiphertext"))
                    || row.containsKey("fixtureOperation") || row.containsKey("fixtureBooleanResult")
                    || row.containsKey("fixtureResultClassification") || row.containsKey("nativeTerminalAt")
                    || !(row.get("preparedAt") instanceof Date prepared) || !(row.get("resolvedAt") instanceof Date resolved)
                    || !(row.get("nativeCiphertextExpiresAt") instanceof Date expiry)
                    || !expiry.equals(Date.from(expectedExpiry))
                    || resolved.before(prepared) || resolved.after(evaluated) || !expiry.after(evaluated)
                    || Duration.between(resolved.toInstant(), expiry.toInstant()).compareTo(maximumRetention) > 0)
                return false;
            long epoch = root.getLong("concurrencySlotEpoch");
            Bson slotFilter = and(eq("_id", identity.rootExecutionId()), scalar("schemaVersion", BsonType.INT32),
                    eq("schemaVersion", 1), exact("organizationId", identity.organizationId()),
                    exact("rootExecutionId", identity.rootExecutionId()), scalar("wakeGeneration", BsonType.INT64),
                    eq("wakeGeneration", identity.wakeGeneration()), scalar("workerFence", BsonType.INT64),
                    eq("workerFence", identity.fence()), exact("status", "HELD"),
                    scalar("inventoryEpoch", BsonType.INT64), eq("inventoryEpoch", epoch),
                    scalar("policyRevision", BsonType.INT64), gt("policyRevision", 0L), lt("policyRevision", Long.MAX_VALUE),
                    scalar("acquiredAt", BsonType.DATE_TIME), exists("releasedAt", false),
                    exists("releasePolicyRevision", false), exists("releaseEvidenceKind", false));
            Document slot = collection(CONCURRENCY_SLOTS).find(session, slotFilter).first();
            if (slot == null) return false;
            Document guard = collection(GUARDS).find(session, and(readyConcurrencyGuard(identity.organizationId()),
                    eq("concurrencyEpoch", epoch), gt("concurrencyInUse", 0L),
                    gte("revision", slot.getLong("policyRevision")))).first();
            if (guard == null) return false;
            Date written = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(written.toInstant()) || !expiry.after(written)) return false;
            long revision = guard.getLong("revision");
            if (collection(GUARDS).updateOne(session, and(readyConcurrencyGuard(identity.organizationId()),
                    eq("concurrencyEpoch", epoch), eq("revision", revision),
                    eq("concurrencyCap", guard.getLong("concurrencyCap")),
                    eq("concurrencyInUse", guard.getLong("concurrencyInUse"))), inc("concurrencyInUse", -1L))
                    .getModifiedCount() != 1) throw new StoreUnavailable();
            if (collection(CONCURRENCY_SLOTS).updateOne(session, and(slotFilter,
                    eq("policyRevision", slot.getLong("policyRevision")), eq("acquiredAt", slot.getDate("acquiredAt"))),
                    combine(set("status", "RELEASED"), set("releasedAt", written),
                            set("releasePolicyRevision", revision), set("releaseEvidenceKind", KIND)))
                    .getModifiedCount() != 1) throw new StoreUnavailable();
            // Write the exact validated occurrence so concurrent alteration produces a write conflict.
            if (collection(OCCURRENCES).updateOne(session, and(eq("_id", attemptId(identity)),
                    exact("organizationId", identity.organizationId()), exact("state", STAGED),
                    eq("nativeCiphertext", ciphertext), eq("nativeCiphertextExpiresAt", expiry),
                    exists("nativeTerminalAt", false)), set("nativeTerminalAt", written))
                    .getModifiedCount() != 1) throw new StoreUnavailable();
            if (collection(ROOTS).updateOne(session, and(rootFilter, active(lease, written),
                    eq(PLAN, root.get(PLAN)), eq("concurrencySlotEpoch", epoch), eq("admissionId", root.getString("admissionId"))),
                    combine(set("status", TERMINAL), set("concurrencySlotHeld", false), set("nativeCompletedAt", written),
                            set("updatedAt", written), unset("workerLeaseUntil"), unset("workerOwner")))
                    .getModifiedCount() != 1) throw new StoreUnavailable();
            audit(session, root, lease, identity, "NATIVE_PROOF_TERMINAL_RELEASE", written, "ACCEPTED");
            return true;
        });
    }

    /** Freeze on unknown, retain slot and cursor; never issue a new prepare. */
    boolean markUnknown(Lease lease, Identity identity) {
        if (!matches(lease, identity)) return false;
        return transition(lease, identity, null, null);
    }

    private boolean transition(Lease lease, Identity identity, Document ciphertext, Instant expiresAt) {
        boolean stage = ciphertext != null;
        return transaction((session, evaluatedAt) -> {
            if (stage && (!expiresAt.isAfter(evaluatedAt) ||
                    Duration.between(evaluatedAt, expiresAt).compareTo(maximumRetention) > 0)) return false;
            Bson rootFilter = and(eligible(lease, identity, Date.from(evaluatedAt)),
                    scalar(PLAN, BsonType.DOCUMENT), scalar("taskOccurrenceCursor", BsonType.INT64),
                    eq("taskOccurrenceCursor", 0L), exact("pendingTaskOccurrenceId", attemptId(identity)));
            Document root = collection(ROOTS).find(session, rootFilter).first();
            if (root == null || !binding(root, lease, identity).equals(root.get(PLAN))
                    || !admittedAndHeld(session, root, lease)) return false;
            Bson attemptFilter = attemptFilter(root, lease, identity);
            Document prepared = collection(OCCURRENCES).find(session, attemptFilter).first();
            if (prepared == null) return false;
            Date written = Date.from(clock.instant());
            Date expiry = stage ? Date.from(expiresAt) : null;
            if (!lease.expiresAt().isAfter(written.toInstant()) || written.before(prepared.getDate("preparedAt"))
                    || (stage && !expiry.after(written))) return false;
            String state = stage ? STAGED : "OUTCOME_UNKNOWN";
            Bson rootUpdate = stage
                    ? combine(set("taskOccurrenceCursor", 1L), unset("pendingTaskOccurrenceId"), set("updatedAt", written))
                    : combine(set("taskOccurrenceBlocked", true), set("updatedAt", written));
            if (collection(ROOTS).updateOne(session, and(rootFilter, eq(PLAN, root.get(PLAN)), active(lease, written)),
                    rootUpdate).getModifiedCount() != 1) throw new StoreUnavailable();
            Bson resultUpdate = combine(set("state", state), set("resolvedAt", written));
            if (stage) resultUpdate = combine(resultUpdate, set("nativeCiphertext", ciphertext),
                    set("nativeCiphertextExpiresAt", expiry));
            if (collection(OCCURRENCES).updateOne(session, attemptFilter, resultUpdate).getModifiedCount() != 1)
                throw new StoreUnavailable();
            audit(session, root, lease, identity, stage ? "NATIVE_PROOF_CIPHERTEXT_STAGED" : "NATIVE_PROOF_OUTCOME_UNKNOWN",
                    written, stage ? "ACCEPTED" : "UNKNOWN");
            return true;
        });
    }

    private static Bson attemptFilter(Document root, Lease lease, Identity identity) {
        return and(eq("_id", attemptId(identity)), scalar("schemaVersion", BsonType.INT32), eq("schemaVersion", 1),
                exact("organizationId", identity.organizationId()), exact("rootExecutionId", identity.rootExecutionId()),
                exact("admissionId", root.getString("admissionId")), exact("workflowId", root.getString("workflowId")),
                exact("workflowDefinitionId", identity.definitionId()), scalar("workflowVersion", BsonType.INT32),
                eq("workflowVersion", identity.version()), exact("snapshotId", identity.snapshotId()),
                scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", identity.wakeGeneration()),
                scalar("workerFence", BsonType.INT64), eq("workerFence", identity.fence()), exact("workerOwner", lease.owner()),
                scalar("ordinal", BsonType.INT64), eq("ordinal", identity.ordinal()), exact("taskRef", identity.taskRef()),
                exact("nativeEvidenceKind", KIND), exact("state", "PREPARED"), scalar("preparedAt", BsonType.DATE_TIME),
                exists("resolvedAt", false), exists("nativeCiphertext", false), exists("nativeCiphertextExpiresAt", false),
                exists("fixtureOperation", false), exists("fixtureResultClassification", false), exists("fixtureBooleanResult", false));
    }

    private static Bson eligible(Lease lease, Identity identity, Date now) {
        return and(active(lease, now), exact("pool", "PRODUCTION"), exact("workflowDefinitionId", identity.definitionId()),
                scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", identity.version()),
                scalar("workflowId", BsonType.STRING), scalar("admissionId", BsonType.STRING),
                scalar("concurrencySlotHeld", BsonType.BOOLEAN), eq("concurrencySlotHeld", true),
                scalar("concurrencySlotEpoch", BsonType.INT64), gt("concurrencySlotEpoch", 0L),
                exists(FixtureTerminalStore.PLAN, false), exists("fixtureCompletedAt", false),
                exists("pendingTaskFixtureOperation", false), exists("taskOccurrenceBlocked", false));
    }

    private static Document binding(Document root, Lease lease, Identity identity) {
        return new Document("schemaVersion", 1).append("kind", KIND)
                .append("organizationId", identity.organizationId()).append("rootExecutionId", identity.rootExecutionId())
                .append("admissionId", root.getString("admissionId")).append("workflowId", root.getString("workflowId"))
                .append("workflowDefinitionId", identity.definitionId()).append("workflowVersion", identity.version())
                .append("snapshotId", identity.snapshotId()).append("ordinal", identity.ordinal()).append("taskRef", identity.taskRef())
                .append("wakeGeneration", identity.wakeGeneration()).append("workerFence", identity.fence())
                .append("workerOwner", lease.owner()).append("slotEpoch", root.getLong("concurrencySlotEpoch"));
    }

    private boolean admittedAndHeld(ClientSession session, Document root, Lease lease) {
        String run = lease.intent().executionId(), org = lease.intent().organizationId();
        String admission = root.getString("admissionId");
        if (admission == null || !admission.matches("[0-9a-f]{64}") ||
                !root.getString("workflowId").matches("[A-Za-z0-9_-]{1,128}")) return false;
        if (collection(ADMISSIONS).find(session, and(eq("_id", admission), exact("organizationId", org),
                exact("rootExecutionId", run), exact("workflowId", root.getString("workflowId")),
                exact("workflowDefinitionId", root.getString("workflowDefinitionId")), exact("pool", "PRODUCTION"),
                scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", root.getInteger("workflowVersion"))))
                .projection(new Document("_id", 1)).first() == null) return false;
        long epoch = root.getLong("concurrencySlotEpoch");
        Document slot = collection(CONCURRENCY_SLOTS).find(session, and(eq("_id", run), exact("organizationId", org),
                exact("rootExecutionId", run), exact("status", "HELD"), scalar("schemaVersion", BsonType.INT32),
                eq("schemaVersion", 1), scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", 0L),
                scalar("workerFence", BsonType.INT64), eq("workerFence", 1L), scalar("inventoryEpoch", BsonType.INT64),
                eq("inventoryEpoch", epoch), scalar("policyRevision", BsonType.INT64), gt("policyRevision", 0L),
                scalar("acquiredAt", BsonType.DATE_TIME), exists("releasedAt", false),
                exists("releasePolicyRevision", false), exists("releaseEvidenceKind", false))).first();
        if (slot == null) return false;
        return collection(GUARDS).find(session, and(readyConcurrencyGuard(org), eq("concurrencyEpoch", epoch),
                gt("concurrencyInUse", 0L), gte("revision", slot.getLong("policyRevision"))))
                .projection(new Document("_id", 1)).first() != null;
    }

    private void audit(ClientSession session, Document root, Lease lease, Identity identity, String action,
                       Date written, String outcome) {
        String event = UUID.randomUUID().toString(), org = identity.organizationId(), run = identity.rootExecutionId();
        collection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", action + ":" + attemptId(identity))
                .append("operationId", run).append("correlationId", run).append("domain", "EXECUTION")
                .append("action", action).append("source", "ENGINE").append("producer", "native-ciphertext-proof")
                .append("actorKind", "SERVICE").append("actorRef", lease.owner()).append("resourceType", "TASK_OCCURRENCE")
                .append("resourceId", attemptId(identity)).append("rootRunId", run).append("workflowId", root.getString("workflowId"))
                .append("workflowVersion", identity.version()).append("taskRef", identity.taskRef())
                .append("occurrenceOrdinal", identity.ordinal()).append("wakeGeneration", identity.wakeGeneration())
                .append("workerFence", identity.fence()).append("outcome", outcome).append("evidenceKind", KIND)
                .append("occurredAt", written).append("recordedAt", written));
        collection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org).append("eventId", event)
                .append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING").append("dueAt", written)
                .append("attempts", 0L).append("publisherFence", 0L));
    }

    private boolean transaction(AdmissionTransactionRunner.Work<Boolean> work) {
        var result = runner.run(work);
        if (result instanceof AdmissionTransactionRunner.Committed<Boolean> committed) return committed.value();
        throw new StoreUnavailable(); // no retry/re-entry authority after unknown transaction outcome
    }

    private static boolean matches(Lease lease, Identity identity) {
        return lease != null && identity != null && identity.ordinal() == 0 && lease.fence() == identity.fence()
                && lease.intent().wakeGeneration() == identity.wakeGeneration()
                && lease.intent().organizationId().equals(identity.organizationId())
                && lease.intent().executionId().equals(identity.rootExecutionId());
    }

    private static String attemptId(Identity identity) { return identity.rootExecutionId() + ":0"; }
    private static Bson exact(String field, String value) {
        return and(scalar(field, BsonType.STRING), eq(field, value));
    }
    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
}
