package com.app.persistence.admission;

import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Limits;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * The single active calendar policy decoder used by admission, usage disclosure
 * and tenant-admin policy updates. Historical rows lacking explicit operator
 * entitlement or read sequence are unavailable; never infer unlimited or zero.
 */
record ActiveQuotaGuard(String organization, ExecutionQuotaPolicy policy, long entitlementRevision,
                        Limits productionEntitlement, Limits testEntitlement,
                        long admissionSequence, long quotaReadSequence) {

    private static final Collation BINARY = Collation.builder().locale("simple").build();

    /** Exact bounded metadata projection; never materialize arbitrary attached guard payloads. */
    static ActiveQuotaGuard find(MongoCollection<Document> rows, ClientSession session, String org) {
        Document row = rows.find(session, and(eq("_id", org), exists("stagedTransition", false),
                        exists("pendingEntitlement", false)))
                .collation(BINARY).hintString("_id_")
                .projection(include("_id", "organizationId", "state", "quotaAccountingProtocol", "continuityReady",
                        "revision", "admissionSequence", "quotaReadSequence", "zone", "daily", "monthly",
                        "testDaily", "testMonthly", "entitlementRevision", "entitlementDaily", "entitlementMonthly",
                        "entitlementTestDaily", "entitlementTestMonthly"))
                .maxTime(5, TimeUnit.SECONDS).first();
        return read(org, row);
    }

    static ActiveQuotaGuard read(String org, Document row) {
        require(org != null && org.matches("[A-Za-z0-9_-]{1,128}") && row != null
                && org.equals(row.get("_id")) && org.equals(row.get("organizationId"))
                && "ACTIVE".equals(row.get("state")) && Integer.valueOf(1).equals(row.get("quotaAccountingProtocol"))
                && Boolean.TRUE.equals(row.get("continuityReady")) && !row.containsKey("stagedTransition")
                && !row.containsKey("pendingEntitlement"));
        try {
            long revision = positive(row, "revision");
            long admission = nonnegative(row, "admissionSequence");
            long read = nonnegative(row, "quotaReadSequence");
            require(revision < Long.MAX_VALUE && admission < Long.MAX_VALUE && read < Long.MAX_VALUE);
            long grant = positive(row, "entitlementRevision");
            require(row.get("zone") instanceof String);
            var policy = new ExecutionQuotaPolicy(revision, ZoneId.of(row.getString("zone")),
                    new Limits(nonnegative(row, "daily"), nonnegative(row, "monthly")),
                    new Limits(nonnegative(row, "testDaily"), nonnegative(row, "testMonthly")));
            var guard = new ActiveQuotaGuard(org, policy, grant,
                    new Limits(nonnegative(row, "entitlementDaily"), nonnegative(row, "entitlementMonthly")),
                    new Limits(nonnegative(row, "entitlementTestDaily"), nonnegative(row, "entitlementTestMonthly")),
                    admission, read);
            require(guard.permits(policy.production(), policy.test()));
            return guard;
        } catch (RuntimeException malformed) {
            // Never include the raw BSON row, invalid zone, or driver details.
            throw unavailable();
        }
    }

    boolean permits(Limits production, Limits test) {
        return production != null && test != null
                && production.daily() <= productionEntitlement.daily()
                && production.monthly() <= productionEntitlement.monthly()
                && test.daily() <= testEntitlement.daily()
                && test.monthly() <= testEntitlement.monthly();
    }

    /**
     * Exact observed scalar guard in a caller-owned snapshot transaction. All
     * quota writers share this predicate and guard document; no upsert, inferred
     * entitlement, or modification of native-worker concurrency fields.
     */
    Bson match() {
        return and(eq("_id", organization), eq("organizationId", organization),
                eq("state", "ACTIVE"), eq("quotaAccountingProtocol", 1), eq("continuityReady", true),
                eq("revision", policy.revision()), eq("admissionSequence", admissionSequence),
                eq("quotaReadSequence", quotaReadSequence), eq("zone", policy.zone().getId()),
                eq("daily", policy.production().daily()), eq("monthly", policy.production().monthly()),
                eq("testDaily", policy.test().daily()), eq("testMonthly", policy.test().monthly()),
                eq("entitlementRevision", entitlementRevision),
                eq("entitlementDaily", productionEntitlement.daily()),
                eq("entitlementMonthly", productionEntitlement.monthly()),
                eq("entitlementTestDaily", testEntitlement.daily()),
                eq("entitlementTestMonthly", testEntitlement.monthly()),
                exists("stagedTransition", false), exists("pendingEntitlement", false));
    }

    private static long positive(Document row, String key) {
        long value = nonnegative(row, key);
        require(value > 0);
        return value;
    }

    private static long nonnegative(Document row, String key) {
        if (!(row.get(key) instanceof Long value) || value < 0) throw unavailable();
        return value;
    }

    private static void require(boolean condition) {
        if (!condition) throw unavailable();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Quota policy authority unavailable");
    }
}
