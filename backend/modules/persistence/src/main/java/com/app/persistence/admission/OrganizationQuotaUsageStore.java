package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.Collation;
import org.bson.Document;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.ManualAdmissionStore.GUARDS;
import static com.app.persistence.admission.ManualAdmissionStore.USAGE;
import static com.app.persistence.admission.ManualAdmissionStore.JOURNAL;
import static com.app.persistence.admission.ManualAdmissionStore.DELIVERY;
import static com.mongodb.client.model.Updates.inc;
import static com.app.persistence.admission.UsageBucketIdentity.Metric.DAILY;
import static com.app.persistence.admission.UsageBucketIdentity.Metric.MONTHLY;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Dormant read-only usage projection. No route, policy or membership adapter, migration
 * or access audit; authorization and accounting metadata refer to one primary snapshot.
 */
public final class OrganizationQuotaUsageStore {
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final int MAX_INDEXES = 64;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Authorization authorization;
    private final AdmissionHmac hmac;
    private final long queryTimeoutMs;

    public OrganizationQuotaUsageStore(MongoClient client, String database, Clock trustedClock,
                                        AdmissionTransactionRunner.Limits limits, byte[] stableAdmissionKey,
                                        Authorization authorization) {
        db = Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY);
        runner = new AdmissionTransactionRunner(client, trustedClock, limits);
        this.authorization = Objects.requireNonNull(authorization);
        hmac = new AdmissionHmac(stableAdmissionKey);
        queryTimeoutMs = limits.retryBudget().toMillis();
    }

    /** Internal verified context, never a deserialized client DTO. */
    public record Query(String organizationId, String actorRef) {
        public Query {
            requireOpaqueId(organizationId);
            requireOpaqueId(actorRef);
        }
        @Override public String toString() { return "QuotaUsageQuery[redacted]"; }
    }

    @FunctionalInterface
    public interface Authorization {
        /** Verify distinct quota-view permission in the given primary snapshot, reads only. */
        boolean canView(ClientSession session, String organizationId, String actorRef);
    }

    public enum Decision { AVAILABLE, DENIED, UNAVAILABLE }
    public record Outcome(Decision decision, UsageProjection usage) {}
    public record UsageProjection(long revision, String zone, Instant evaluatedAtUtc,
                                  PoolUsage production, PoolUsage test) {}
    public record PoolUsage(WindowUsage daily, WindowUsage monthly) {}
    /** Reset is next exclusive UTC boundary; remaining is never negative after tightening. */
    public record WindowUsage(long cap, long accepted, long remaining, Instant windowStartUtc, Instant nextResetUtc) {}

    public Outcome read(Query query) {
        Objects.requireNonNull(query);
        try {
            // DDL inspection is outside snapshot transactions. Production would require
            // verified bootstrap/readiness and prohibit concurrent DDL, not per-read scans.
            if (!usageIndexReady()) return outcome(Decision.UNAVAILABLE);
            var result = runner.run((session, now) -> project(session, query, now));
            if (!(result instanceof AdmissionTransactionRunner.Committed<Outcome> committed))
                return outcome(Decision.UNAVAILABLE);
            if (!usageIndexReady()) return outcome(Decision.UNAVAILABLE);
            return committed.value();
        } catch (RuntimeException unavailable) {
            return outcome(Decision.UNAVAILABLE);
        }
    }

    /**
     * Dormant disclosure gate. The trusted caller chooses a fresh server-generated operation
     * UUID per disclosure. An already committed operation cannot disclose again; caller must
     * reauthorize a new operation. Never persist or return a historical projection on replay.
     * All grant/revocation writers must modify this exact guard in their source transaction.
     */
    public Outcome readAudited(Query query, UUID operation) {
        Objects.requireNonNull(query);
        Objects.requireNonNull(operation);
        try {
            if (!usageIndexReady()) return outcome(Decision.UNAVAILABLE);
            var result = runner.run((session, now) -> auditedProject(session, query, operation, now));
            if (!(result instanceof AdmissionTransactionRunner.Committed<Outcome> committed)
                    || !usageIndexReady()) return outcome(Decision.UNAVAILABLE);
            return committed.value();
        } catch (RuntimeException unavailable) {
            return outcome(Decision.UNAVAILABLE);
        }
    }

    private Outcome auditedProject(ClientSession session, Query query, UUID operation, Instant now) {
        Outcome projected = project(session, query, now);
        if (projected.decision() != Decision.AVAILABLE) return projected;
        String org = query.organizationId();
        String actor = query.actorRef();
        String event = hmac.digest("quota-read-v1", org, actor, operation.toString());
        if (db.getCollection(JOURNAL).find(session, eq("_id", event)).projection(include("_id")).first() != null)
            return outcome(Decision.UNAVAILABLE);

        // Explicit migrated readiness, not an upsert. Dedicated sequence serializes
        // disclosure with policy/admission updates and coordinated scope revocations.
        var guards = db.getCollection(GUARDS);
        var guard = guards.find(session, eq("_id", org)).first();
        if (guard == null || !(guard.get("quotaReadSequence") instanceof Long sequence)
                || sequence < 0 || sequence == Long.MAX_VALUE) return outcome(Decision.UNAVAILABLE);
        long revision = projected.usage().revision();
        if (guards.updateOne(session, and(eq("_id", org), eq("state", "ACTIVE"),
                        eq("revision", revision), eq("quotaReadSequence", sequence),
                        exists("stagedTransition", false), exists("pendingEntitlement", false)),
                inc("quotaReadSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Quota disclosure guard changed");
        Date time = Date.from(now);
        db.getCollection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", "quota-read:" + event)
                .append("operationId", event).append("correlationId", event).append("domain", "POLICY")
                .append("action", "QUOTA_USAGE_ACCESS_AUTHORIZED").append("source", "ADMIN").append("producer", "quota-usage")
                .append("actorKind", "USER").append("actorRef", actor)
                .append("resourceType", "ORGANIZATION_QUOTA_USAGE").append("resourceId", org)
                .append("outcome", "ACCEPTED").append("policyVersion", revision)
                .append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION")
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
        return projected;
    }

    private Outcome project(ClientSession session, Query query, Instant now) {
        String org = query.organizationId();
        if (!authorization.canView(session, org, query.actorRef())) return outcome(Decision.DENIED);
        Document guard = db.getCollection(GUARDS).find(session, eq("_id", org))
                .projection(include("_id","organizationId","state","revision","zone","daily","monthly",
                        "testDaily","testMonthly","admissionSequence","stagedTransition","pendingEntitlement"))
                .collation(BINARY).hintString("_id_").maxTime(queryTimeoutMs, TimeUnit.MILLISECONDS).first();
        var policy = OrganizationQuotaPolicyStore.effectivePolicy(guard, org);
        if (policy == null) return outcome(Decision.UNAVAILABLE);
        var windows = CalendarQuotaWindows.at(policy, now);
        var production = pool(session,org,policy,windows,ExecutionQuotaPolicy.Pool.PRODUCTION);
        var test = pool(session,org,policy,windows,ExecutionQuotaPolicy.Pool.TEST);
        return new Outcome(Decision.AVAILABLE,new UsageProjection(policy.revision(), policy.zone().getId(),now,production,test));
    }

    private PoolUsage pool(ClientSession session, String org, ExecutionQuotaPolicy policy,
                           CalendarQuotaWindows windows, ExecutionQuotaPolicy.Pool pool) {
        var caps = policy.limitsFor(pool);
        return new PoolUsage(
                window(session,org,policy.zone().getId(),pool,DAILY,windows.daily(),caps.daily()),
                window(session,org,policy.zone().getId(),pool,MONTHLY,windows.monthly(),caps.monthly()));
    }

    private WindowUsage window(ClientSession session, String org, String zone, ExecutionQuotaPolicy.Pool pool,
                               UsageBucketIdentity.Metric metric, CalendarQuotaWindows.Window window, long cap) {
        var identity = UsageBucketIdentity.document(hmac,org,pool,zone,metric,window);
        // One bounded lookup for both candidate keys. This catches a wrong HMAC key/identity
        // even when the natural key is sound, and an expected digest row with corrupt fields.
        // The OR branches are exact _id and full compound index points; never scan by tenant/time.
        var candidates = db.getCollection(USAGE).find(session,or(eq("_id",identity.getString("_id")),
                        UsageBucketIdentity.naturalKey(identity)))
                .projection(include("_id","scopeType","scopeId","pool","metric","zone","windowStartUtc","windowEndUtc","count"))
                .collation(BINARY).limit(2).maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (candidates.size() > 1) throw new IllegalStateException("Ambiguous quota bucket");
        long accepted = candidates.isEmpty() ? 0 : UsageBucketIdentity.verifiedCount(identity,candidates.getFirst());
        return new WindowUsage(cap,accepted,cap > accepted ? cap - accepted : 0,
                window.startInclusive(),window.endExclusive());
    }

    private boolean usageIndexReady() {
        var expected = UsageBucketIdentity.indexKeys();
        int seen = 0;
        int validNatural = 0;
        int validId = 0;
        try (MongoCursor<Document> indexes = db.getCollection(USAGE).listIndexes()
                .maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS).iterator()) {
            while (indexes.hasNext()) {
                if (++seen > MAX_INDEXES) return false;
                Document index = indexes.next();
                if (!(index.get("key") instanceof Document keys)) continue;
                if (!plainBinary(index)) continue;
                if ("_id_".equals(index.get("name")) && keys.equals(new Document("_id",1))) validId++;
                if (Boolean.TRUE.equals(index.get("unique"))
                        && new ArrayList<>(expected.entrySet()).equals(new ArrayList<>(keys.entrySet()))) validNatural++;
            }
        }
        return validNatural == 1 && validId == 1;
    }

    private static boolean plainBinary(Document index) {
        return !index.containsKey("partialFilterExpression") && !index.containsKey("expireAfterSeconds")
                && !Boolean.TRUE.equals(index.get("sparse")) && !Boolean.TRUE.equals(index.get("hidden"))
                && (!index.containsKey("collation") || (index.get("collation") instanceof Document c
                && "simple".equals(c.get("locale"))));
    }

    private static Outcome outcome(Decision decision) { return new Outcome(decision,null); }

    private static void requireOpaqueId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid opaque identity");
    }
}
