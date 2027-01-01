package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Limits;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.*;

/**
 * Coordinated tenant-admin calendar cap update on an existing active guard.
 * No entitlement grant, initial guard/bucket provisioning, zone change, READY
 * promotion, controller, bean, arbitrary request identity or legacy fallback.
 * The deployment must externally certify and drain all relevant source and
 * quota writers before a production caller can safely be added.
 */
final class OrganizationQuotaPolicyMutation {
    static final String SCHEMA_MARKER = "organization-quota-policy-mutation-schema-v1";
    static final String CUTOVER_MARKER = "organization-quota-policy-mutation-cutover-v1";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final String JOURNAL = AcceptedRootPublication.JOURNAL;
    private static final String DELIVERY = AcceptedRootPublication.DELIVERY;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final SourceAuthorityPreparation source;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;

    OrganizationQuotaPolicyMutation(MongoClient client, String database, Clock clock,
                                    AdmissionTransactionRunner.Limits limits, byte[] stableKey) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        source = new SourceAuthorityPreparation(client, database);
        fence = new ScopedSourceWriteFence(client, database);
        hmac = new AdmissionHmac(stableKey);
    }

    /**
     * The organization and actor come only from the bound current server
     * session. The operation UUID is server-issued, stable for exact retry;
     * caps are explicit finite nonnegative Int64 values, never absent/unlimited.
     */
    record Command(SourceAuthorityPreparation.BoundContext context, long expectedPolicyRevision,
                   long expectedEntitlementRevision, Limits production, Limits test, UUID operationId) {
        Command {
            Objects.requireNonNull(context);
            Objects.requireNonNull(production);
            Objects.requireNonNull(test);
            Objects.requireNonNull(operationId);
            if (expectedPolicyRevision < 1 || expectedPolicyRevision >= Long.MAX_VALUE - 1
                    || expectedEntitlementRevision < 1)
                throw new IllegalArgumentException("Invalid quota policy update");
        }
        @Override public String toString() { return "QuotaPolicyCommand[redacted]"; }
    }

    enum Decision { ACCEPTED, REPLAYED, UNCHANGED, DENIED, CONFLICT, EXCEEDS_ENTITLEMENT, UNAVAILABLE, RECONCILIATION_REQUIRED }
    /** Immutable accepted operation receipt, not a claim that its policy is still current. */
    record Outcome(Decision decision, String eventId, Long policyRevision, Long entitlementRevision) {}
    private static Outcome none(Decision decision) { return new Outcome(decision, null, null, null); }

    Outcome mutate(Command command) {
        Objects.requireNonNull(command);
        try {
            // Mongo DDL inventory is outside the transaction; deployment must
            // freeze DDL and bound privileges. No automatic index repair.
            requireIndexes();
        } catch (RuntimeException unavailable) {
            return none(Decision.UNAVAILABLE);
        }
        String org = command.context().organization(), actor = command.context().actor().toHexString();
        String key = hmac.digest("organization-quota-policy-operation-v1", org, actor, command.operationId().toString());
        String fingerprint = hmac.digest("organization-quota-policy-mutation-v1", org, actor,
                Long.toString(command.expectedPolicyRevision()), Long.toString(command.expectedEntitlementRevision()),
                Long.toString(command.production().daily()), Long.toString(command.production().monthly()),
                Long.toString(command.test().daily()), Long.toString(command.test().monthly()));
        var result = runner.run((session, now) -> execute(session, now, command, key, fingerprint));
        if (result instanceof AdmissionTransactionRunner.Committed<Outcome> committed) return committed.value();
        return none(result instanceof AdmissionTransactionRunner.Uncertain<?> ?
                Decision.RECONCILIATION_REQUIRED : Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Instant now, Command cmd, String key, String fingerprint) {
        var context = cmd.context();
        if (!source.hasCurrentOrganizationAdmin(session, context, now)) return none(Decision.DENIED);
        var schema = db.getCollection(AcceptedRootPublication.SCHEMA);
        require(schemaMarker().equals(schema.find(session, eq("_id", SCHEMA_MARKER))
                .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first()));
        require(cutoverMarker().equals(schema.find(session, eq("_id", CUTOVER_MARKER))
                .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first()));
        String org = context.organization(), actor = context.actor().toHexString();
        // Even a conflict/over-entitlement response is current authorized policy
        // information. Both source guards must be READY and serialized first.
        fence.fenceAdmission(session, context.actor(), org);
        var guards = db.getCollection(AcceptedRootQuotaAccounting.GUARDS);
        var guard = ActiveQuotaGuard.find(guards, session, org);

        var journal = db.getCollection(JOURNAL);
        var prior = journal.find(session, and(eq("partitionType", "VERIFIED_ORG"),
                        eq("partitionScopeId", org), eq("operationEventKey", key)))
                .collation(BINARY).hintString(AcceptedRootPublication.EVENT_INDEX)
                .limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        require(prior.size() <= 1);
        if (!prior.isEmpty()) {
            Document accepted = prior.getFirst();
            require("VERIFIED_ORG".equals(accepted.get("partitionType"))
                    && org.equals(accepted.get("partitionScopeId")) && key.equals(accepted.get("operationEventKey"))
                    && org.equals(accepted.get("organizationId")) && actor.equals(accepted.get("actorRef"))
                    && "ACCEPTED".equals(accepted.get("outcome"))
                    && "ORGANIZATION_QUOTA_POLICY".equals(accepted.get("resourceType"))
                    && org.equals(accepted.get("resourceId")));
            if (!fingerprint.equals(accepted.get("operationFingerprint"))) return none(Decision.CONFLICT);
            require(Integer.valueOf(1).equals(accepted.get("schemaVersion"))
                    && "QUOTA_POLICY_UPDATED".equals(accepted.get("action"))
                    && "POLICY".equals(accepted.get("domain")) && "ADMIN".equals(accepted.get("source"))
                    && "quota-policy".equals(accepted.get("producer")) && "USER".equals(accepted.get("actorKind"))
                    && Long.valueOf(cmd.expectedPolicyRevision()).equals(accepted.get("previousPolicyVersion"))
                    && Long.valueOf(cmd.expectedPolicyRevision() + 1).equals(accepted.get("policyVersion"))
                    && Long.valueOf(cmd.expectedEntitlementRevision()).equals(accepted.get("entitlementVersion"))
                    && cmd.expectedPolicyRevision() + 1 <= guard.policy().revision()
                    && cmd.expectedEntitlementRevision() <= guard.entitlementRevision()
                    && newCapsMatch(accepted, cmd)
                    && nonnegative(accepted.get("previousDaily")) && nonnegative(accepted.get("previousMonthly"))
                    && nonnegative(accepted.get("previousTestDaily")) && nonnegative(accepted.get("previousTestMonthly"))
                    && accepted.get("accountingZone") instanceof String zone && ZoneId.getAvailableZoneIds().contains(zone)
                    && accepted.get("occurredAt") instanceof Date time && time.equals(accepted.get("recordedAt"))
                    && accepted.get("eventId") instanceof String eventId && uuid(eventId)
                    && eventId.equals(accepted.get("_id")) && eventId.equals(accepted.get("operationId"))
                    && eventId.equals(accepted.get("correlationId")));
            String eventId = accepted.getString("eventId");
            Document delivery = db.getCollection(DELIVERY).find(session, eq("_id", eventId))
                    .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first();
            require(delivery != null && Integer.valueOf(1).equals(delivery.get("schemaVersion"))
                    && "VERIFIED_ORG".equals(delivery.get("partitionType"))
                    && org.equals(delivery.get("partitionScopeId")) && eventId.equals(delivery.get("eventId"))
                    && eventId.equals(delivery.get("_id"))
                    && "CANONICAL_PROJECTION".equals(delivery.get("sinkId")));
            // Both source guards were serialized before inspecting prior data.
            // A replay never rewrites effective limits or creates a second event.
            return new Outcome(Decision.REPLAYED, eventId, cmd.expectedPolicyRevision() + 1, cmd.expectedEntitlementRevision());
        }

        var policy = guard.policy();
        if (cmd.expectedPolicyRevision() != policy.revision()
                || cmd.expectedEntitlementRevision() != guard.entitlementRevision())
            return none(Decision.CONFLICT);
        if (!guard.permits(cmd.production(), cmd.test())) return none(Decision.EXCEEDS_ENTITLEMENT);
        if (cmd.production().equals(policy.production()) && cmd.test().equals(policy.test()))
            return none(Decision.UNCHANGED);

        // Require independently reconciled current windows for both pools.
        // Never create/reset a missing bucket and never infer a count of zero.
        var windows = CalendarQuotaWindows.at(policy, now);
        for (Pool pool : Pool.values()) {
            long daily = count(session, org, policy, pool, UsageBucketIdentity.Metric.DAILY, windows.daily());
            long monthly = count(session, org, policy, pool, UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
            require(daily <= monthly);
        }
        // A reduction below current accepted usage is legal; new admissions
        // stop until a later reset or allowable increase. History stays intact.
        long revision = policy.revision() + 1;
        require(guards.updateOne(session, guard.match(), combine(
                set("daily", cmd.production().daily()), set("monthly", cmd.production().monthly()),
                set("testDaily", cmd.test().daily()), set("testMonthly", cmd.test().monthly()),
                set("revision", revision))).getModifiedCount() == 1L);
        String eventId = UUID.randomUUID().toString();
        Date time = Date.from(now);
        journal.insertOne(session, new Document("_id", eventId).append("eventId", eventId)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", key).append("operationFingerprint", fingerprint)
                .append("operationId", eventId).append("correlationId", eventId).append("domain", "POLICY")
                .append("action", "QUOTA_POLICY_UPDATED").append("source", "ADMIN").append("producer", "quota-policy")
                .append("actorKind", "USER").append("actorRef", actor)
                .append("resourceType", "ORGANIZATION_QUOTA_POLICY").append("resourceId", org)
                .append("outcome", "ACCEPTED").append("previousPolicyVersion", policy.revision())
                .append("policyVersion", revision).append("entitlementVersion", guard.entitlementRevision())
                .append("accountingZone", policy.zone().getId())
                .append("previousDaily", policy.production().daily()).append("previousMonthly", policy.production().monthly())
                .append("previousTestDaily", policy.test().daily()).append("previousTestMonthly", policy.test().monthly())
                .append("newDaily", cmd.production().daily()).append("newMonthly", cmd.production().monthly())
                .append("newTestDaily", cmd.test().daily()).append("newTestMonthly", cmd.test().monthly())
                .append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", eventId).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", eventId).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
        return new Outcome(Decision.ACCEPTED, eventId, revision, guard.entitlementRevision());
    }

    private static boolean newCapsMatch(Document event, Command cmd) {
        return Long.valueOf(cmd.production().daily()).equals(event.get("newDaily"))
                && Long.valueOf(cmd.production().monthly()).equals(event.get("newMonthly"))
                && Long.valueOf(cmd.test().daily()).equals(event.get("newTestDaily"))
                && Long.valueOf(cmd.test().monthly()).equals(event.get("newTestMonthly"));
    }

    private long count(ClientSession session, String org, ExecutionQuotaPolicy policy, Pool pool,
                       UsageBucketIdentity.Metric metric, CalendarQuotaWindows.Window window) {
        Document identity = UsageBucketIdentity.document(hmac, org, pool, policy.zone().getId(), metric, window);
        var rows = db.getCollection(AcceptedRootQuotaAccounting.USAGE)
                .find(session, UsageBucketIdentity.naturalKey(identity)).collation(BINARY)
                .projection(include("_id", "scopeType", "scopeId", "pool", "metric", "zone",
                        "windowStartUtc", "windowEndUtc", "count"))
                .hintString(OrganizationQuotaUsageStore.BUCKET_INDEX).limit(2)
                .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        require(rows.size() == 1);
        return UsageBucketIdentity.verifiedCount(identity, rows.getFirst());
    }

    static Document schemaMarker() {
        return new Document("_id", SCHEMA_MARKER).append("state", "PREPARATION_SCHEMA").append("protocol", 1)
                .append("guardCollection", AcceptedRootQuotaAccounting.GUARDS)
                .append("usageCollection", AcceptedRootQuotaAccounting.USAGE)
                .append("usageIdentityIndex", OrganizationQuotaUsageStore.BUCKET_INDEX)
                .append("membershipIdentityIndex", SourceAuthorityPreparation.MEMBER_INDEX)
                .append("entitlementSchema", "EXPLICIT_INT64_V1")
                .append("journal", JOURNAL).append("journalIdentityIndex", AcceptedRootPublication.EVENT_INDEX)
                .append("journalEventIndex", "eventId_1").append("delivery", DELIVERY)
                .append("deliveryIdentityIndex", AcceptedRootPublication.DELIVERY_INDEX);
    }

    /** External cutover certificate only; this class cannot provision it or any READY guard. */
    private static Document cutoverMarker() {
        return new Document("_id", CUTOVER_MARKER).append("state", "READY").append("protocol", 1)
                .append("legacyRootWritersDisabled", true).append("legacyWritersDrained", true)
                .append("allRelevantSourceWritersCoordinated", true).append("quotaContinuityReconciled", true)
                .append("operatorEntitlementWriterCoordinated", true);
    }

    private void requireIndexes() {
        requireUniqueIndex(CollectionNames.ORGANIZATION_MEMBERSHIPS, SourceAuthorityPreparation.MEMBER_INDEX,
                new Document("userId", 1).append("organizationId", 1));
        requireUniqueIndex(AcceptedRootQuotaAccounting.USAGE, OrganizationQuotaUsageStore.BUCKET_INDEX,
                UsageBucketIdentity.indexKeys());
        requireUniqueIndex(JOURNAL, AcceptedRootPublication.EVENT_INDEX,
                new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1));
        requireUniqueIndex(JOURNAL, "eventId_1", new Document("eventId", 1));
        requireUniqueIndex(DELIVERY, AcceptedRootPublication.DELIVERY_INDEX,
                new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1));
    }

    private void requireUniqueIndex(String collection, String name, Document keys) {
        int seen = 0, matching = 0;
        try (var cursor = db.getCollection(collection).listIndexes().maxTime(5, TimeUnit.SECONDS).iterator()) {
            while (cursor.hasNext()) {
                Document index = cursor.next();
                require(++seen <= 64);
                if (!name.equals(index.get("name"))) continue;
                require(index.get("key") instanceof Document existing
                        && new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(existing.entrySet()))
                        && Boolean.TRUE.equals(index.get("unique")) && !Boolean.TRUE.equals(index.get("sparse"))
                        && !Boolean.TRUE.equals(index.get("hidden")) && !index.containsKey("partialFilterExpression")
                        && !index.containsKey("expireAfterSeconds")
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document collation
                            && "simple".equals(collation.get("locale")))));
                matching++;
            }
        }
        require(matching == 1);
    }

    private static boolean nonnegative(Object value) { return value instanceof Long n && n >= 0; }
    private static boolean uuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("Quota policy mutation unavailable");
    }
}
