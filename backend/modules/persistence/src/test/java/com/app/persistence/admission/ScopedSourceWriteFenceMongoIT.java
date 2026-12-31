package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

/** Required isolated transaction integration, without staged synthetic authority classes. */
class ScopedSourceWriteFenceMongoIT {
    @Test
    void verifiesReadinessAndConflictsWithIndependentSourceWriter() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (MongoClient reader = MongoClients.create(uri); MongoClient writer = MongoClients.create(uri)) {
            Document hello = reader.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_source_fence_" + UUID.randomUUID().toString().replace("-", "");
            MongoDatabase db = reader.getDatabase(name);
            MongoDatabase other = writer.getDatabase(name);
            ObjectId actor = new ObjectId();
            String org = "synthetic-org";
            var actorScope = ScopedSourceWriteFence.Scope.actor(actor);
            var orgScope = ScopedSourceWriteFence.Scope.organization(org);
            var otherOrg = ScopedSourceWriteFence.Scope.organization("other-org");
            var readerFence = new ScopedSourceWriteFence(reader, name);
            var writerFence = new ScopedSourceWriteFence(writer, name);
            try {
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                db.createCollection("synthetic_source");
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                var sources = db.getCollection("synthetic_source");
                guards.insertMany(List.of(row(actorScope), row(otherOrg)));
                sources.insertOne(new Document("_id", "record").append("publishedVersion", 130));

                // Missing scope fails closed, never auto-creates or modifies any guard.
                try (ClientSession session = begin(reader)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,
                            () -> readerFence.fenceAdmission(session, actor, org));
                    assertFalse(session.hasActiveTransaction());
                }
                assertNull(guards.find(eq("_id", orgScope.guardId())).first());
                assertEquals(0L, serial(db, actorScope));
                guards.insertOne(row(orgScope));
                // BSON Int32 numeric coercion is not permitted as a revision.
                guards.updateOne(eq("_id", orgScope.guardId()), set("authorityRevision", 1));
                try (ClientSession session = begin(reader)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,
                            () -> readerFence.fenceAdmission(session, actor, org));
                    assertFalse(session.hasActiveTransaction());
                }
                assertEquals(0L, serial(db, actorScope));
                guards.updateOne(eq("_id", orgScope.guardId()), set("authorityRevision", 1L));

                // Wrong consistency is not readiness even if previous writes exist.
                try (ClientSession weak = reader.startSession()) {
                    weak.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary())
                        .readConcern(ReadConcern.MAJORITY).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                    sources.updateOne(weak, eq("_id", "record"), set("publishedVersion", 999));
                    assertThrows(ScopedSourceWriteFence.NotReady.class,
                            () -> readerFence.fenceAdmission(weak, actor, org));
                    assertFalse(weak.hasActiveTransaction());
                }
                assertEquals(130, sources.find(eq("_id", "record")).first().getInteger("publishedVersion"));

                // Independent writer updates source and guard after the reader's snapshot.
                try (ClientSession stale = begin(reader); ClientSession mutation = begin(writer)) {
                    assertEquals(130, sources.find(stale, eq("_id", "record")).first().getInteger("publishedVersion"));
                    writerFence.fenceMutation(mutation, List.of(orgScope));
                    assertEquals(1L, other.getCollection("synthetic_source").updateOne(mutation,
                            eq("_id", "record"), set("publishedVersion", 131)).getModifiedCount());
                    mutation.commitTransaction();
                    MongoException conflict = assertThrows(MongoException.class,
                            () -> readerFence.fenceAdmission(stale, actor, org));
                    assertEquals(112, conflict.getCode());
                    assertTrue(conflict.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL));
                }
                // First provisional actor touch was rolled back by the second scope conflict.
                assertEquals(0L, serial(db, actorScope));
                assertEquals(1L, serial(db, orgScope));
                assertEquals(2L, guard(db, orgScope).getLong("authorityRevision"));
                assertEquals(0L, serial(db, otherOrg));
                try (ClientSession fresh = begin(reader)) {
                    assertEquals(131, sources.find(fresh, eq("_id", "record")).first().getInteger("publishedVersion"));
                    readerFence.fenceAdmission(fresh, actor, org);
                    fresh.commitTransaction();
                }
                assertEquals(1L, serial(db, actorScope));
                assertEquals(2L, serial(db, orgScope));
                assertEquals(2L, guard(db, orgScope).getLong("authorityRevision"));
                assertEquals(0L, serial(db, otherOrg));

                // Retired state and max-value counters deny, not roll over or provision.
                guards.updateOne(eq("_id", orgScope.guardId()), set("state", "RETIRED"));
                try (ClientSession session = begin(reader)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,
                            () -> readerFence.fenceAdmission(session, actor, org));
                }
                guards.updateOne(eq("_id", orgScope.guardId()), set("state", "READY"));
                guards.updateOne(eq("_id", orgScope.guardId()), set("serialization", Long.MAX_VALUE));
                try (ClientSession session = begin(reader)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,
                            () -> readerFence.fenceAdmission(session, actor, org));
                }
                assertEquals(1L, serial(db, actorScope));
                assertEquals(Long.MAX_VALUE, serial(db, orgScope));
            } finally {
                db.drop(); // random synthetic database only
            }
        }
    }

    private static ClientSession begin(MongoClient client) {
        ClientSession session = client.startSession();
        session.startTransaction(TransactionOptions.builder()
                .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
                .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
        return session;
    }

    private static Document row(ScopedSourceWriteFence.Scope scope) {
        return new Document("_id", scope.guardId()).append("state", "READY").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }

    private static Document guard(MongoDatabase db, ScopedSourceWriteFence.Scope scope) {
        return db.getCollection(ScopedSourceWriteFence.COLLECTION).find(eq("_id", scope.guardId())).first();
    }

    private static long serial(MongoDatabase db, ScopedSourceWriteFence.Scope scope) {
        return guard(db, scope).getLong("serialization");
    }
}
