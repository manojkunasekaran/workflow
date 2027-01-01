package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Limits;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.app.persistence.admission.OrganizationQuotaPolicyMutation.Decision;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.AcceptedRootQuotaAccounting.*;
import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class OrganizationQuotaPolicyMutationMongoIT {
    @Test
    void currentAdminChangesCapsWithinOperatorEntitlementAndActualAdmissionUsesSameRevision() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_quota_policy_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            var now = Instant.parse("2026-12-31T12:00:00Z");
            var clock = Clock.fixed(now, ZoneOffset.UTC);
            var limits = new AdmissionTransactionRunner.Limits(4, 3, Duration.ofSeconds(20));
            var actor = new ObjectId();
            var orgId = new ObjectId();
            var memberId = new ObjectId();
            var workflowId = new ObjectId();
            String org = orgId.toHexString(), workflow = workflowId.toHexString(), hash = "a".repeat(64);
            byte[] key = new byte[32];
            var context = new SourceAuthorityPreparation.BoundContext(actor, org, hash);
            var hmac = new AdmissionHmac(key);
            var manual = new ManualRootAdmission(client, name, clock, limits, key);
            var mutation = new OrganizationQuotaPolicyMutation(client, name, clock, limits, key);
            var usage = new OrganizationQuotaUsageStore(client, name, clock, limits, key);
            var policy = new ExecutionQuotaPolicy(1, ZoneId.of("UTC"), new Limits(3, 5), new Limits(2, 3));
            var windows = CalendarQuotaWindows.at(policy, now);
            Document daily = bucket(hmac, org, Pool.PRODUCTION, UsageBucketIdentity.Metric.DAILY, windows.daily());
            Document monthly = bucket(hmac, org, Pool.PRODUCTION, UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
            Document testDaily = bucket(hmac, org, Pool.TEST, UsageBucketIdentity.Metric.DAILY, windows.daily());
            Document testMonthly = bucket(hmac, org, Pool.TEST, UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
            var zero = new Limits(0, 0);
            var testLimits = new Limits(2, 3);
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS, CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS, CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS, CollectionNames.WORKFLOW_VERSIONS,
                        GUARDS, USAGE, ADMISSIONS, ROOTS, ScopedSourceWriteFence.COLLECTION, JOURNAL, DELIVERY, DISPATCH, SCHEMA))
                    db.createCollection(collection);
                var memberships = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                memberships.createIndex(new Document("userId", 1).append("organizationId", 1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                versions.createIndex(new Document("organizationId", 1).append("workflowDefinitionId", 1).append("version", 1),
                        new IndexOptions().name(ManualRootAdmission.VERSION_INDEX).unique(true));
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),
                        new IndexOptions().name(OrganizationQuotaUsageStore.BUCKET_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType", 1).append("partitionScopeId", 1)
                        .append("operationEventKey", 1), new IndexOptions().name(EVENT_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("eventId", 1), new IndexOptions().unique(true));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType", 1).append("partitionScopeId", 1)
                        .append("eventId", 1).append("sinkId", 1), new IndexOptions().name(DELIVERY_INDEX).unique(true));
                db.getCollection(DISPATCH).createIndex(new Document("executionId", 1).append("wakeGeneration", 1),
                        new IndexOptions().name(DISPATCH_INDEX).unique(true));
                db.getCollection(SCHEMA).insertMany(List.of(AcceptedRootPublication.preparationMarker(),
                        OrganizationQuotaUsageStore.preparationMarker()));
                var sessions = db.getCollection(CollectionNames.AUTH_SESSIONS);
                sessions.insertOne(new Document("_id", hash).append("userId", actor).append("activeOrganizationId", org)
                        .append("expiresAt", Date.from(now.plusSeconds(3600)))
                        .append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001"));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id", actor)
                        .append("signInMethod", "OAUTH").append("platformAdmin", false)
                        .append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001"));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id", orgId));
                memberships.insertOne(new Document("_id", memberId).append("userId", actor)
                        .append("organizationId", org).append("role", "ORGANIZATION_ADMIN"));
                db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).insertOne(new Document("_id", workflowId)
                        .append("organizationId", org).append("status", "PUBLISHED").append("publishedVersion", 1));
                new MongoTemplate(client,name).insert(NativeGraphAdmissionFixture.compatible(org,workflow,1));
                var guards = db.getCollection(GUARDS);
                guards.insertOne(new Document("_id", org).append("organizationId", org).append("state", "ACTIVE")
                        .append("quotaAccountingProtocol", 1).append("continuityReady", true)
                        .append("revision", 1L).append("admissionSequence", 0L).append("quotaReadSequence", 0L)
                        .append("zone", "UTC").append("daily", 3L).append("monthly", 5L)
                        .append("testDaily", 2L).append("testMonthly", 3L)
                        .append("entitlementRevision", 4L).append("entitlementDaily", 5L).append("entitlementMonthly", 10L)
                        .append("entitlementTestDaily", 3L).append("entitlementTestMonthly", 6L)
                        .append("concurrencyState", "READY").append("concurrencyEpoch", 9L)
                        .append("concurrencyCap", 2L).append("concurrencyInUse", 0L));
                var fences = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                String actorGuard = "actor:" + actor.toHexString(), orgGuard = "org:" + org;
                fences.insertMany(List.of(fence(actorGuard), fence(orgGuard)));
                for (var item : List.of(daily, monthly, testDaily, testMonthly))
                    db.getCollection(USAGE).insertOne(new Document(item).append("count", 0L));

                var original = new ManualRootAdmission.Command(context, workflow, null, "initial-root");
                var acceptedRoot = manual.admit(original);
                assertEquals(ManualRootAdmission.Decision.ACCEPTED, acceptedRoot.decision());
                assertAcceptedEntitlement(db, acceptedRoot.executionId(), 1L, 4L);

                var freeze = command(context, 1, zero, testLimits);
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(freeze).decision()); // absent schema/cutover
                db.getCollection(SCHEMA).insertOne(OrganizationQuotaPolicyMutation.schemaMarker());
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(freeze).decision()); // absent cutover
                // Explicit isolated fixture only; production grants are not supplied by the mutation.
                db.getCollection(SCHEMA).insertOne(new Document("_id", OrganizationQuotaPolicyMutation.CUTOVER_MARKER)
                        .append("state", "READY").append("protocol", 1).append("legacyRootWritersDisabled", true)
                        .append("legacyWritersDrained", true).append("allRelevantSourceWritersCoordinated", true)
                        .append("quotaContinuityReconciled", true).append("operatorEntitlementWriterCoordinated", true));
                fences.updateOne(eq("_id", orgGuard), set("state", "PREPARED"));
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(freeze).decision());
                fences.updateOne(eq("_id", orgGuard), set("state", "READY"));

                memberships.updateOne(eq("_id", memberId), set("role", "MEMBER"));
                assertEquals(Decision.DENIED, mutation.mutate(freeze).decision());
                memberships.updateOne(eq("_id", memberId), set("role", "ORGANIZATION_ADMIN"));
                sessions.updateOne(eq("_id", hash), set("expiresAt", Date.from(now)));
                assertEquals(Decision.DENIED, mutation.mutate(freeze).decision());
                sessions.updateOne(eq("_id", hash), set("expiresAt", Date.from(now.plusSeconds(3600))));
                assertEquals(Decision.DENIED, mutation.mutate(command(
                        new SourceAuthorityPreparation.BoundContext(actor, "foreign-org", hash),
                        1, zero, testLimits)).decision());
                assertEquals(Decision.EXCEEDS_ENTITLEMENT,
                        mutation.mutate(command(context, 1, new Limits(6, 5), testLimits)).decision());
                assertEquals(Decision.EXCEEDS_ENTITLEMENT,
                        mutation.mutate(command(context, 1, new Limits(3, 5), new Limits(2, 7))).decision());
                assertEquals(Decision.CONFLICT, mutation.mutate(new OrganizationQuotaPolicyMutation.Command(
                        context, 1, 3, zero, testLimits, UUID.randomUUID())).decision());
                assertEquals(Decision.UNCHANGED, mutation.mutate(command(context, 1, new Limits(3, 5), testLimits)).decision());
                assertAccounting(db, org, daily, monthly, testDaily, testMonthly, 1, 1, 0, 1);

                var frozen = mutation.mutate(freeze);
                assertEquals(Decision.ACCEPTED, frozen.decision());
                assertEquals(2L, frozen.policyRevision());
                assertEquals(4L, frozen.entitlementRevision());
                var event = db.getCollection(JOURNAL).find(eq("_id", frozen.eventId())).first();
                assertNotNull(event);
                assertEquals("QUOTA_POLICY_UPDATED", event.getString("action"));
                assertEquals(1L, event.getLong("previousPolicyVersion"));
                assertEquals(2L, event.getLong("policyVersion"));
                assertEquals(4L, event.getLong("entitlementVersion"));
                assertEquals(3L, event.getLong("previousDaily"));
                assertEquals(0L, event.getLong("newDaily"));
                assertFalse(event.toJson().contains(hash));
                assertFalse(event.toJson().contains(freeze.operationId().toString()));
                assertEquals("PENDING", db.getCollection(DELIVERY).find(eq("_id", frozen.eventId())).first().getString("status"));
                assertAccounting(db, org, daily, monthly, testDaily, testMonthly, 2, 1, 0, 2);

                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE, manual.admit(
                        new ManualRootAdmission.Command(context, workflow, null, "blocked-by-zero")).decision());
                assertEquals(ManualRootAdmission.Decision.REPLAYED, manual.admit(original).decision()); // historical receipt, no recharge
                var view = assertInstanceOf(OrganizationQuotaUsageStore.Available.class, usage.read(context, UUID.randomUUID())).snapshot();
                assertEquals("2", view.revision());
                assertEquals("0", view.production().daily().cap());
                assertEquals("1", view.production().daily().accepted());
                assertEquals("0", view.production().daily().remaining());
                assertEquals("2", view.test().daily().cap());
                assertEquals(frozen.eventId(), mutation.mutate(freeze).eventId());
                assertEquals(Decision.REPLAYED, mutation.mutate(freeze).decision());
                assertEquals(Decision.CONFLICT, mutation.mutate(new OrganizationQuotaPolicyMutation.Command(
                        context, 1, 4, new Limits(1, 1), testLimits, freeze.operationId())).decision());
                assertEquals(Decision.CONFLICT, mutation.mutate(command(context, 1, new Limits(1, 1), testLimits)).decision());

                var increase = mutation.mutate(command(context, 2, new Limits(5, 10), new Limits(3, 6)));
                assertEquals(Decision.ACCEPTED, increase.decision());
                assertEquals(3L, increase.policyRevision());
                var secondRoot = manual.admit(new ManualRootAdmission.Command(context, workflow, null, "after-increase"));
                assertEquals(ManualRootAdmission.Decision.ACCEPTED, secondRoot.decision());
                assertAcceptedEntitlement(db, secondRoot.executionId(), 3L, 4L);
                assertAccounting(db, org, daily, monthly, testDaily, testMonthly, 3, 2, 1, 5);

                // Missing grant or effective cap above grant cannot be repaired
                // by an ordinary tenant mutation, and new charge/read both deny.
                guards.updateOne(eq("_id", org), set("daily", 6L));
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE, manual.admit(
                        new ManualRootAdmission.Command(context, workflow, null, "corrupt-cap")).decision());
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class, usage.read(context, UUID.randomUUID()));
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(command(context, 3, zero, testLimits)).decision());
                guards.updateOne(eq("_id", org), combine(set("daily", 5L), unset("entitlementRevision")));
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE, manual.admit(
                        new ManualRootAdmission.Command(context, workflow, null, "missing-grant")).decision());
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class, usage.read(context, UUID.randomUUID()));
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(command(context, 3, zero, testLimits)).decision());
                guards.updateOne(eq("_id", org), set("entitlementRevision", 4L));

                db.getCollection(USAGE).deleteOne(eq("_id", testDaily.get("_id")));
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(command(context, 3, zero, testLimits)).decision());
                assertNull(db.getCollection(USAGE).find(eq("_id", testDaily.get("_id"))).first());
                db.getCollection(USAGE).insertOne(new Document(testDaily).append("count", 0L));
                assertAccounting(db, org, daily, monthly, testDaily, testMonthly, 3, 2, 1, 5);

                // Actual concurrent Mongo writes share the policy guard. At
                // most one expected-revision mutation wins and only one audit is written.
                var start = new CountDownLatch(1);
                try (var threads = Executors.newFixedThreadPool(2)) {
                    var a = threads.submit(() -> {
                        start.await();
                        return mutation.mutate(command(context, 3, new Limits(4, 8), testLimits));
                    });
                    var b = threads.submit(() -> {
                        start.await();
                        return mutation.mutate(command(context, 3, new Limits(3, 7), testLimits));
                    });
                    start.countDown();
                    var decisions = List.of(a.get(30, TimeUnit.SECONDS).decision(), b.get(30, TimeUnit.SECONDS).decision());
                    assertEquals(1L, decisions.stream().filter(d -> d == Decision.ACCEPTED).count());
                    assertEquals(1L, decisions.stream().filter(d -> d == Decision.CONFLICT).count());
                }
                assertAccounting(db, org, daily, monthly, testDaily, testMonthly, 4, 2, 1, 6);

                // A late delivery failure rolls back actual policy, canonical event and source fences.
                Document before = guards.find(eq("_id", org)).first();
                var sourceBefore = fences.find(eq("_id", actorGuard)).first();
                db.runCommand(new Document("collMod", DELIVERY)
                        .append("validator", new Document("sinkId", new Document("$ne", "CANONICAL_PROJECTION"))));
                assertEquals(Decision.UNAVAILABLE, mutation.mutate(command(context, 4, zero, testLimits)).decision());
                assertEquals(before, guards.find(eq("_id", org)).first());
                assertEquals(sourceBefore, fences.find(eq("_id", actorGuard)).first());
                assertAccounting(db, org, daily, monthly, testDaily, testMonthly, 4, 2, 1, 6);
            } finally { db.drop(); }
        }
    }

    private static OrganizationQuotaPolicyMutation.Command command(SourceAuthorityPreparation.BoundContext context,
                                                                    long revision, Limits production, Limits test) {
        return new OrganizationQuotaPolicyMutation.Command(context, revision, 4L, production, test, UUID.randomUUID());
    }

    private static Document fence(String id) {
        return new Document("_id", id).append("state", "READY").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }

    private static Document bucket(AdmissionHmac hmac, String org, Pool pool, UsageBucketIdentity.Metric metric,
                                  CalendarQuotaWindows.Window window) {
        return UsageBucketIdentity.document(hmac, org, pool, "UTC", metric, window);
    }

    private static void assertAcceptedEntitlement(MongoDatabase db, String rootId, long policy, long entitlement) {
        var root = db.getCollection(ROOTS).find(eq("_id", rootId)).first();
        assertNotNull(root);
        var ledger = db.getCollection(ADMISSIONS).find(eq("_id", root.getString("admissionId"))).first();
        assertNotNull(ledger);
        assertEquals(policy, ledger.getLong("policyRevision"));
        assertEquals(entitlement, ledger.getLong("entitlementRevision"));
        var event = db.getCollection(JOURNAL).find(eq("_id", ledger.getString("eventId"))).first();
        assertNotNull(event);
        assertEquals(policy, event.getLong("policyVersion"));
        assertEquals(entitlement, event.getLong("entitlementVersion"));
    }

    private static void assertAccounting(MongoDatabase db, String org, Document daily, Document monthly,
                                         Document testDaily, Document testMonthly, long revision, long accepted,
                                         long readSequence, long events) {
        assertEquals(accepted, db.getCollection(ROOTS).countDocuments());
        assertEquals(accepted, db.getCollection(ADMISSIONS).countDocuments());
        assertEquals(accepted, db.getCollection(DISPATCH).countDocuments());
        assertEquals(events, db.getCollection(JOURNAL).countDocuments());
        assertEquals(events, db.getCollection(DELIVERY).countDocuments());
        assertEquals(accepted, count(db, daily));
        assertEquals(accepted, count(db, monthly));
        assertEquals(0L, count(db, testDaily));
        assertEquals(0L, count(db, testMonthly));
        var guard = db.getCollection(GUARDS).find(eq("_id", org)).first();
        assertNotNull(guard);
        assertEquals(revision, guard.getLong("revision"));
        assertEquals(accepted, guard.getLong("admissionSequence"));
        assertEquals(readSequence, guard.getLong("quotaReadSequence"));
        assertEquals(4L, guard.getLong("entitlementRevision"));
        assertEquals(5L, guard.getLong("entitlementDaily"));
        assertEquals(10L, guard.getLong("entitlementMonthly"));
        assertEquals(3L, guard.getLong("entitlementTestDaily"));
        assertEquals(6L, guard.getLong("entitlementTestMonthly"));
        assertEquals("UTC", guard.getString("zone"));
        assertEquals("READY", guard.getString("concurrencyState"));
        assertEquals(9L, guard.getLong("concurrencyEpoch"));
        assertEquals(2L, guard.getLong("concurrencyCap"));
        assertEquals(0L, guard.getLong("concurrencyInUse"));
    }

    private static long count(MongoDatabase db, Document identity) {
        return UsageBucketIdentity.verifiedCount(identity, db.getCollection(USAGE).find(eq("_id", identity.get("_id"))).first());
    }
}
