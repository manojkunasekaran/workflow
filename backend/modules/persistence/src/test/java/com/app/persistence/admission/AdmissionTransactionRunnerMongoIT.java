package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.ClientSessionOptions;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.inc;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit isolated CI integration test; the default Surefire naming rules exclude this IT. */
class AdmissionTransactionRunnerMongoIT {
    @Test
    void commitsAndRollsBackThreeRelatedWrites() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"),
                "This IT requires explicit QA opt-in");
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port, "QA fixture loopback port missing");
        assertTrue(port.matches("[0-9]{1,5}"), "Invalid QA fixture port");
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535, "Invalid QA fixture port");
        // Intentionally no arbitrary URI, host, credentials or database from environment.
        ConnectionString uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (MongoClient client = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));

            String name = "wap_qa_admission_java_" + UUID.randomUUID().toString().replace("-", "");
            var database = client.getDatabase(name)
                    .withReadPreference(ReadPreference.primary())
                    .withReadConcern(ReadConcern.MAJORITY)
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                List<String> names = List.of("usage", "executions", "outbox");
                names.forEach(database::createCollection);
                MongoCollection<Document> usage = database.getCollection("usage");
                MongoCollection<Document> executions = database.getCollection("executions");
                MongoCollection<Document> outbox = database.getCollection("outbox");
                var runner = new AdmissionTransactionRunner(client, Clock.systemUTC(),
                        new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(20)));

                // Independent observation deliberately not causally dependent on writer's session.
                try (var observer = client.startSession(ClientSessionOptions.builder()
                        .causallyConsistent(false).build())) {
                    var committed = runner.run((session, instant) -> {
                        usage.insertOne(session, new Document("_id", "accepted").append("count", 1));
                        executions.insertOne(session, new Document("_id", "accepted").append("status", "QUEUED"));
                        outbox.insertOne(session, new Document("_id", "accepted").append("generation", 0));
                        assertEquals(0L, usage.countDocuments(observer, eq("_id", "accepted")));
                        assertEquals(0L, executions.countDocuments(observer, eq("_id", "accepted")));
                        assertEquals(0L, outbox.countDocuments(observer, eq("_id", "accepted")));
                        return "accepted";
                    });
                    assertInstanceOf(AdmissionTransactionRunner.Committed.class, committed);
                    assertEquals("accepted", ((AdmissionTransactionRunner.Committed<?>) committed).value());
                    System.out.println("PASS: real Java driver transaction committed all three related writes");
                    assertEquals(1L, usage.countDocuments(observer, eq("_id", "accepted")));
                    assertEquals(1L, executions.countDocuments(observer, eq("_id", "accepted")));
                    assertEquals(1L, outbox.countDocuments(observer, eq("_id", "accepted")));

                    // A real unique-key violation, after all related provisional changes, must abort.
                    var failed = runner.run((session, instant) -> {
                        assertEquals(1L, usage.updateOne(session, eq("_id", "accepted"), inc("count", 1)).getModifiedCount());
                        executions.insertOne(session, new Document("_id", "rejected").append("status", "QUEUED"));
                        outbox.insertOne(session, new Document("_id", "rejected").append("generation", 0));
                        assertEquals(1, usage.find(observer, eq("_id", "accepted")).first().getInteger("count"));
                        assertEquals(0L, executions.countDocuments(observer, eq("_id", "rejected")));
                        assertEquals(0L, outbox.countDocuments(observer, eq("_id", "rejected")));
                        // Assert the actual server error before letting the runner classify it.
                        try {
                            outbox.insertOne(session, new Document("_id", "accepted").append("generation", 0));
                            fail("Expected server duplicate key error");
                        } catch (MongoException error) {
                            assertEquals(11000, error.getCode());
                            throw error;
                        }
                        return "unreachable";
                    });
                    assertEquals(new AdmissionTransactionRunner.Failed<>(
                            AdmissionTransactionRunner.Failure.DATABASE_OR_CALLBACK_FAILURE), failed);
                    assertEquals(1, usage.find(observer, eq("_id", "accepted")).first().getInteger("count"));
                    assertEquals("QUEUED", executions.find(observer, eq("_id", "accepted")).first().getString("status"));
                    assertEquals(0, outbox.find(observer, eq("_id", "accepted")).first().getInteger("generation"));
                    for (String collection : names) {
                        assertEquals(1L, database.getCollection(collection).countDocuments(observer));
                        assertEquals(0L, database.getCollection(collection).countDocuments(observer, eq("_id", "rejected")));
                    }
                    System.out.println("PASS: real duplicate-key failure rolled back all three related changes");
                }
            } finally {
                database.drop(); // only our random synthetic database; job also destroys its volume
            }
        }
    }
}
