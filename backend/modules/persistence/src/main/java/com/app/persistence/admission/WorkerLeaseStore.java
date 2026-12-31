package com.app.persistence.admission;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoCollection;
import org.bson.Document;
import org.bson.BsonType;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/** Dormant initial worker lease and optional strict staged tenant slot claim. No recovery, execution or ingress. */
public final class WorkerLeaseStore {
    static final String CONCURRENCY_SLOTS = "execution_concurrency_slots";
    private static final List<String> CONCURRENCY_FIELDS = List.of(
            "concurrencyState", "concurrencyEpoch", "concurrencyCap", "concurrencyInUse");
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;
    private final Duration duration;

    public WorkerLeaseStore(MongoClient client, String database, Clock trustedQaClock,
                            AdmissionTransactionRunner.Limits limits, Duration duration) {
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock = Objects.requireNonNull(trustedQaClock);
        this.runner = new AdmissionTransactionRunner(client, clock, limits);
        this.duration = Objects.requireNonNull(duration);
        if (duration.compareTo(Duration.ofMillis(1)) < 0 || duration.compareTo(Duration.ofMinutes(5)) > 0)
            throw new IllegalArgumentException("Invalid worker lease duration");
    }

    public record Lease(DispatchOutboxStore.Intent intent, String owner, long fence, Instant expiresAt) {
        public Lease {
            Objects.requireNonNull(intent);
            validateOwner(owner);
            Objects.requireNonNull(expiresAt);
            if (fence < 1) throw new IllegalArgumentException("Invalid worker fence");
        }
    }
    public static final class StoreUnavailable extends RuntimeException {
        StoreUnavailable() { super("Worker ownership unavailable"); }
    }

    /** Legacy marker-free fixture only. Never enable this path on live traffic. */
    public Optional<Lease> claim(DispatchOutboxStore.Intent intent, String owner) {
        return claimInitial(intent, owner, false);
    }

    /** Enforces a ready tenant inventory and one held slot in the same transaction as the claim. */
    public Optional<Lease> claimWithTenantConcurrencySlot(DispatchOutboxStore.Intent intent, String owner) {
        return claimInitial(intent, owner, true);
    }

    private Optional<Lease> claimInitial(DispatchOutboxStore.Intent intent, String owner, boolean requireSlot) {
        Objects.requireNonNull(intent);
        validateOwner(owner);
        if (intent.wakeGeneration() != 0) return Optional.empty();
        var result = runner.run((session, evaluatedAt) -> {
            Date now = Date.from(evaluatedAt);
            Date expires = Date.from(evaluatedAt.plus(duration));
            Bson rootFilter = and(identity(intent), eq("status", "QUEUED"),
                    scalar("workerFence", BsonType.INT64), eq("workerFence", 0L),
                    exists("workerOwner", false), exists("workerLeaseUntil", false),
                    exists("concurrencySlotHeld", false), exists("concurrencySlotEpoch", false),
                    scalar("admissionId", BsonType.STRING), scalar("workflowId",BsonType.STRING),
                    scalar("workflowDefinitionId",BsonType.STRING), scalar("workflowVersion",BsonType.INT32));
            if (requireSlot) {
                rootFilter = and(rootFilter, scalar("pool", BsonType.STRING), eq("pool", "PRODUCTION"),
                        gt("workflowVersion", 0));
            }
            Document root = collection(ROOTS).find(session, rootFilter).first();
            if (root == null) return Optional.<Lease>empty();
            Bson admissionFilter = and(
                    eq("_id", root.getString("admissionId")), scalar("organizationId",BsonType.STRING), eq("organizationId", intent.organizationId()),
                    scalar("rootExecutionId",BsonType.STRING),scalar("workflowId",BsonType.STRING),
                    scalar("workflowDefinitionId",BsonType.STRING),scalar("workflowVersion",BsonType.INT32),
                    eq("rootExecutionId", intent.executionId()), eq("workflowId", root.getString("workflowId")),
                    eq("workflowDefinitionId", root.getString("workflowDefinitionId")),
                    eq("workflowVersion", root.getInteger("workflowVersion")));
            if (requireSlot) {
                admissionFilter = and(admissionFilter, scalar("pool", BsonType.STRING), eq("pool", "PRODUCTION"));
            }
            if (collection(ADMISSIONS).find(session, admissionFilter).first() == null)
                return Optional.<Lease>empty();
            // LEASED permits a real broker delivery before publisher confirmation is persisted.
            Document dispatch = collection(OUTBOX).find(session, and(
                    eq("_id", intent.executionId() + ":0"), scalar("organizationId",BsonType.STRING), eq("organizationId", intent.organizationId()),
                    scalar("executionId",BsonType.STRING),
                    eq("executionId", intent.executionId()), scalar("schemaVersion", BsonType.INT32),
                    eq("schemaVersion", 1), scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", 0L),
                    scalar("status", BsonType.STRING), in("status", "LEASED", "SENT"),
                    scalar("dueAt", BsonType.DATE_TIME), lte("dueAt", now))).first();
            if (dispatch == null) return Optional.<Lease>empty();

            Document guard;
            if (requireSlot) {
                guard = collection(GUARDS).find(session, readyConcurrencyGuard(intent.organizationId())).first();
                if (guard == null || guard.getLong("concurrencyInUse") >= guard.getLong("concurrencyCap"))
                    return Optional.<Lease>empty();
                // Any pre-existing slot row for this root, including malformed/foreign inventory, denies.
                if (collection(CONCURRENCY_SLOTS).find(session, eq("_id", intent.executionId())).first() != null)
                    return Optional.<Lease>empty();
                if (collection(GUARDS).updateOne(session, and(readyConcurrencyGuard(intent.organizationId()),
                        eq("revision", guard.getLong("revision")),
                        eq("concurrencyEpoch", guard.getLong("concurrencyEpoch")),
                        eq("concurrencyCap", guard.getLong("concurrencyCap")),
                        eq("concurrencyInUse", guard.getLong("concurrencyInUse"))),
                        inc("concurrencyInUse", 1L)).getModifiedCount() != 1)
                    throw new IllegalStateException("Concurrency guard changed");
                collection(CONCURRENCY_SLOTS).insertOne(session, new Document("_id", intent.executionId())
                        .append("schemaVersion", 1).append("organizationId", intent.organizationId())
                        .append("rootExecutionId", intent.executionId()).append("wakeGeneration", 0L)
                        .append("workerFence", 1L).append("status", "HELD")
                        .append("policyRevision", guard.getLong("revision"))
                        .append("inventoryEpoch", guard.getLong("concurrencyEpoch")).append("acquiredAt", now));
            } else {
                // Even the marker-free QA path serializes on the guard, so it cannot race
                // provisioning the strict marker on that same document. It is not a live route.
                Bson legacy = legacyFixtureGuard(intent.organizationId());
                guard = collection(GUARDS).find(session, legacy).first();
                if (guard == null) return Optional.<Lease>empty();
                Bson observed = guard.containsKey("fixtureLegacyClaimSequence")
                        ? eq("fixtureLegacyClaimSequence", guard.getLong("fixtureLegacyClaimSequence"))
                        : exists("fixtureLegacyClaimSequence", false);
                if (collection(GUARDS).updateOne(session, and(legacy, eq("revision", guard.getLong("revision")),
                        observed), inc("fixtureLegacyClaimSequence", 1L)).getModifiedCount() != 1)
                    throw new IllegalStateException("Fixture guard changed");
            }

            Bson update = combine(set("status","RUNNING"), set("workerOwner",owner),
                    set("workerLeaseUntil",expires), inc("workerFence",1L), set("updatedAt",now));
            if (requireSlot) {
                update = combine(update, set("concurrencySlotHeld", true),
                        set("concurrencySlotEpoch", guard.getLong("concurrencyEpoch")));
            }
            if (collection(ROOTS).updateOne(session, rootFilter, update).getModifiedCount() != 1)
                throw new IllegalStateException("Root claim changed");
            String event = UUID.randomUUID().toString();
            Document claimEvent = new Document("_id",event).append("eventId",event)
                    .append("schemaVersion",1).append("partitionType","VERIFIED_ORG")
                    .append("partitionScopeId",intent.organizationId()).append("organizationId",intent.organizationId())
                    .append("operationEventKey","worker-claim:"+intent.executionId()+":0:1")
                    .append("operationId",intent.executionId()).append("correlationId",intent.executionId())
                    .append("domain","EXECUTION").append("action","WORKER_CLAIM").append("source","ENGINE")
                    .append("producer","worker-lease").append("actorKind","SERVICE").append("actorRef",owner)
                    .append("resourceType","WORKFLOW_EXECUTION").append("resourceId",intent.executionId())
                    .append("rootRunId",intent.executionId()).append("workflowId",root.getString("workflowId"))
                    .append("workflowVersion",root.getInteger("workflowVersion")).append("wakeGeneration",0L)
                    .append("workerFence",1L).append("outcome","ACCEPTED").append("occurredAt",now).append("recordedAt",now);
            if (requireSlot) claimEvent.append("policyVersion", guard.getLong("revision"));
            collection(JOURNAL).insertOne(session, claimEvent);
            collection(DELIVERY).insertOne(session, new Document("_id",event).append("schemaVersion",1)
                    .append("partitionType","VERIFIED_ORG").append("partitionScopeId",intent.organizationId())
                    .append("eventId",event).append("sinkId","CANONICAL_PROJECTION").append("status","PENDING")
                    .append("dueAt",now).append("attempts",0L).append("publisherFence",0L));
            return Optional.of(new Lease(intent,owner,1L,expires.toInstant()));
        });
        if (result instanceof AdmissionTransactionRunner.Committed<Optional<Lease>> committed) {
            return committed.value().filter(lease -> lease.expiresAt().isAfter(clock.instant()));
        }
        // Uncertain or failed claim never returns authority; no blind retry / reclaim.
        throw new StoreUnavailable();
    }

    /** Renew only exact live lease token; the prior expiry token becomes invalid after renewal. */
    public Optional<Lease> heartbeat(Lease lease) {
        Objects.requireNonNull(lease);
        Date now = Date.from(clock.instant());
        Date next = Date.from(now.toInstant().plus(duration));
        if (!next.toInstant().isAfter(lease.expiresAt())) return Optional.empty();
        try {
            if (collection(ROOTS).updateOne(active(lease, now), combine(set("workerLeaseUntil", next),
                    set("updatedAt",now))).getModifiedCount() != 1) return Optional.empty();
            return next.toInstant().isAfter(clock.instant())
                    ? Optional.of(new Lease(lease.intent(),lease.owner(),lease.fence(),next.toInstant()))
                    : Optional.empty();
        } catch (MongoException error) { throw new StoreUnavailable(); }
    }

    /** Advisory majority preflight only; any mutation must use the same lease predicate atomically. */
    public boolean holdsLease(Lease lease) {
        Objects.requireNonNull(lease);
        try {
            return collection(ROOTS).find(active(lease,Date.from(clock.instant())))
                    .projection(new Document("_id",1)).first() != null
                    && lease.expiresAt().isAfter(clock.instant());
        } catch (MongoException error) { throw new StoreUnavailable(); }
    }

    private static Bson guardIdentity(String organizationId) {
        // The established guard key is the org. A redundant tenant field must agree if present.
        return and(eq("_id", organizationId),
                or(exists("organizationId", false),
                        and(scalar("organizationId", BsonType.STRING), eq("organizationId", organizationId))));
    }

    private static Bson legacyFixtureGuard(String organizationId) {
        return and(guardIdentity(organizationId), scalar("state", BsonType.STRING), eq("state", "ACTIVE"),
                scalar("revision", BsonType.INT64), gt("revision", 0L), lt("revision", Long.MAX_VALUE),
                exists("stagedTransition", false), exists("pendingEntitlement", false),
                and(CONCURRENCY_FIELDS.stream().map(field -> exists(field, false)).toList()),
                or(exists("fixtureLegacyClaimSequence", false),
                        and(scalar("fixtureLegacyClaimSequence", BsonType.INT64),
                                gte("fixtureLegacyClaimSequence", 0L),
                                lt("fixtureLegacyClaimSequence", Long.MAX_VALUE))));
    }

    private static Bson readyConcurrencyGuard(String organizationId) {
        return and(guardIdentity(organizationId), scalar("state", BsonType.STRING), eq("state", "ACTIVE"),
                scalar("revision", BsonType.INT64), gt("revision", 0L), lt("revision", Long.MAX_VALUE),
                exists("stagedTransition", false), exists("pendingEntitlement", false),
                scalar("concurrencyState", BsonType.STRING), eq("concurrencyState", "READY"),
                scalar("concurrencyEpoch", BsonType.INT64), gt("concurrencyEpoch", 0L),
                scalar("concurrencyCap", BsonType.INT64), gte("concurrencyCap", 0L),
                scalar("concurrencyInUse", BsonType.INT64), gte("concurrencyInUse", 0L));
    }

    private Bson active(Lease lease, Date now) {
        return and(identity(lease.intent()), eq("status","RUNNING"), scalar("workerFence",BsonType.INT64),
                eq("workerFence",lease.fence()), scalar("workerOwner",BsonType.STRING), eq("workerOwner",lease.owner()),
                scalar("workerLeaseUntil",BsonType.DATE_TIME),eq("workerLeaseUntil",Date.from(lease.expiresAt())),
                gt("workerLeaseUntil",now));
    }
    private static Bson identity(DispatchOutboxStore.Intent intent) {
        return and(eq("_id",intent.executionId()),scalar("organizationId",BsonType.STRING),
                eq("organizationId",intent.organizationId()),scalar("wakeGeneration",BsonType.INT64),
                eq("wakeGeneration",intent.wakeGeneration()),scalar("status",BsonType.STRING));
    }
    private static Bson scalar(String field, BsonType type) {
        return and(type(field,type),not(type(field,BsonType.ARRAY)));
    }
    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
    private static void validateOwner(String owner) {
        if (owner == null || !owner.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid worker owner");
    }
}
