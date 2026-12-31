package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.Objects;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant transaction-only accounting for a prepared, linked root and admission.
 * No authority resolution, schema provisioning, route, or independent commit.
 */
final class AcceptedRootQuotaAccounting {
    static final String GUARDS = "execution_policy_guards";
    static final String USAGE = "execution_usage_buckets";
    static final String ADMISSIONS = "execution_admissions";
    static final String ROOTS = CollectionNames.WORKFLOW_EXECUTIONS;
    private final MongoDatabase db;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;

    AcceptedRootQuotaAccounting(MongoClient client, String database, byte[] stableKey) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        fence = new ScopedSourceWriteFence(client, database);
        hmac = new AdmissionHmac(stableKey);
    }

    enum Decision { CHARGED, ALREADY_CHARGED }
    enum Reason { UNAVAILABLE, DAILY_LIMIT, MONTHLY_LIMIT }
    static final class Rejected extends RuntimeException {
        private final Reason reason;
        Rejected(Reason reason) { super("Root quota accounting rejected"); this.reason = reason; }
        Reason reason() { return reason; }
    }

    /**
     * Trusted caller must already resolve and authorize source/actor/tenant/pin, and
     * insert PREPARED admission+QUEUED root in this SAME transaction, or reauthorize
     * their existing CHARGED replay. Caller must write canonical audit and dispatch
     * before commit. Never catch failures and continue a transaction.
     */
    Decision charge(ClientSession session, ObjectId verifiedActor, String org, String admissionId,
                    String rootId, Pool pool, Instant evaluatedAt) {
        try {
            return execute(session, verifiedActor, org, admissionId, rootId, pool, evaluatedAt);
        } catch (RuntimeException failure) {
            try { if (session != null && session.hasActiveTransaction()) session.abortTransaction(); }
            catch (RuntimeException ignored) { /* caller discards session */ }
            throw failure;
        }
    }

    private Decision execute(ClientSession session, ObjectId actor, String org, String admissionId,
                             String rootId, Pool pool, Instant now) {
        require(session != null && session.hasActiveTransaction());
        var tx = session.getTransactionOptions();
        require(ReadPreference.primary().equals(tx.getReadPreference())
                && ReadConcern.SNAPSHOT.equals(tx.getReadConcern())
                && WriteConcern.MAJORITY.withJournal(true).equals(tx.getWriteConcern()));
        require(actor != null && org != null && org.matches("[A-Za-z0-9_-]{1,128}")
                && admissionId != null && admissionId.matches("[0-9a-f]{64}")
                && rootId != null && rootId.matches("[A-Za-z0-9_-]{1,128}") && pool != null && now != null);

        Document guard = db.getCollection(GUARDS).find(session, eq("_id", org)).first();
        require(guard != null && org.equals(guard.get("_id")) && org.equals(guard.get("organizationId"))
                && "ACTIVE".equals(guard.get("state")) && Integer.valueOf(1).equals(guard.get("quotaAccountingProtocol"))
                && Boolean.TRUE.equals(guard.get("continuityReady"))
                && !guard.containsKey("stagedTransition") && !guard.containsKey("pendingEntitlement"));
        long revision = positive(guard, "revision");
        long sequence = nonnegative(guard, "admissionSequence");
        require(revision < Long.MAX_VALUE && sequence < Long.MAX_VALUE);
        var policy = new ExecutionQuotaPolicy(revision, ZoneId.of(string(guard, "zone")),
                new ExecutionQuotaPolicy.Limits(nonnegative(guard, "daily"), nonnegative(guard, "monthly")),
                new ExecutionQuotaPolicy.Limits(nonnegative(guard, "testDaily"), nonnegative(guard, "testMonthly")));

        Document admission = db.getCollection(ADMISSIONS).find(session, eq("_id", admissionId)).first();
        Document root = db.getCollection(ROOTS).find(session, eq("_id", rootId)).first();
        require(admission != null && root != null && admissionId.equals(admission.get("_id"))
                && rootId.equals(admission.get("rootExecutionId")) && rootId.equals(root.get("_id"))
                && admissionId.equals(root.get("admissionId")) && org.equals(admission.get("organizationId"))
                && org.equals(root.get("organizationId")) && actor.toHexString().equals(admission.get("actorRef"))
                && actor.toHexString().equals(root.get("createdBy"))
                && pool.name().equals(admission.get("pool")) && pool.name().equals(root.get("pool"))
                && Integer.valueOf(1).equals(admission.get("quotaAccountingProtocol"))
                && string(admission, "workflowId").equals(root.get("workflowId"))
                && string(admission, "workflowDefinitionId").equals(root.get("workflowDefinitionId"))
                && admission.get("workflowVersion") instanceof Integer version && version > 0
                && Integer.valueOf(version).equals(root.get("workflowVersion")));
        if ("CHARGED".equals(admission.get("quotaState"))) {
            require(admission.get("dailyBucketId") instanceof String daily && daily.matches("[0-9a-f]{64}")
                    && admission.get("monthlyBucketId") instanceof String monthly && monthly.matches("[0-9a-f]{64}")
                    && !daily.equals(monthly) && positive(admission, "policyRevision") <= revision
                    && admission.get("quotaChargedAt") instanceof Date);
            fence.fenceAdmission(session, actor, org);
            return Decision.ALREADY_CHARGED;
        }
        require("PREPARED".equals(admission.get("quotaState")) && "QUEUED".equals(root.get("status"))
                && !admission.containsKey("dailyBucketId") && !admission.containsKey("monthlyBucketId")
                && !admission.containsKey("policyRevision") && !admission.containsKey("quotaChargedAt"));
        var windows = CalendarQuotaWindows.at(policy, now);
        Document daily = UsageBucketIdentity.document(hmac, org, pool, policy.zone().getId(),
                UsageBucketIdentity.Metric.DAILY, windows.daily());
        Document monthly = UsageBucketIdentity.document(hmac, org, pool, policy.zone().getId(),
                UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
        long dailyCount = count(session, daily);
        long monthlyCount = count(session, monthly);
        require(dailyCount <= monthlyCount);
        if (dailyCount >= policy.limitsFor(pool).daily()) throw new Rejected(Reason.DAILY_LIMIT);
        if (monthlyCount >= policy.limitsFor(pool).monthly()) throw new Rejected(Reason.MONTHLY_LIMIT);
        fence.fenceAdmission(session, actor, org);
        require(db.getCollection(GUARDS).updateOne(session,
                and(eq("_id", org), eq("state", "ACTIVE"), eq("quotaAccountingProtocol", 1),
                        eq("continuityReady", true), eq("revision", revision), eq("admissionSequence", sequence),
                        exists("stagedTransition", false), exists("pendingEntitlement", false)),
                inc("admissionSequence", 1L)).getModifiedCount() == 1);
        increment(session, daily, dailyCount);
        increment(session, monthly, monthlyCount);
        require(db.getCollection(ADMISSIONS).updateOne(session,
                and(eq("_id", admissionId), eq("organizationId", org), eq("rootExecutionId", rootId),
                        eq("quotaAccountingProtocol", 1), eq("quotaState", "PREPARED")),
                combine(set("quotaState", "CHARGED"), set("dailyBucketId", daily.getString("_id")),
                        set("monthlyBucketId", monthly.getString("_id")), set("policyRevision", revision),
                        set("quotaChargedAt", Date.from(now)))).getModifiedCount() == 1);
        return Decision.CHARGED;
    }

    private long count(ClientSession session, Document bucket) {
        Document row = db.getCollection(USAGE).find(session, eq("_id", bucket.get("_id"))).first();
        require(row != null); // no zero inference, upsert or rollover provisioning
        return UsageBucketIdentity.verifiedCount(bucket, row);
    }
    private void increment(ClientSession session, Document bucket, long observed) {
        require(db.getCollection(USAGE).updateOne(session,
                and(eq("_id", bucket.get("_id")), eq("count", observed)),
                inc("count", 1L)).getModifiedCount() == 1);
    }
    private static String string(Document doc, String key) {
        if (!(doc.get(key) instanceof String value) || value.isBlank()) throw new Rejected(Reason.UNAVAILABLE);
        return value;
    }
    private static long nonnegative(Document doc, String key) {
        if (!(doc.get(key) instanceof Long value) || value < 0) throw new Rejected(Reason.UNAVAILABLE);
        return value;
    }
    private static long positive(Document doc, String key) {
        long value = nonnegative(doc, key);
        require(value > 0);
        return value;
    }
    private static void require(boolean condition) {
        if (!condition) throw new Rejected(Reason.UNAVAILABLE);
    }
}
