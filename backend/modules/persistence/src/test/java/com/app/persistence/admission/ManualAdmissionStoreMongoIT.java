package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.ClientSession;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Indexes.ascending;
import static org.junit.jupiter.api.Assertions.*;

class ManualAdmissionStoreMongoIT {
    @Test
    void realTransactionContentionReplayAndRollback() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_admission_store_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            AtomicInteger latest = new AtomicInteger(1);
            AtomicInteger resolutions = new AtomicInteger();
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 17); // synthetic-only key
            var store = new ManualAdmissionStore(client, name,
                    Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(100, 3, Duration.ofSeconds(30)), key,
                    new Authorization() {
                        public Pin resolveNew(ClientSession session, Command command) {
                            resolutions.incrementAndGet();
                            if ("forbidden".equals(command.actorRef())) return null;
                            return new Pin("definition-" + latest.get(), latest.get());
                        }
                        public boolean canReadExisting(ClientSession session, Command command, String rootId, Pin pin) {
                            return latest.get() != 99; // synthetic verified authority revocation
                        }
                    });
            try {
                store.createSchemaForVerifiedEmptyFixture();
                assertEquals(Decision.UNAVAILABLE, store.admit(command("missing", "a")).decision());
                db.getCollection(GUARDS).insertOne(guard("badSequence", 1000L, 1000L).append("admissionSequence", Long.MAX_VALUE));
                assertEquals(Decision.UNAVAILABLE, store.admit(command("badSequence", "a")).decision());
                assertEquals(0L, db.getCollection(ADMISSIONS).countDocuments());
                db.getCollection(GUARDS).insertOne(guard("orgA", 1000L, 1000L));
                assertEquals(Decision.DENIED, store.admit(new Command("orgA", "forbidden", "workflow", null, "x")).decision());

                // Both concurrently submitted identical keys must return the same accepted root.
                var pool = Executors.newFixedThreadPool(4);
                try {
                    var duplicates = pool.invokeAll(List.<Callable<Outcome>>of(
                            () -> retryUnavailable(store, command("orgA", "shared")),
                            () -> retryUnavailable(store, command("orgA", "shared"))), 60, TimeUnit.SECONDS);
                    Outcome first = duplicates.get(0).get();
                    Outcome second = duplicates.get(1).get();
                    assertEquals(first.rootId(), second.rootId());
                    assertTrue(List.of(Decision.ACCEPTED, Decision.REPLAYED).contains(first.decision()));
                    assertTrue(List.of(Decision.ACCEPTED, Decision.REPLAYED).contains(second.decision()));
                    assertTrue(List.of(first.decision(), second.decision()).contains(Decision.REPLAYED));
                    assertEquals(1, db.getCollection(ADMISSIONS).countDocuments());
                    int before = resolutions.get();
                    latest.set(2);
                    var replay = store.admit(command("orgA", "shared"));
                    assertEquals(Decision.REPLAYED, replay.decision());
                    assertEquals(1, replay.version());
                    assertEquals(before, resolutions.get());
                    assertEquals(Decision.CONFLICT, store.admit(new Command("orgA","actor","workflow",2,"shared")).decision());
                    latest.set(99);
                    assertEquals(Decision.DENIED, store.admit(command("orgA", "shared")).decision());
                    latest.set(2);

                    // One already accepted plus 1000 distinct contenders: exactly 999 more accepted.
                    List<Callable<Outcome>> tasks = new ArrayList<>();
                    for (int i = 0; i < 1000; i++) {
                        final String id = "run-" + i;
                        tasks.add(() -> retryUnavailable(store, command("orgA", id)));
                    }
                    var results = pool.invokeAll(tasks, 240, TimeUnit.SECONDS);
                    int accepted = 0, denied = 0;
                    for (var future : results) {
                        Outcome result = future.get();
                        if (result.decision() == Decision.ACCEPTED || result.decision() == Decision.REPLAYED) accepted++;
                        else if (result.decision() == Decision.DAILY_QUOTA) denied++;
                        else fail("Unexpected admission result " + result.decision());
                    }
                    assertEquals(999, accepted);
                    assertEquals(1, denied);
                    assertEquals(1000L, db.getCollection(GUARDS).find(eq("_id","orgA")).first().getLong("admissionSequence"));
                    for (String collection : List.of(ADMISSIONS, ROOTS, OUTBOX, JOURNAL, DELIVERY))
                        assertEquals(1000L, db.getCollection(collection).countDocuments());
                    assertEquals(2L, db.getCollection(USAGE).countDocuments());
                    for (Document bucket : db.getCollection(USAGE).find()) assertEquals(1000L, bucket.getLong("count"));
                    assertEquals(1000L, db.getCollection(OUTBOX).countDocuments(eq("wakeGeneration",0L)));
                    System.out.println("PASS: 1001 distinct attempts (four workers) for 1000 slots; exactly 1000 durable accepted roots; replay uncharged");
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
                }

                // Cap edits do not restart counters; org and digest namespaces are independent.
                db.getCollection(GUARDS).updateOne(eq("_id","orgA"), combine(set("revision",2L),set("daily",1001L)));
                assertEquals(Decision.MONTHLY_QUOTA, store.admit(command("orgA","extra")).decision());
                db.getCollection(GUARDS).insertOne(guard("orgB", 2L, 2L));
                var other = store.admit(command("orgB","shared"));
                assertEquals(Decision.ACCEPTED, other.decision());
                assertNotEquals(store.admit(command("orgA","shared")).rootId(), other.rootId());

                // Force a genuine server validation failure at the journal insert, after
                // guard + counters + accepted row + root were provisionally changed.
                db.runCommand(new Document("collMod", JOURNAL).append("validator",
                        new Document("organizationId", new Document("$ne", "orgB"))));
                assertEquals(Decision.UNAVAILABLE, store.admit(command("orgB","rollback")).decision());
                assertEquals(1L, db.getCollection(GUARDS).find(eq("_id","orgB")).first().getLong("admissionSequence"));
                for (String collection : List.of(ADMISSIONS, ROOTS, OUTBOX, JOURNAL))
                    assertEquals(1L, db.getCollection(collection).countDocuments(eq("organizationId", "orgB")));
                assertEquals(1L, db.getCollection(DELIVERY).countDocuments(eq("partitionScopeId", "orgB")));
                for (Document bucket : db.getCollection(USAGE).find(eq("scopeId","orgB")))
                    assertEquals(1L, bucket.getLong("count"));
                System.out.println("PASS: real server journal validation failure rolls back guard, usage, ledger and execution");
            } finally {
                db.drop();
            }
        }
    }
    private static Document guard(String org, long daily, long monthly) {
        return new Document("_id", org).append("state","ACTIVE").append("revision",1L)
                .append("zone","UTC").append("daily",daily).append("monthly",monthly)
                .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L);
    }
    private static Command command(String org, String key) {
        return new Command(org, "actor", "workflow", null, key);
    }
    private static Outcome retryUnavailable(ManualAdmissionStore store, Command command) throws InterruptedException {
        Outcome result = store.admit(command);
        for (int n = 0; n < 3 && result.decision() == Decision.UNAVAILABLE; n++) {
            Thread.sleep(10L * (n+1)); // client explicitly retries the very same key
            result = store.admit(command);
        }
        return result;
    }
}
