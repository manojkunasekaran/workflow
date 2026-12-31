package com.app.persistence.admission;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant point-CAS outbox ownership primitives. Never publishes or touches root state.
 * The caller is a trusted internal publisher; tenant hints do not confer authorization.
 * The injected clock is only for isolated QA pending primary-clock readiness.
 */
public final class DispatchOutboxStore {
    private static final int VERSION = 1;
    private final MongoCollection<Document> rows;
    private final Clock clock;
    private final Limits limits;

    public DispatchOutboxStore(MongoDatabase database, Clock trustedQaClock, Limits limits) {
        rows = Objects.requireNonNull(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true))
                .getCollection(ManualAdmissionStore.OUTBOX);
        clock = Objects.requireNonNull(trustedQaClock);
        this.limits = Objects.requireNonNull(limits);
    }

    public record Limits(int maxAttempts, Duration lease, Duration baseBackoff, Duration maxBackoff) {
        public Limits {
            Objects.requireNonNull(lease);
            Objects.requireNonNull(baseBackoff);
            Objects.requireNonNull(maxBackoff);
            if (maxAttempts < 1 || maxAttempts > 100 || lease.toMillis() < 1
                    || lease.compareTo(Duration.ofMinutes(5)) > 0 || baseBackoff.toMillis() < 1
                    || maxBackoff.compareTo(baseBackoff) < 0 || maxBackoff.compareTo(Duration.ofHours(1)) > 0)
                throw new IllegalArgumentException("Invalid dispatch ownership limits");
        }
    }

    public record Intent(String organizationId, String executionId, long wakeGeneration) {
        public Intent {
            validateId(organizationId);
            validateId(executionId);
            if (wakeGeneration < 0) throw new IllegalArgumentException("Invalid generation");
        }
    }
    public record Lease(Intent intent, String owner, long fence, long attempt, Instant expiresAt) {
        public Lease {
            Objects.requireNonNull(intent);
            validateId(owner);
            Objects.requireNonNull(expiresAt);
            if (fence < 1 || attempt < 1) throw new IllegalArgumentException("Invalid lease");
        }
    }
    public enum ConfirmEvidence { POSITIVE_ROUTED }
    public enum FailureReason { BROKER_UNAVAILABLE, NACK, UNROUTABLE, AMBIGUOUS_CONFIRM }
    /** A write may have succeeded; caller must not publish/re-publish based on this exception. */
    public static final class StoreUnavailable extends RuntimeException {
        StoreUnavailable() { super("Dispatch ownership unavailable"); }
    }

    /** Initial-generation due intent only; no global scan or upsert. Later-generation wake protocol is gated. */
    public Optional<Lease> claim(Intent intent, String owner) {
        Objects.requireNonNull(intent);
        validateId(owner);
        if (!supportsGeneration(intent)) return Optional.empty();
        Instant now = now();
        Instant expiry = now.plus(limits.lease());
        try {
            Document row = rows.findOneAndUpdate(and(identity(intent), available(now),
                            validCounters(), lt("attempts", (long) limits.maxAttempts()),
                            lt("publisherFence", Long.MAX_VALUE)),
                    combine(set("status", "LEASED"), set("publisherOwner", owner),
                            set("leaseUntil", Date.from(expiry)), inc("attempts", 1L), inc("publisherFence", 1L)),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (row == null) return Optional.empty();
            return Optional.of(new Lease(intent, owner, row.getLong("publisherFence"),
                    row.getLong("attempts"), row.getDate("leaseUntil").toInstant()));
        } catch (MongoException error) {
            // No owner token is returned on ambiguous driver response.
            throw new StoreUnavailable();
        }
    }

    /** Majority-read preflight, not an exclusive reservation against subsequent expiry. */
    public boolean holdsLease(Lease lease) {
        if (!supportsGeneration(Objects.requireNonNull(lease).intent())) return false;
        try {
            return rows.find(active(lease, now())).projection(new Document("_id", 1)).first() != null;
        } catch (MongoException error) {
            throw new StoreUnavailable();
        }
    }

    /** Caller must have independently established a correlated positive confirm AND no mandatory return. */
    public boolean markSent(Lease lease, ConfirmEvidence evidence) {
        Objects.requireNonNull(evidence);
        if (!supportsGeneration(Objects.requireNonNull(lease).intent())) return false;
        Instant now = now();
        return update(active(lease, now), combine(set("status", "SENT"), set("sentAt", Date.from(now)),
                unset("publisherOwner"), unset("leaseUntil"), unset("lastReason")));
    }

    /** After a failed/ambiguous delivery, retain durable intent and never pretend it was routed. */
    public boolean recordFailure(Lease lease, FailureReason reason) {
        Objects.requireNonNull(reason);
        if (!supportsGeneration(Objects.requireNonNull(lease).intent())) return false;
        Instant now = now();
        boolean exhausted = lease.attempt() >= limits.maxAttempts() || lease.fence() == Long.MAX_VALUE;
        if (exhausted) {
            return update(active(lease, now), combine(set("status", "QUARANTINED"),
                    set("lastReason", reason.name()), set("quarantinedAt", Date.from(now)),
                    unset("publisherOwner"), unset("leaseUntil")));
        }
        Instant next = now.plusMillis(backoffMillis(lease.attempt()));
        return update(active(lease, now), combine(set("status", "PENDING"), set("dueAt", Date.from(next)),
                set("lastReason", reason.name()), unset("publisherOwner"), unset("leaseUntil")));
    }

    /**
     * Explicit repair sweep for a due/expired exhausted record (e.g. publisher dies on last attempt).
     * No reset, deletion, or root transition. Does not quarantine a still-active lease.
     */
    public boolean quarantineExhausted(Intent intent) {
        if (!supportsGeneration(intent)) return false;
        Instant now = now();
        return update(and(identity(intent), available(now), validCounters(),
                        or(gte("attempts", (long) limits.maxAttempts()), eq("publisherFence", Long.MAX_VALUE))),
                combine(set("status", "QUARANTINED"), set("lastReason", "OWNERSHIP_BUDGET_EXHAUSTED"),
                        set("quarantinedAt", Date.from(now)), unset("publisherOwner"), unset("leaseUntil")));
    }

    /** Fixture helper only; production readiness must verify exact indexes and topology. */
    void createClaimIndexesForFixture() {
        rows.createIndex(ascending("organizationId", "status", "dueAt", "_id"));
        rows.createIndex(ascending("organizationId", "status", "leaseUntil", "_id"));
    }

    private static boolean supportsGeneration(Intent intent) {
        // A persisted row is not a wake authorization. Only generation zero has a
        // validated creation, claim, checkpoint and terminal protocol in this slice.
        return Objects.requireNonNull(intent).wakeGeneration() == 0;
    }

    private Bson identity(Intent intent) {
        Objects.requireNonNull(intent);
        return and(eq("_id", intent.executionId() + ":" + intent.wakeGeneration()),
                scalar("organizationId", BsonType.STRING), eq("organizationId", intent.organizationId()),
                scalar("executionId", BsonType.STRING), eq("executionId", intent.executionId()),
                scalar("status", BsonType.STRING),
                scalar("schemaVersion", BsonType.INT32), eq("schemaVersion", VERSION),
                scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", intent.wakeGeneration()));
    }
    private static Bson scalar(String field, BsonType type) {
        return and(type(field, type), not(type(field, BsonType.ARRAY)));
    }
    private Bson validCounters() {
        return and(scalar("publisherFence", BsonType.INT64), gte("publisherFence", 0L),
                scalar("attempts", BsonType.INT64), gte("attempts", 0L));
    }
    private Bson available(Instant now) {
        Date time = Date.from(now);
        return and(scalar("dueAt", BsonType.DATE_TIME), lte("dueAt", time),
                or(and(eq("status", "PENDING"), exists("publisherOwner", false), exists("leaseUntil", false)),
                        and(eq("status", "LEASED"), scalar("publisherOwner", BsonType.STRING), scalar("leaseUntil", BsonType.DATE_TIME),
                                lte("leaseUntil", time))));
    }
    private Bson active(Lease lease, Instant now) {
        Objects.requireNonNull(lease);
        return and(identity(lease.intent()), validCounters(), eq("status", "LEASED"),
                scalar("publisherOwner", BsonType.STRING), eq("publisherOwner", lease.owner()), eq("publisherFence", lease.fence()),
                eq("attempts", lease.attempt()), scalar("leaseUntil", BsonType.DATE_TIME), eq("leaseUntil", Date.from(lease.expiresAt())),
                gt("leaseUntil", Date.from(now)));
    }
    private boolean update(Bson filter, Bson change) {
        try {
            return rows.updateOne(filter, change).getModifiedCount() == 1;
        } catch (MongoException error) {
            throw new StoreUnavailable();
        }
    }
    private long backoffMillis(long attempt) {
        long cap = limits.maxBackoff().toMillis();
        long delay = limits.baseBackoff().toMillis();
        for (long i = 1; i < attempt && delay < cap; i++) delay = Math.min(cap, delay * 2);
        // Jitter within [ceil(delay/2), delay], bounded by maxBackoff.
        return ThreadLocalRandom.current().nextLong((delay + 1) / 2, delay + 1);
    }
    private Instant now() {
        // BSON dates have millisecond precision. A trusted non-regressing clock is required.
        return Instant.ofEpochMilli(clock.millis());
    }
    private static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid opaque identity");
    }
}
