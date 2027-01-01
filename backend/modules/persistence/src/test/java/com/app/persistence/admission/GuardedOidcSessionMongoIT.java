package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.GuardedOidcSessionWriter.Status.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class GuardedOidcSessionMongoIT {
    private static final Instant NOW = Instant.parse("2027-01-01T12:00:00Z");
    private static final String EPOCH = "00000000-0000-0000-0000-000000000001";
    private static final String STALE = "00000000-0000-0000-0000-000000000002";
    private static final String PRIVATE_SUBJECT = "provider-subject-private";
    private static final String PRIVATE_EMAIL = "private@example.test";

    @Test
    void restrictsEvenBeforeCutoverAndNeverCommitsSourceWithoutAudit() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            var db = client.getDatabase("wap_qa_oidc_restriction_" + UUID.randomUUID().toString().replace("-", ""));
            var clock = Clock.fixed(NOW, ZoneOffset.UTC);
            var limits = new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(15));
            // Only the readiness lease uses a synthetic monotonic ticker. The real
            // transaction runner, database calls and retry budget are unchanged.
            var readinessNanos = new AtomicLong();
            var writer = new GuardedOidcSessionWriter(client, db.getName(), clock, limits, readinessNanos::get);
            String org = "retired-organization";
            ObjectId actor = new ObjectId();
            String actorGuard = "actor:" + actor.toHexString();
            String first = "a".repeat(64), peer = "b".repeat(64), stale = "c".repeat(64), race = "d".repeat(64);
            try {
                prepareCollections(db);
                var accounts = db.getCollection(CollectionNames.USER_ACCOUNTS);
                var sessions = db.getCollection(CollectionNames.AUTH_SESSIONS);
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                var journal = db.getCollection(AcceptedRootPublication.JOURNAL);
                var delivery = db.getCollection(AcceptedRootPublication.DELIVERY);
                accounts.insertOne(new Document("_id", actor).append("signInMethod", "OAUTH")
                        .append("authenticationProtocol", "OIDC_ID_TOKEN_V1").append("authenticationGrantEpoch", EPOCH)
                        .append("providerUserId", PRIVATE_SUBJECT).append("email", PRIVATE_EMAIL)
                        .append("oauthEmailVerified", true).append("platformAdmin", true)
                        .append("displayName", "private display name"));
                sessions.insertMany(List.of(session(first, actor, org, EPOCH), session(peer, actor, org, EPOCH),
                        session(stale, actor, org, STALE)));
                guards.insertOne(guard(actorGuard));
                assertEquals(UNAVAILABLE, writer.revokeCookieSession(first));
                assertNotNull(sessions.find(eq("_id", first)).first());
                db.getCollection(AcceptedRootPublication.SCHEMA).insertOne(GuardedOidcSessionWriter.schemaMarker());
                // Missing-schema failure invalidates the index lease and results in a
                // real five-second fail-closed cooldown; do not accidentally skip the
                // deterministic late-write test by calling inside that cooldown.
                assertEquals(UNAVAILABLE, writer.revokeCookieSession(first));
                readinessNanos.addAndGet(RequestAuditIndexReadiness.FAILURE_COOLDOWN_NANOS);

                // A duplicate delivery write injects a deterministic late failure after
                // the guard CAS, session delete and journal insert all ran.
                delivery.createIndex(new Document("status", 1), new IndexOptions().unique(true));
                delivery.insertOne(new Document("_id", "qa-conflict").append("status", "PENDING"));
                assertEquals(UNAVAILABLE, writer.revokeCookieSession(first));
                assertNotNull(sessions.find(eq("_id", first)).first());
                assertEquals(guard(actorGuard), guards.find(eq("_id", actorGuard)).first());
                assertEquals(0L, journal.countDocuments());
                delivery.dropIndex("status_1");
                delivery.deleteOne(eq("_id", "qa-conflict"));
                assertEquals(UNAVAILABLE, writer.revokeCookieSession(first));
                readinessNanos.addAndGet(RequestAuditIndexReadiness.FAILURE_COOLDOWN_NANOS);

                assertEquals(REVOKED, writer.revokeCookieSession(first));
                assertEquals(ALREADY_INACTIVE, writer.revokeCookieSession(first));
                assertNull(sessions.find(eq("_id", first)).first());
                assertNotNull(sessions.find(eq("_id", peer)).first());
                var prepared = guards.find(eq("_id", actorGuard)).first();
                assertNotNull(prepared);
                assertEquals("PREPARED", prepared.getString("state"));
                assertEquals(2L, prepared.getLong("authorityRevision"));

                // Presenting a stale, correctly formed own cookie can only revoke that row;
                // it cannot create a current user attribution or alter another session.
                assertEquals(REVOKED, writer.revokeCookieSession(stale));
                assertNotNull(sessions.find(eq("_id", peer)).first());
                assertEquals(ALREADY_INACTIVE, writer.revokeObservedOperatorGrant(actor, STALE,
                        PRIVATE_SUBJECT, PRIVATE_EMAIL, true));
                assertEquals(ALREADY_INACTIVE, writer.revokeObservedOperatorGrant(actor, EPOCH,
                        "stale-subject", PRIVATE_EMAIL, true));
                assertEquals(REVOKED, writer.revokeObservedOperatorGrant(actor, EPOCH,
                        PRIVATE_SUBJECT, PRIVATE_EMAIL, true));
                assertEquals(ALREADY_INACTIVE, writer.revokeObservedOperatorGrant(actor, EPOCH,
                        PRIVATE_SUBJECT, PRIVATE_EMAIL, true));
                var updated = accounts.find(eq("_id", actor)).first();
                assertNotNull(updated);
                var newEpoch = updated.getString("authenticationGrantEpoch");
                assertNotEquals(EPOCH, newEpoch);
                assertFalse(updated.getBoolean("platformAdmin"));
                assertEquals("private display name", updated.getString("displayName"));
                var oldPeer = sessions.find(eq("_id", peer)).first();
                assertNotNull(oldPeer);
                assertNotEquals(newEpoch, oldPeer.getString("authenticationGrantEpoch"));
                assertEquals(3L, journal.countDocuments());
                assertEquals(3L, delivery.countDocuments());

                // Synthetic test certificate only. A stale admission snapshot read first
                // cannot commit once revocation has serialized on the same actor guard.
                guards.updateOne(eq("_id", actorGuard), set("state", "READY"));
                guards.insertOne(guard("org:" + org).append("state", "READY"));
                sessions.insertOne(session(race, actor, org, newEpoch));
                try (var executor = Executors.newSingleThreadExecutor()) {
                    var firstRead = new CountDownLatch(1);
                    var continueRead = new CountDownLatch(1);
                    var runner = new AdmissionTransactionRunner(client, clock, limits);
                    var fence = new ScopedSourceWriteFence(client, db.getName());
                    var admission = executor.submit(() -> runner.run((tx, ignored) -> {
                        if (sessions.find(tx, eq("_id", race)).first() == null) return false;
                        firstRead.countDown();
                        try {
                            if (!continueRead.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out");
                        } catch (InterruptedException timeout) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Test interrupted");
                        }
                        fence.fenceAdmission(tx, actor, org);
                        return true;
                    }));
                    try {
                        assertTrue(firstRead.await(5, TimeUnit.SECONDS));
                        assertEquals(REVOKED, writer.revokeCookieSession(race));
                    } finally {
                        continueRead.countDown();
                    }
                    var committed = assertInstanceOf(AdmissionTransactionRunner.Committed.class,
                            admission.get(10, TimeUnit.SECONDS));
                    assertEquals(Boolean.FALSE, committed.value());
                }

                assertEquals(4L, journal.countDocuments());
                assertEquals(4L, delivery.countDocuments());
                assertEquals(1L, journal.countDocuments(eq("action", "OIDC_OPERATOR_GRANT_REVOKED")));
                assertEquals(3L, journal.countDocuments(eq("action", "OIDC_SESSION_REVOKED")));
                assertEquals(2L, journal.countDocuments(eq("actorKind", "SYSTEM")));
                for (Document event : journal.find().into(new ArrayList<>())) {
                    assertEquals("IDENTITY_SECURITY", event.get("partitionType"));
                    assertFalse(event.containsKey("organizationId"));
                    assertFalse(event.toJson().contains(org));
                    for (String privateValue : List.of(first, peer, stale, race, EPOCH, STALE, newEpoch,
                            PRIVATE_SUBJECT, PRIVATE_EMAIL, "private display name"))
                        assertFalse(event.toJson().contains(privateValue));
                    assertEquals(1L, delivery.countDocuments(eq("eventId", event.get("eventId"))));
                }
            } finally {
                db.drop();
            }
        }
    }

    private static Document guard(String key) {
        return new Document("_id", key).append("state", "PREPARED").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }

    private static Document session(String hash, ObjectId actor, String org, String epoch) {
        return new Document("_id", hash).append("userId", actor).append("activeOrganizationId", org)
                .append("authenticationProtocol", "OIDC_ID_TOKEN_V1").append("authenticationGrantEpoch", epoch)
                .append("expiresAt", Date.from(NOW.plusSeconds(120)));
    }

    private static void prepareCollections(MongoDatabase db) {
        for (String collection : List.of(CollectionNames.USER_ACCOUNTS, CollectionNames.AUTH_SESSIONS,
                ScopedSourceWriteFence.COLLECTION, AcceptedRootPublication.SCHEMA,
                AcceptedRootPublication.JOURNAL, AcceptedRootPublication.DELIVERY)) db.createCollection(collection);
        index(db, AcceptedRootPublication.JOURNAL, AcceptedRootPublication.EVENT_INDEX,
                new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1));
        index(db, AcceptedRootPublication.JOURNAL, "eventId_1", new Document("eventId", 1));
        index(db, AcceptedRootPublication.DELIVERY, AcceptedRootPublication.DELIVERY_INDEX,
                new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1));
    }

    private static void index(MongoDatabase db, String collection, String name, Document keys) {
        db.getCollection(collection).createIndex(keys, new IndexOptions().name(name).unique(true));
    }
}
