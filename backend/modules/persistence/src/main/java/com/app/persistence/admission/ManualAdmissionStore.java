package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Indexes.ascending;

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
    private final AdmissionHmac hmac;
    private final Authorization authorization;

    public ManualAdmissionStore(MongoClient client, String database, Clock clock,
                                AdmissionTransactionRunner.Limits limits,
                                byte[] stableHmacKey, Authorization authorization) {
        Objects.requireNonNull(client);
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.runner = new AdmissionTransactionRunner(client, clock, limits);
        this.hmac = new AdmissionHmac(stableHmacKey);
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
            // Mongo equality can match array elements. Confirm exact scalar identities before replay,
            // even if the current authorization adapter also validates the scoped historical root.
            if (!identity.equals(existing.get("_id")) || !org.equals(existing.get("organizationId"))
                    || !command.actorRef().equals(existing.get("actorRef"))
                    || !command.workflowId().equals(existing.get("workflowId"))
                    || !"MANUAL_V1".equals(existing.get("originNamespace"))
                    || !"PRODUCTION".equals(existing.get("pool"))
                    || !Integer.valueOf(1).equals(existing.get("digestVersion"))
                    || !(existing.get("rootExecutionId") instanceof String rootId) || !rootId.matches("[A-Za-z0-9_-]{1,128}")
                    || !(existing.get("workflowDefinitionId") instanceof String definitionId) || !definitionId.matches("[A-Za-z0-9_-]{1,128}")
                    || !(existing.get("workflowVersion") instanceof Integer version) || version < 1
                    || !(existing.get("fingerprint") instanceof String storedFingerprint)
                    || !storedFingerprint.matches("[0-9a-f]{64}")) return outcome(Decision.DENIED);
            Pin pin = new Pin(definitionId, version);
            Document root = collection(ROOTS).find(session, and(eq("_id", rootId), eq("organizationId", org),
                    eq("workflowId", command.workflowId()), eq("workflowDefinitionId", pin.workflowDefinitionId()),
                    eq("workflowVersion", pin.version()), eq("admissionId", identity))).first();
            if (root == null || !rootId.equals(root.get("_id")) || !org.equals(root.get("organizationId"))
                    || !command.workflowId().equals(root.get("workflowId"))
                    || !pin.workflowDefinitionId().equals(root.get("workflowDefinitionId"))
                    || !Integer.valueOf(pin.version()).equals(root.get("workflowVersion"))
                    || !identity.equals(root.get("admissionId"))
                    || !authorization.canReadExisting(session, command, rootId, pin))
                return outcome(Decision.DENIED);
            if (!fingerprint.equals(storedFingerprint)) return outcome(Decision.CONFLICT);
            return new Outcome(Decision.REPLAYED, rootId, pin.version());
        }
        Pin pin = authorization.resolveNew(session, command);
        if (pin == null || (command.requestedVersion() != null && command.requestedVersion() != pin.version()))
            return outcome(Decision.DENIED);
        return new AtomicRootAdmissionWrites(db,hmac).create(session,now,
                new AtomicRootAdmissionWrites.ManualUser(org,command.actorRef(),command.workflowId()),
                pin,identity,fingerprint);
    }

    /** Explicit fixture/migration helper only. No automatic schema bootstrapping or live use. */
    void createSchemaForVerifiedEmptyFixture() {
        for (String name : List.of(GUARDS, USAGE, ADMISSIONS, JOURNAL, DELIVERY, OUTBOX, ROOTS))
            db.createCollection(name);
        IndexOptions unique = new IndexOptions().unique(true);
        collection(ADMISSIONS).createIndex(ascending("rootExecutionId"), unique);
        collection(USAGE).createIndex(UsageBucketIdentity.indexKeys(), unique);
        collection(JOURNAL).createIndex(ascending("partitionType", "partitionScopeId", "operationEventKey"), unique);
        collection(JOURNAL).createIndex(ascending("eventId"), unique);
        collection(DELIVERY).createIndex(ascending("partitionType", "partitionScopeId", "eventId", "sinkId"), unique);
        collection(OUTBOX).createIndex(ascending("executionId", "wakeGeneration"), unique);
    }
    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
    private static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid opaque identity");
    }
    private String digest(String... parts) { return hmac.digest(parts); }
}
