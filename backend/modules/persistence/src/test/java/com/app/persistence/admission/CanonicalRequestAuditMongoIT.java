package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.app.persistence.admission.CanonicalRequestAuditStore.Result.*;
import static com.app.persistence.admission.CanonicalRequestAuditStore.Route.*;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

/** Same actual canonical journal and delivery schema, disposable QA replica-set only. */
class CanonicalRequestAuditMongoIT {
    @Test
    void realJournalAndDeliveryCommitTogetherAndDenyWrongScopeMissingIndexAndLateValidationFailure() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        String name = "wap_qa_request_audit_" + UUID.randomUUID().toString().replace("-", "");
        AtomicInteger indexScans = new AtomicInteger();
        AtomicLong monotonic = new AtomicLong();
        var settings = MongoClientSettings.builder().applyConnectionString(uri)
                .addCommandListener(new CommandListener() {
                    @Override public void commandStarted(CommandStartedEvent event) {
                        if (name.equals(event.getDatabaseName()) && "listIndexes".equals(event.getCommandName()))
                            indexScans.incrementAndGet(); // retain no command payload or driver-owned BSON
                    }
                }).build();
        try (var client = MongoClients.create(settings)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            MongoDatabase db = client.getDatabase(name);
            String org = "tenant-a";
            ObjectId actor = new ObjectId();
            String digest = "a".repeat(64);
            Instant now = Instant.parse("2027-01-01T12:00:00Z");
            var store = new CanonicalRequestAuditStore(new SimpleMongoClientDatabaseFactory(client, name),
                    Clock.fixed(now, ZoneOffset.UTC), monotonic::get);
            try {
                db.createCollection(CollectionNames.AUTH_SESSIONS);
                db.createCollection(CollectionNames.USER_ACCOUNTS);
                db.createCollection(JOURNAL);
                db.createCollection(DELIVERY);
                db.getCollection(CollectionNames.AUTH_SESSIONS).insertOne(new Document("_id", digest)
                        .append("userId", actor).append("activeOrganizationId", org)
                        .append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                        .append("expiresAt", Date.from(now.plusSeconds(60))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id", actor)
                        .append("signInMethod", "OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001"));
                assertEquals(UNAVAILABLE, store.record(EXECUTION_DETAIL, actor, org, digest));
                assertEquals(0L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(1, indexScans.get());
                unique(db, JOURNAL, EVENT_INDEX, new Document("partitionType", 1)
                        .append("partitionScopeId", 1).append("operationEventKey", 1));
                unique(db, JOURNAL, "eventId_1", new Document("eventId", 1));
                unique(db, DELIVERY, DELIVERY_INDEX, new Document("partitionType", 1)
                        .append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1));
                // Missing-index failure is cached only for the bounded cooldown; no instant retry storm.
                assertEquals(UNAVAILABLE, store.record(EXECUTION_DETAIL, actor, org, digest));
                assertEquals(1, indexScans.get());
                monotonic.addAndGet(RequestAuditIndexReadiness.FAILURE_COOLDOWN_NANOS);

                assertEquals(DENIED, store.record(EXECUTION_DETAIL, actor, "tenant-b", digest));
                assertEquals(DENIED, store.record(EXECUTION_TASKS, new ObjectId(), org, digest));
                assertEquals(DENIED, store.record(EXECUTION_TASKS, actor, org, "b".repeat(64)));
                assertEquals(DENIED, store.record(EXECUTION_STREAM, actor, org, "cookie-not-a-digest"));
                assertEquals(0L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(0L, db.getCollection(DELIVERY).countDocuments());

                db.getCollection(CollectionNames.AUTH_SESSIONS).updateOne(eq("_id", digest),
                        new Document("$unset", new Document("authenticationProtocol", "")));
                assertEquals(DENIED, store.record(EXECUTION_DETAIL, actor, org, digest));
                db.getCollection(CollectionNames.AUTH_SESSIONS).updateOne(eq("_id", digest),
                        new Document("$set", new Document("authenticationProtocol", "OIDC_ID_TOKEN_V1")));
                db.getCollection(CollectionNames.USER_ACCOUNTS).updateOne(eq("_id", actor),
                        new Document("$set", new Document("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000002")));
                assertEquals(DENIED, store.record(EXECUTION_DETAIL, actor, org, digest));
                db.getCollection(CollectionNames.USER_ACCOUNTS).updateOne(eq("_id", actor),
                        new Document("$set", new Document("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")));
                assertEquals(COMMITTED, store.record(EXECUTION_DETAIL, actor, org, digest));
                assertEquals(3, indexScans.get(), "one listIndexes for each collection per successful refresh");
                var journal = db.getCollection(JOURNAL).find().first();
                var delivery = db.getCollection(DELIVERY).find().first();
                assertNotNull(journal);
                assertNotNull(delivery);
                assertEquals(Set.of("_id", "eventId", "schemaVersion", "partitionType", "partitionScopeId",
                        "organizationId", "operationEventKey", "operationId", "correlationId", "domain", "action",
                        "source", "producer", "actorKind", "actorRef", "resourceType", "resourceId", "outcome",
                        "occurredAt", "recordedAt"), journal.keySet());
                assertEquals("REQUEST", journal.getString("domain"));
                assertEquals("REQUEST_HANDLER_ADMISSION", journal.getString("action"));
                assertEquals("ACCEPTED", journal.getString("outcome"));
                assertEquals("VERIFIED_ORG", journal.getString("partitionType"));
                assertEquals(org, journal.getString("partitionScopeId"));
                assertEquals(org, journal.getString("organizationId"));
                assertEquals(actor.toHexString(), journal.getString("actorRef"));
                assertEquals("EXECUTION_DETAIL", journal.getString("resourceId"));
                assertEquals("API_ROUTE", journal.getString("resourceType"));
                assertEquals(Date.from(now), journal.getDate("occurredAt"));
                assertEquals(journal.getString("eventId"), delivery.getString("eventId"));
                assertEquals(journal.getString("eventId"), journal.getString("operationId"));
                assertEquals("CANONICAL_PROJECTION", delivery.getString("sinkId"));
                assertEquals("PENDING", delivery.getString("status"));
                assertEquals(org, delivery.getString("partitionScopeId"));
                assertTrue(journal.getString("operationEventKey").matches("[0-9a-f]{64}"));
                assertFalse(journal.toJson().contains(digest));
                assertFalse(delivery.toJson().contains(digest));

                // Verification must not use a stale success after TTL. Only this isolated QA database
                // deliberately changes DDL; production migration requires a drained application.
                db.getCollection(JOURNAL).dropIndex(EVENT_INDEX);
                monotonic.addAndGet(RequestAuditIndexReadiness.TTL_NANOS);
                assertEquals(UNAVAILABLE, store.record(EXECUTION_DETAIL, actor, org, digest));
                assertEquals(4, indexScans.get());
                assertEquals(1L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(1L, db.getCollection(DELIVERY).countDocuments());
                unique(db, JOURNAL, EVENT_INDEX, new Document("partitionType", 1)
                        .append("partitionScopeId", 1).append("operationEventKey", 1));
                monotonic.addAndGet(RequestAuditIndexReadiness.FAILURE_COOLDOWN_NANOS);

                // The real journal insert precedes delivery; the validator rejects the second insert.
                // The complete transaction must roll back, not leave a journal-only record.
                db.runCommand(new Document("collMod", DELIVERY)
                        .append("validator", new Document("status", "BLOCKED"))
                        .append("validationLevel", "strict").append("validationAction", "error"));
                assertEquals(UNAVAILABLE, store.record(ORGANIZATION_AUDIT_LIST, actor, org, digest));
                assertEquals(1L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(1L, db.getCollection(DELIVERY).countDocuments());

                assertEquals(6, indexScans.get()); // second complete refresh after isolated repair
                // A data transaction failure also invalidates the lease for a short cooldown.
                assertEquals(UNAVAILABLE, store.record(EXECUTION_HISTORY, actor, org, digest));
                assertEquals(6, indexScans.get());
                monotonic.addAndGet(RequestAuditIndexReadiness.FAILURE_COOLDOWN_NANOS);
                db.getCollection(CollectionNames.AUTH_SESSIONS).updateOne(eq("_id", digest),
                        new Document("$set", new Document("expiresAt", Date.from(now))));
                assertEquals(DENIED, store.record(EXECUTION_HISTORY, actor, org, digest));
                assertEquals(8, indexScans.get());
                assertEquals(1L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(1L, db.getCollection(DELIVERY).countDocuments());
            } finally {
                db.drop();
            }
        }
    }

    private static void unique(MongoDatabase db, String collection, String name, Document keys) {
        db.getCollection(collection).createIndex(keys, new IndexOptions().name(name).unique(true));
    }
}
