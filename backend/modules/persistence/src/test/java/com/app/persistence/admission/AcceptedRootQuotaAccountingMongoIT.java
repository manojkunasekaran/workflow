package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import com.mongodb.client.MongoClient;

import static com.app.persistence.admission.AcceptedRootQuotaAccounting.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class AcceptedRootQuotaAccountingMongoIT {
    @Test
    void acceptedRootQuotaIsAtomicAndReplayDoesNotChargeAgain() {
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
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String database = "wap_qa_quota_accounting_" + UUID.randomUUID().toString().replace("-", "");
            MongoDatabase db = client.getDatabase(database);
            ObjectId actor = new ObjectId();
            String org = "tenant-a";
            var now = Instant.parse("2026-12-31T12:00:00Z");
            byte[] key = new byte[32]; // synthetic only
            var hmac = new AdmissionHmac(key);
            var accounting = new AcceptedRootQuotaAccounting(client, database, key);
            var runner = new AdmissionTransactionRunner(client, Clock.fixed(now, ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(20)));
            var policy = new ExecutionQuotaPolicy(1, ZoneId.of("UTC"),
                    new ExecutionQuotaPolicy.Limits(1, 2), new ExecutionQuotaPolicy.Limits(2, 1));
            var windows = CalendarQuotaWindows.at(policy, now);
            var daily = UsageBucketIdentity.document(hmac, org, Pool.PRODUCTION, "UTC",
                    UsageBucketIdentity.Metric.DAILY, windows.daily());
            var monthly = UsageBucketIdentity.document(hmac, org, Pool.PRODUCTION, "UTC",
                    UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
            var testDaily = UsageBucketIdentity.document(hmac, org, Pool.TEST, "UTC",
                    UsageBucketIdentity.Metric.DAILY, windows.daily());
            var testMonthly = UsageBucketIdentity.document(hmac, org, Pool.TEST, "UTC",
                    UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
            try {
                for (String name : List.of(GUARDS, USAGE, ADMISSIONS, ROOTS, ScopedSourceWriteFence.COLLECTION))
                    db.createCollection(name);
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),
                        new com.mongodb.client.model.IndexOptions().unique(true));
                db.getCollection(GUARDS).insertOne(new Document("_id", org).append("organizationId", org)
                        .append("state", "ACTIVE").append("quotaAccountingProtocol", 1)
                        .append("continuityReady", false).append("revision", 1L).append("admissionSequence", 0L).append("quotaReadSequence", 0L)
                        .append("entitlementRevision", 1L).append("entitlementDaily", 1L).append("entitlementMonthly", 2L)
                        .append("entitlementTestDaily", 2L).append("entitlementTestMonthly", 1L)
                        .append("zone", "UTC").append("daily", 1L).append("monthly", 2L)
                        .append("testDaily", 2L).append("testMonthly", 1L));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(
                        guard("actor:" + actor.toHexString()), guard("org:" + org)));
                for (var bucket : List.of(daily, monthly, testDaily, testMonthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count", 0L));

                // An incomplete migration cannot charge or publish a prepared root.
                var denied = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "a", Pool.PRODUCTION);
                    return accounting.charge(session, actor, org, id("a"), "a", Pool.PRODUCTION, time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class, denied);
                assertEquals(0L, db.getCollection(ROOTS).countDocuments());
                db.getCollection(GUARDS).updateOne(eq("_id", org), set("continuityReady", true));

                var accepted = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "a", Pool.PRODUCTION);
                    return accounting.charge(session, actor, org, id("a"), "a", Pool.PRODUCTION, time);
                });
                assertEquals(new AdmissionTransactionRunner.Committed<>(Decision.CHARGED, now), accepted);
                assertEquals(1L, count(db, daily));
                assertEquals(1L, count(db, monthly));
                var replay = runner.run((session, time) -> accounting.charge(session, actor, org, id("a"),
                        "a", Pool.PRODUCTION, time));
                assertEquals(new AdmissionTransactionRunner.Committed<>(Decision.ALREADY_CHARGED, now), replay);
                assertEquals(1L, count(db, daily));
                assertEquals(1L, count(db, monthly));

                var overDaily = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "b", Pool.PRODUCTION);
                    var failure = assertThrows(Rejected.class, () -> accounting.charge(session, actor, org,
                            id("b"), "b", Pool.PRODUCTION, time));
                    assertEquals(Reason.DAILY_LIMIT, failure.reason());
                    throw failure;
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class, overDaily);
                assertNull(db.getCollection(ROOTS).find(eq("_id", "b")).first());
                assertNull(db.getCollection(ADMISSIONS).find(eq("_id", id("b"))).first());
                assertEquals(1L, count(db, daily));
                assertEquals(1L, count(db, monthly));

                // Separate pool; a late failure after both increments rolls ALL writes back.
                var rolledBack = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "c", Pool.TEST);
                    assertEquals(Decision.CHARGED, accounting.charge(session, actor, org, id("c"),
                            "c", Pool.TEST, time));
                    throw new IllegalStateException("synthetic late audit failure");
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class, rolledBack);
                assertEquals(0L, count(db, testDaily));
                assertEquals(0L, count(db, testMonthly));
                assertNull(db.getCollection(ROOTS).find(eq("_id", "c")).first());
                var testAccepted = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "c", Pool.TEST);
                    return accounting.charge(session, actor, org, id("c"), "c", Pool.TEST, time);
                });
                assertEquals(new AdmissionTransactionRunner.Committed<>(Decision.CHARGED, now), testAccepted);
                var overMonthly = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "d", Pool.TEST);
                    var failure = assertThrows(Rejected.class, () -> accounting.charge(session, actor, org,
                            id("d"), "d", Pool.TEST, time));
                    assertEquals(Reason.MONTHLY_LIMIT, failure.reason());
                    throw failure;
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class, overMonthly);
                assertEquals(1L, count(db, testDaily));
                assertEquals(1L, count(db, testMonthly));
                assertNull(db.getCollection(ROOTS).find(eq("_id", "d")).first());

                // Missing counter is not a fresh zero; no fallback or provisioning.
                db.getCollection(USAGE).deleteOne(eq("_id", testDaily.get("_id")));
                var missing = runner.run((session, time) -> {
                    prepare(db, session, actor, org, "e", Pool.TEST);
                    return accounting.charge(session, actor, org, id("e"), "e", Pool.TEST, time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class, missing);
                assertNull(db.getCollection(USAGE).find(eq("_id", testDaily.get("_id"))).first());
                assertNull(db.getCollection(ROOTS).find(eq("_id", "e")).first());
                assertEquals(2L, db.getCollection(ROOTS).countDocuments());
                assertEquals(2L, db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(2L, db.getCollection(GUARDS).find(eq("_id", org)).first().getLong("admissionSequence"));
            } finally {
                db.drop();
            }
        }
    }

    @Test
    void twoIndependentClientsCannotBothChargeTheSameCapOneWindow() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String database = "wap_qa_quota_race_" + UUID.randomUUID().toString().replace("-", "");
            MongoDatabase db = clientA.getDatabase(database);
            var workers = Executors.newFixedThreadPool(2);
            var ready = new CountDownLatch(2);
            var release = new CountDownLatch(1);
            try {
                String org = "race-org";
                ObjectId actorA = new ObjectId();
                ObjectId actorB = new ObjectId();
                var now = Instant.parse("2026-12-31T12:00:00Z");
                byte[] key = new byte[32];
                var hmac = new AdmissionHmac(key);
                var policy = new ExecutionQuotaPolicy(1, ZoneId.of("UTC"),
                        new ExecutionQuotaPolicy.Limits(1, 1), new ExecutionQuotaPolicy.Limits(0, 0));
                var windows = CalendarQuotaWindows.at(policy, now);
                var daily = UsageBucketIdentity.document(hmac, org, Pool.PRODUCTION, "UTC",
                        UsageBucketIdentity.Metric.DAILY, windows.daily());
                var monthly = UsageBucketIdentity.document(hmac, org, Pool.PRODUCTION, "UTC",
                        UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
                for (String name : List.of(GUARDS, USAGE, ADMISSIONS, ROOTS, ScopedSourceWriteFence.COLLECTION))
                    db.createCollection(name);
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),
                        new com.mongodb.client.model.IndexOptions().unique(true));
                db.getCollection(GUARDS).insertOne(new Document("_id", org).append("organizationId", org)
                        .append("state", "ACTIVE").append("quotaAccountingProtocol", 1)
                        .append("continuityReady", true).append("revision", 1L).append("admissionSequence", 0L).append("quotaReadSequence", 0L)
                        .append("entitlementRevision", 1L).append("entitlementDaily", 1L).append("entitlementMonthly", 1L)
                        .append("entitlementTestDaily", 0L).append("entitlementTestMonthly", 0L)
                        .append("zone", "UTC").append("daily", 1L).append("monthly", 1L)
                        .append("testDaily", 0L).append("testMonthly", 0L));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(
                        guard("actor:" + actorA.toHexString()), guard("actor:" + actorB.toHexString()),
                        guard("org:" + org)));
                db.getCollection(USAGE).insertMany(List.of(new Document(daily).append("count", 0L),
                        new Document(monthly).append("count", 0L)));

                var a = workers.submit(() -> race(clientA, database, key, now, actorA, org,
                        "a", daily, monthly, ready, release));
                var b = workers.submit(() -> race(clientB, database, key, now, actorB, org,
                        "b", daily, monthly, ready, release));
                // Both independent transactions have established a zero-count snapshot.
                assertTrue(ready.await(10, TimeUnit.SECONDS), "both real clients reached the boundary");
                release.countDown();
                var resultA = a.get(45, TimeUnit.SECONDS);
                var resultB = b.get(45, TimeUnit.SECONDS);
                boolean aWon = resultA instanceof AdmissionTransactionRunner.Committed<?>;
                boolean bWon = resultB instanceof AdmissionTransactionRunner.Committed<?>;
                assertTrue(aWon ^ bWon, "exactly one accepted root must commit");
                assertEquals(new AdmissionTransactionRunner.Committed<>(Decision.CHARGED, now), aWon ? resultA : resultB);
                assertInstanceOf(AdmissionTransactionRunner.Failed.class, aWon ? resultB : resultA);
                String winner = aWon ? "a" : "b";
                String loser = aWon ? "b" : "a";
                assertEquals(1L, db.getCollection(ROOTS).countDocuments());
                assertEquals(1L, db.getCollection(ADMISSIONS).countDocuments());
                assertEquals("CHARGED", db.getCollection(ADMISSIONS).find(eq("_id", id(winner))).first().getString("quotaState"));
                assertEquals(id(winner), db.getCollection(ROOTS).find(eq("_id", winner)).first().getString("admissionId"));
                assertNull(db.getCollection(ROOTS).find(eq("_id", loser)).first());
                assertNull(db.getCollection(ADMISSIONS).find(eq("_id", id(loser))).first());
                assertEquals(1L, count(db, daily));
                assertEquals(1L, count(db, monthly));
                assertEquals(1L, db.getCollection(GUARDS).find(eq("_id", org)).first().getLong("admissionSequence"));

                MongoClient winningClient = aWon ? clientA : clientB;
                var accounting = new AcceptedRootQuotaAccounting(winningClient, database, key);
                var runner = new AdmissionTransactionRunner(winningClient, Clock.fixed(now, ZoneOffset.UTC),
                        new AdmissionTransactionRunner.Limits(3, 2, Duration.ofSeconds(20)));
                var replay = runner.run((session, time) -> accounting.charge(session, aWon ? actorA : actorB,
                        org, id(winner), winner, Pool.PRODUCTION, time));
                assertEquals(new AdmissionTransactionRunner.Committed<>(Decision.ALREADY_CHARGED, now), replay);
                assertEquals(1L, count(db, daily));
                assertEquals(1L, count(db, monthly));
            } finally {
                release.countDown();
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(15, TimeUnit.SECONDS), "race workers terminated");
                db.drop();
            }
        }
    }

    private static AdmissionTransactionRunner.Result<Decision> race(MongoClient client, String database,
            byte[] key, Instant now, ObjectId actor, String org, String root,
            Document daily, Document monthly, CountDownLatch ready, CountDownLatch release) {
        var runner = new AdmissionTransactionRunner(client, Clock.fixed(now, ZoneOffset.UTC),
                new AdmissionTransactionRunner.Limits(3, 2, Duration.ofSeconds(25)));
        var accounting = new AcceptedRootQuotaAccounting(client, database, key);
        var db = client.getDatabase(database);
        var first = new AtomicBoolean(true);
        return runner.run((session, time) -> {
            if (first.getAndSet(false)) {
                assertEquals(0L, UsageBucketIdentity.verifiedCount(daily,
                        db.getCollection(USAGE).find(session, eq("_id", daily.get("_id"))).first()));
                assertEquals(0L, UsageBucketIdentity.verifiedCount(monthly,
                        db.getCollection(USAGE).find(session, eq("_id", monthly.get("_id"))).first()));
                ready.countDown();
                try {
                    if (!release.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("race barrier timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("race interrupted");
                }
            }
            prepare(db, session, actor, org, root, Pool.PRODUCTION);
            return accounting.charge(session, actor, org, id(root), root, Pool.PRODUCTION, time);
        });
    }

    private static Document guard(String id) {
        return new Document("_id", id).append("state", "READY").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }
    private static String id(String letter) { return letter.repeat(64); }
    private static void prepare(MongoDatabase db, ClientSession session, ObjectId actor, String org,
                                String root, Pool pool) {
        db.getCollection(ADMISSIONS).insertOne(session, new Document("_id", id(root))
                .append("organizationId", org).append("actorRef", actor.toHexString())
                .append("rootExecutionId", root).append("workflowId", "wf")
                .append("workflowDefinitionId", "wf").append("workflowVersion", 1).append("pool", pool.name())
                .append("quotaAccountingProtocol", 1).append("quotaState", "PREPARED"));
        db.getCollection(ROOTS).insertOne(session, new Document("_id", root).append("organizationId", org)
                .append("createdBy", actor.toHexString()).append("admissionId", id(root))
                .append("workflowId", "wf").append("workflowDefinitionId", "wf").append("workflowVersion", 1)
                .append("pool", pool.name()).append("status", "QUEUED"));
    }
    private static long count(MongoDatabase db, Document identity) {
        return UsageBucketIdentity.verifiedCount(identity, db.getCollection(USAGE)
                .find(eq("_id", identity.get("_id"))).first());
    }
}
