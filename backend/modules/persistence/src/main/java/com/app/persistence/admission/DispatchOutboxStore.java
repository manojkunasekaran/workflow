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

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant initial generation point-CAS publisher. Never registers a bean, scans,
 * provisions schema, creates intents, writes roots or authorizes a tenant.
 * Only trusted internal composition with verified topology/clock/DDL is valid.
 */
final class DispatchOutboxStore {
    static final String MARKER = "dispatch-publisher-preparation-v1";
    private final MongoCollection<Document> rows;
    private final MongoCollection<Document> preparation;
    private final Clock clock;
    private final Duration leaseLength;
    private final int maxAttempts;
    private final AdmissionHmac managedHmac;

    DispatchOutboxStore(MongoDatabase database, Clock clock, Duration leaseLength, int maxAttempts) {
        this(null,database,clock,leaseLength,maxAttempts);
    }

    DispatchOutboxStore(AdmissionHmac managedHmac, MongoDatabase database, Clock clock, Duration leaseLength, int maxAttempts) {
        if(managedHmac!=null && !managedHmac.usesManagedProvider())
            throw new IllegalArgumentException("Managed admission HMAC required");
        this.managedHmac=managedHmac;
        var db = Objects.requireNonNull(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        rows = db.getCollection(AcceptedRootPublication.DISPATCH);
        preparation = db.getCollection(AcceptedRootPublication.SCHEMA);
        this.clock = Objects.requireNonNull(clock);
        this.leaseLength = Objects.requireNonNull(leaseLength);
        if (leaseLength.compareTo(Duration.ofSeconds(2)) < 0 || leaseLength.compareTo(Duration.ofMinutes(5)) > 0
                || maxAttempts < 1 || maxAttempts > 16) throw new IllegalArgumentException("Invalid dispatch limits");
        this.maxAttempts = maxAttempts;
    }

    record Intent(String organizationId, String executionId, long generation) {
        Intent {
            opaque(organizationId);
            if (executionId == null || !executionId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                    || generation != 0L) throw new IllegalArgumentException("Invalid initial dispatch identity");
        }
    }
    record Lease(Intent intent, String owner, long fence, long attempt, Instant expiresAt) {
        Lease {
            Objects.requireNonNull(intent);
            opaque(owner);
            Objects.requireNonNull(expiresAt);
            if (fence < 1 || attempt < 1) throw new IllegalArgumentException("Invalid dispatch lease");
        }
    }
    enum Failure { AMBIGUOUS_CONFIRM, NACK, UNROUTABLE, BROKER_UNAVAILABLE }
    static final class Unavailable extends RuntimeException {
        Unavailable() { super("Dispatch preparation unavailable"); }
    }

    // Exact test/deployment preparation contract, not READY and never auto-inserted.
    static Document preparationMarker() {
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA")
                .append("schemaVersion",1).append("outbox",AcceptedRootPublication.DISPATCH);
    }

    Optional<Lease> claim(Intent intent, String owner) {
        Objects.requireNonNull(intent);
        opaque(owner);
        Instant now = now();
        Instant expiry = now.plus(leaseLength);
        requirePreparation();
        try {
            Document row = rows.findOneAndUpdate(and(identity(intent), claimable(now),
                            validCounters(), lt("attempts",(long)maxAttempts), lt("publisherFence",Long.MAX_VALUE)),
                    combine(set("status","CLAIMED"),set("publisherOwner",owner),set("leaseUntil",Date.from(expiry)),
                            inc("attempts",1L),inc("publisherFence",1L)),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (row == null) return Optional.empty();
            return Optional.of(new Lease(intent,owner,row.getLong("publisherFence"),row.getLong("attempts"),
                    row.getDate("leaseUntil").toInstant()));
        } catch (MongoException failure) {
            // No lease returned on ambiguous write. Do not publish.
            throw new Unavailable();
        }
    }

    // Durably distinguish a prepared lease from an attempted send. No broker call may
    // happen before confirmed CAS, and PUBLISHING is never automatically reclaimed.
    boolean beginPublish(Lease lease) {
        return update(active(lease,"CLAIMED",now()),set("status","PUBLISHING"));
    }
    boolean markRouted(Lease lease) {
        Instant now = now();
        return update(active(lease,"PUBLISHING",now),combine(set("status","SENT"),set("sentAt",Date.from(now)),
                unset("publisherOwner"),unset("leaseUntil")));
    }
    boolean recordFailure(Lease lease, Failure failure) {
        Objects.requireNonNull(failure);
        Instant now = now();
        String status = switch(failure) {
            case AMBIGUOUS_CONFIRM, NACK -> "RECONCILIATION_REQUIRED";
            case UNROUTABLE, BROKER_UNAVAILABLE -> "BLOCKED";
        };
        return update(active(lease,"PUBLISHING",now),combine(set("status",status),set("lastReason",failure.name()),
                set("blockedAt",Date.from(now)),unset("publisherOwner"),unset("leaseUntil")));
    }

    // An active publisher may have sent a message even if its process disappeared.
    // Freeze, retaining the fence/attempt and identity; never reset or create a root.
    boolean freezeExpiredPublishing(Intent intent) {
        Instant now = now();
        return update(and(identity(intent),validCounters(),eq("status","PUBLISHING"),
                        scalar("publisherOwner",BsonType.STRING),scalar("leaseUntil",BsonType.DATE_TIME),
                        lte("leaseUntil",Date.from(now))),
                combine(set("status","RECONCILIATION_REQUIRED"),set("lastReason","PUBLISHER_LEASE_EXPIRED"),
                        set("blockedAt",Date.from(now)),unset("publisherOwner"),unset("leaseUntil")));
    }

    boolean freezeExhaustedClaim(Intent intent) {
        Instant now = now();
        return update(and(identity(intent),claimable(now),validCounters(),
                        or(gte("attempts",(long)maxAttempts),eq("publisherFence",Long.MAX_VALUE))),
                combine(set("status","BLOCKED"),set("lastReason","PUBLISHER_CLAIM_BUDGET_EXHAUSTED"),
                        set("blockedAt",Date.from(now)),unset("publisherOwner"),unset("leaseUntil")));
    }

    private void requirePreparation() {
        try {
            if (!AcceptedRootPublication.preparationMarker().equals(preparation.find(eq("_id",AcceptedRootPublication.MARKER)).first())
                    || !preparationMarker().equals(preparation.find(eq("_id",MARKER)).first())
                    || !ManagedAdmissionHmacPreparation.matchesRequired(preparation,managedHmac)) throw new Unavailable();
        } catch (MongoException failure) { throw new Unavailable(); }
    }
    private boolean update(Bson filter,Bson change) {
        requirePreparation();
        try { return rows.updateOne(filter,change).getModifiedCount()==1L; }
        catch (MongoException failure) { throw new Unavailable(); }
    }
    private static Bson identity(Intent intent) {
        Objects.requireNonNull(intent);
        return and(eq("_id",intent.executionId()+":"+intent.generation()),
                scalar("organizationId",BsonType.STRING),eq("organizationId",intent.organizationId()),
                scalar("executionId",BsonType.STRING),eq("executionId",intent.executionId()),
                scalar("schemaVersion",BsonType.INT32),eq("schemaVersion",1),
                scalar("wakeGeneration",BsonType.INT64),eq("wakeGeneration",intent.generation()),
                scalar("status",BsonType.STRING));
    }
    private static Bson scalar(String field,BsonType type) {
        return and(type(field,type),not(type(field,BsonType.ARRAY)));
    }
    private static Bson validCounters() {
        return and(scalar("attempts",BsonType.INT64),gte("attempts",0L),
                scalar("publisherFence",BsonType.INT64),gte("publisherFence",0L));
    }
    private static Bson claimable(Instant now) {
        return and(scalar("dueAt",BsonType.DATE_TIME),lte("dueAt",Date.from(now)),
                or(and(eq("status","PENDING"),exists("publisherOwner",false),exists("leaseUntil",false)),
                        and(eq("status","CLAIMED"),scalar("publisherOwner",BsonType.STRING),
                                scalar("leaseUntil",BsonType.DATE_TIME),lte("leaseUntil",Date.from(now)))));
    }
    private static Bson active(Lease lease,String status,Instant now) {
        Objects.requireNonNull(lease);
        return and(identity(lease.intent()),validCounters(),eq("status",status),
                scalar("publisherOwner",BsonType.STRING),eq("publisherOwner",lease.owner()),
                eq("publisherFence",lease.fence()),eq("attempts",lease.attempt()),
                scalar("leaseUntil",BsonType.DATE_TIME),eq("leaseUntil",Date.from(lease.expiresAt())),
                gt("leaseUntil",Date.from(now)));
    }
    private Instant now() { return Instant.ofEpochMilli(clock.millis()); }
    private static void opaque(String value) {
        if (value==null || !value.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid dispatch identity");
    }
}
