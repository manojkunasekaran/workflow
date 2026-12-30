package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Updates.inc;

/**
 * Dormant manual, asynchronous, production-pool, empty-input admission prototype.
 * Not a bean, public API, authorization provider, migration or dispatch implementation.
 * All callbacks must perform only database reads using the provided session.
 */
public final class ManualAdmissionStore {
    static final String GUARDS = "execution_policy_guards";
    static final String USAGE = "execution_usage_buckets";
    static final String ADMISSIONS = "execution_admissions";
    static final String JOURNAL = "canonical_audit_events";
    static final String DELIVERY = "audit_delivery_outbox";
    static final String OUTBOX = "execution_dispatch_outbox";
    static final String ROOTS = CollectionNames.WORKFLOW_EXECUTIONS;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final byte[] key;
    private final Authorization authorization;

    public ManualAdmissionStore(MongoClient client, String database, Clock clock,
                                AdmissionTransactionRunner.Limits limits,
                                byte[] stableHmacKey, Authorization authorization) {
        Objects.requireNonNull(client);
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.runner = new AdmissionTransactionRunner(client, clock, limits);
        if (stableHmacKey == null || stableHmacKey.length < 32)
            throw new IllegalArgumentException("Stable admission HMAC key required");
        this.key = stableHmacKey.clone();
        this.authorization = Objects.requireNonNull(authorization);
    }

    /** Trusted ingress supplies verified actor/organization, never raw request claims. */
    public record Command(String organizationId, String actorRef, String workflowId,
                          Integer requestedVersion, String idempotencyKey) {
        public Command {
            validateId(organizationId);
            validateId(actorRef);
            validateId(workflowId);
            if (requestedVersion != null && requestedVersion < 1)
                throw new IllegalArgumentException("Invalid version");
            if (idempotencyKey == null || idempotencyKey.isBlank()
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(idempotencyKey)
                    || idempotencyKey.getBytes(StandardCharsets.UTF_8).length > 128)
                throw new IllegalArgumentException("Invalid idempotency key");
        }
        @Override public String toString() { return "ManualAdmissionCommand[redacted]"; }
    }

    /** Resolve authorized immutable snapshot; null denies. Identity must be verified by adapter. */
    public record Pin(String workflowDefinitionId, int version) {
        public Pin {
            validateId(workflowDefinitionId);
            if (version < 1) throw new IllegalArgumentException("Invalid pinned version");
        }
    }
    public interface Authorization {
        Pin resolveNew(ClientSession session, Command command);
        boolean canReadExisting(ClientSession session, Command command, String rootId, Pin pin);
    }
    public enum Decision { ACCEPTED, REPLAYED, DENIED, CONFLICT, DAILY_QUOTA, MONTHLY_QUOTA, UNAVAILABLE }
    public record Outcome(Decision decision, String rootId, Integer version) {}
    private static Outcome outcome(Decision decision) { return new Outcome(decision, null, null); }

    /** Unknown commits return retryable UNAVAILABLE: caller must reuse exactly the same scoped key. */
    public Outcome admit(Command command) {
        Objects.requireNonNull(command);
        String identity = digest("manual-admission-v1", command.organizationId(), command.actorRef(),
                command.workflowId(), command.idempotencyKey());
        String fingerprint = digest("manual-empty-input-fingerprint-v1", command.organizationId(),
                command.actorRef(), command.workflowId(), Objects.toString(command.requestedVersion(), "latest"));
        var result = runner.run((session, now) -> execute(session, now, command, identity, fingerprint));
        if (result instanceof AdmissionTransactionRunner.Committed<Outcome> accepted) return accepted.value();
        // Never blindly rerun after uncertain commit. Fresh client retry reads the accepted row first.
        return outcome(Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Instant now, Command command,
                            String identity, String fingerprint) {
        String org = command.organizationId();
        Document existing = collection(ADMISSIONS).find(session, and(eq("_id", identity),
                eq("organizationId", org), eq("actorRef", command.actorRef()),
                eq("workflowId", command.workflowId()))).first();
        if (existing != null) {
            String rootId = existing.getString("rootExecutionId");
            Pin pin = new Pin(existing.getString("workflowDefinitionId"), existing.getInteger("workflowVersion"));
            Document root = collection(ROOTS).find(session, and(eq("_id", rootId), eq("organizationId", org),
                    eq("workflowId", command.workflowId()), eq("workflowDefinitionId", pin.workflowDefinitionId()),
                    eq("workflowVersion", pin.version()), eq("admissionId", identity))).first();
            if (root == null || !authorization.canReadExisting(session, command, rootId, pin))
                return outcome(Decision.DENIED);
            if (!fingerprint.equals(existing.getString("fingerprint"))) return outcome(Decision.CONFLICT);
            return new Outcome(Decision.REPLAYED, rootId, pin.version());
        }
        Pin pin = authorization.resolveNew(session, command);
        if (pin == null || (command.requestedVersion() != null && command.requestedVersion() != pin.version()))
            return outcome(Decision.DENIED);
        Document guard = collection(GUARDS).find(session, eq("_id", org)).first();
        if (guard == null || !"ACTIVE".equals(guard.getString("state"))) return outcome(Decision.UNAVAILABLE);
        // This slice supports only settled fixed-zone effective policies; no transition/entitlement writer.
        if (guard.containsKey("stagedTransition") || guard.containsKey("pendingEntitlement"))
            return outcome(Decision.UNAVAILABLE);
        long revision = guard.getLong("revision");
        Long sequence = guard.getLong("admissionSequence");
        if (sequence == null || sequence < 0 || sequence == Long.MAX_VALUE)
            return outcome(Decision.UNAVAILABLE);
        var policy = new ExecutionQuotaPolicy(revision, ZoneId.of(guard.getString("zone")),
                new ExecutionQuotaPolicy.Limits(guard.getLong("daily"), guard.getLong("monthly")),
                new ExecutionQuotaPolicy.Limits(guard.getLong("testDaily"), guard.getLong("testMonthly")));
        var windows = CalendarQuotaWindows.at(policy, now);
        var daily = bucket(org, policy.zone().getId(), "DAILY", windows.daily());
        var monthly = bucket(org, policy.zone().getId(), "MONTHLY", windows.monthly());
        // Read and validate both under the same snapshot before any writes, so denial commits no mutation.
        long dailyCount = count(session, daily);
        long monthlyCount = count(session, monthly);
        if (dailyCount >= policy.production().daily()) return outcome(Decision.DAILY_QUOTA);
        if (monthlyCount >= policy.production().monthly()) return outcome(Decision.MONTHLY_QUOTA);

        // Every authorized policy writer MUST update this same guard under CAS; no mixed writer enablement.
        if (collection(GUARDS).updateOne(session, and(eq("_id", org), eq("revision", revision),
                eq("state", "ACTIVE"), eq("admissionSequence", sequence)), inc("admissionSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Guard changed");
        increment(session, daily, dailyCount);
        increment(session, monthly, monthlyCount);

        String root = UUID.randomUUID().toString();
        String event = UUID.randomUUID().toString();
        Date time = Date.from(now);
        collection(ADMISSIONS).insertOne(session, new Document("_id", identity)
                .append("organizationId", org).append("originNamespace", "MANUAL_V1")
                .append("actorRef", command.actorRef()).append("workflowId", command.workflowId())
                .append("fingerprint", fingerprint).append("digestVersion", 1)
                .append("rootExecutionId", root).append("workflowDefinitionId", pin.workflowDefinitionId())
                .append("workflowVersion", pin.version()).append("pool", "PRODUCTION")
                .append("policyRevision", revision).append("dailyBucketId", daily.getString("_id"))
                .append("monthlyBucketId", monthly.getString("_id")).append("acceptedAt", time)
                .append("eventId", event));
        // Explicit persistence representation of existing WorkflowExecution fields; additive dormant metadata.
        collection(ROOTS).insertOne(session, new Document("_id", root)
                .append("organizationId", org).append("workflowId", command.workflowId())
                .append("workflowDefinitionId", pin.workflowDefinitionId()).append("workflowVersion", pin.version())
                .append("executionType", "ASYNC").append("status", "QUEUED").append("triggeredBy", "MANUAL")
                .append("startTime", time).append("createdAt", time).append("updatedAt", time)
                .append("createdBy", command.actorRef()).append("lastModifiedBy", command.actorRef())
                .append("taskExecutionSummaries", List.of()).append("triggerInputs", new Document())
                .append("taskOutputs", new Document()).append("admissionId", identity)
                .append("pool", "PRODUCTION").append("wakeGeneration", 0L).append("workerFence", 0L));
        collection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", digest("accepted-event-v1", identity))
                .append("operationId", root).append("correlationId", root).append("domain", "EXECUTION")
                .append("action", "ROOT_ADMISSION").append("source", "MANUAL").append("producer", "admission")
                .append("actorKind", "USER").append("actorRef", command.actorRef())
                .append("resourceType", "WORKFLOW_EXECUTION").append("resourceId", root)
                .append("workflowId", command.workflowId()).append("workflowVersion", pin.version())
                .append("rootRunId", root).append("wakeGeneration", 0L).append("outcome", "ACCEPTED")
                .append("policyVersion", revision).append("occurredAt", time).append("recordedAt", time));
        collection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION")
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L)
                .append("publisherFence", 0L));
        collection(OUTBOX).insertOne(session, new Document("_id", root + ":0").append("schemaVersion", 1)
                .append("executionId", root).append("organizationId", org).append("wakeGeneration", 0L)
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L)
                .append("publisherFence", 0L));
        return new Outcome(Decision.ACCEPTED, root, pin.version());
    }

    private Document bucket(String org, String zone, String metric, CalendarQuotaWindows.Window window) {
        // Revision and cap deliberately excluded; cap edits do not restart accounting.
        return new Document("_id", digest("usage-v1", org, "PRODUCTION", zone,
                metric, window.startInclusive().toString(), window.endExclusive().toString()))
                .append("scopeType", "ORGANIZATION").append("scopeId", org)
                .append("pool", "PRODUCTION").append("metric", metric).append("zone", zone)
                .append("windowStartUtc", Date.from(window.startInclusive()))
                .append("windowEndUtc", Date.from(window.endExclusive()));
    }

    private long count(ClientSession session, Document bucket) {
        Document row = collection(USAGE).find(session, eq("_id", bucket.getString("_id"))).first();
        if (row == null) return 0;
        for (var entry : bucket.entrySet())
            if (!Objects.equals(entry.getValue(), row.get(entry.getKey())))
                throw new IllegalStateException("Bucket identity mismatch");
        long count = row.getLong("count");
        if (count < 0) throw new IllegalStateException("Invalid count");
        return count;
    }

    private void increment(ClientSession session, Document bucket, long observed) {
        // Guard serializes writers in an org including first use; update no-upsert then insert only for absence.
        var update = collection(USAGE).updateOne(session,
                and(eq("_id", bucket.getString("_id")), eq("count", observed)), inc("count", 1L));
        if (update.getModifiedCount() == 1) return;
        if (observed != 0) throw new IllegalStateException("Counter changed");
        collection(USAGE).insertOne(session, new Document(bucket).append("count", 1L));
    }

    /** Explicit fixture/migration helper only. No automatic schema bootstrapping or live use. */
    void createSchemaForVerifiedEmptyFixture() {
        for (String name : List.of(GUARDS, USAGE, ADMISSIONS, JOURNAL, DELIVERY, OUTBOX, ROOTS))
            db.createCollection(name);
        IndexOptions unique = new IndexOptions().unique(true);
        collection(ADMISSIONS).createIndex(ascending("rootExecutionId"), unique);
        collection(USAGE).createIndex(ascending("scopeType", "scopeId", "pool", "metric",
                "zone", "windowStartUtc", "windowEndUtc"), unique);
        collection(JOURNAL).createIndex(ascending("partitionType", "partitionScopeId", "operationEventKey"), unique);
        collection(JOURNAL).createIndex(ascending("eventId"), unique);
        collection(DELIVERY).createIndex(ascending("partitionType", "partitionScopeId", "eventId", "sinkId"), unique);
        collection(OUTBOX).createIndex(ascending("executionId", "wakeGeneration"), unique);
    }
    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
    private static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid opaque identity");
    }
    private String digest(String... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                mac.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                mac.update(bytes);
            }
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Admission digest unavailable");
        }
    }
}
