package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.OUTBOX;
import static com.app.persistence.admission.ManualAdmissionStore.ROOTS;
import static com.app.persistence.admission.ManualAdmissionStore.GUARDS;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class DispatchOutboxStoreMongoIT {
    @Test
    void twoClientsClaimAndFenceSameGenerationWithoutMutatingRoot() throws Exception {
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
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_dispatch_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 19);
            var admissions = new ManualAdmissionStore(clientA, name, clock,
                    new AdmissionTransactionRunner.Limits(5, 3, Duration.ofSeconds(20)), key,
                    new ManualAdmissionStore.Authorization() {
                        public ManualAdmissionStore.Pin resolveNew(ClientSession session, ManualAdmissionStore.Command command) {
                            return new ManualAdmissionStore.Pin("definition", 1);
                        }
                        public boolean canReadExisting(ClientSession session, ManualAdmissionStore.Command command,
                                                       String rootId, ManualAdmissionStore.Pin pin) { return true; }
                    });
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                var limits = new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4));
                var a = new DispatchOutboxStore(db, clock, limits);
                var b = new DispatchOutboxStore(clientB.getDatabase(name), clock, limits);
                a.createClaimIndexesForFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",2L).append("monthly",2L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var admission = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admission.decision());
                String root = admission.rootId();
                Intent intent = new Intent("org", root, 0);
                Document originalRoot = db.getCollection(ROOTS).find(eq("_id", root)).first();
                assertNotNull(originalRoot);
                assertTrue(b.claim(new Intent("foreign", root, 0), "publisherB").isEmpty());
                assertTrue(b.claim(new Intent("org", root, 1), "publisherB").isEmpty());

                var pool = Executors.newFixedThreadPool(2);
                Lease first;
                try {
                    var barrier = new CountDownLatch(2);
                    var one = pool.submit((Callable<java.util.Optional<Lease>>) () -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return a.claim(intent, "publisherA");
                    });
                    var two = pool.submit((Callable<java.util.Optional<Lease>>) () -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return b.claim(intent, "publisherB");
                    });
                    var left = one.get(10, TimeUnit.SECONDS);
                    var right = two.get(10, TimeUnit.SECONDS);
                    assertNotEquals(left.isPresent(), right.isPresent());
                    first = left.orElseGet(right::orElseThrow);
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
                }
                assertEquals(1L, first.fence());
                assertEquals(1L, first.attempt());
                assertTrue(b.claim(intent, "publisherC").isEmpty());
                clock.advance(Duration.ofSeconds(2)); // exact boundary: old owner no longer active
                assertFalse(a.markSent(first, ConfirmEvidence.POSITIVE_ROUTED));
                assertFalse(a.recordFailure(first, FailureReason.NACK));
                Lease takeover = b.claim(intent, first.owner()).orElseThrow(); // even reused owner ID needs newer fence
                assertEquals(2L, takeover.fence());
                assertEquals(2L, takeover.attempt());
                assertFalse(a.markSent(first, ConfirmEvidence.POSITIVE_ROUTED));
                assertFalse(a.recordFailure(first, FailureReason.AMBIGUOUS_CONFIRM));
                assertTrue(b.recordFailure(takeover, FailureReason.UNROUTABLE));
                Document pending = db.getCollection(OUTBOX).find(eq("_id", root + ":0")).first();
                assertEquals("PENDING", pending.getString("status"));
                assertEquals("UNROUTABLE", pending.getString("lastReason"));
                Instant due = pending.getDate("dueAt").toInstant();
                long delay = Duration.between(clock.instant(), due).toMillis();
                assertTrue(delay >= 1000 && delay <= 2000);
                assertTrue(a.claim(intent, "publisherA").isEmpty());
                clock.advance(Duration.ofMillis(delay));
                Lease third = a.claim(intent, "publisherA").orElseThrow();
                assertEquals(3L, third.fence());
                assertEquals(3L, third.attempt());
                assertFalse(b.quarantineExhausted(intent)); // cannot steal live last attempt
                // This is synthetic caller evidence, NOT a real Rabbit confirmation test.
                assertTrue(a.markSent(third, ConfirmEvidence.POSITIVE_ROUTED));
                assertFalse(a.markSent(third, ConfirmEvidence.POSITIVE_ROUTED));
                assertTrue(b.claim(intent, "publisherB").isEmpty());
                Document sent = db.getCollection(OUTBOX).find(eq("_id", root + ":0")).first();
                assertEquals("SENT", sent.getString("status"));
                assertEquals(3L, sent.getLong("publisherFence"));
                assertEquals(0L, sent.getLong("wakeGeneration"));
                assertEquals(1L, db.getCollection(OUTBOX).countDocuments(eq("executionId", root)));
                assertEquals(originalRoot, db.getCollection(ROOTS).find(eq("_id", root)).first());

                // Independent fixture rows exercise bounded exhaustion, terminal and malformed cases.
                db.getCollection(OUTBOX).insertOne(row("exhausted", clock.instant(), 2L, 2L));
                Intent exhausted = new Intent("org", "exhausted", 0);
                Lease last = b.claim(exhausted, "publisherB").orElseThrow();
                assertTrue(b.recordFailure(last, FailureReason.AMBIGUOUS_CONFIRM));
                assertEquals("QUARANTINED", db.getCollection(OUTBOX).find(eq("_id","exhausted:0")).first().getString("status"));
                assertTrue(a.claim(exhausted,"publisherA").isEmpty());

                db.getCollection(OUTBOX).insertOne(row("dead", clock.instant(), 2L, 2L));
                Intent dead = new Intent("org","dead",0);
                Lease deadLast = a.claim(dead,"publisherA").orElseThrow();
                clock.advance(Duration.ofSeconds(2));
                assertTrue(b.claim(dead,"publisherB").isEmpty());
                assertTrue(b.quarantineExhausted(dead));
                assertFalse(a.markSent(deadLast,ConfirmEvidence.POSITIVE_ROUTED));

                db.getCollection(OUTBOX).insertOne(row("overflow", clock.instant(),0L,Long.MAX_VALUE));
                Intent overflow = new Intent("org","overflow",0);
                assertTrue(b.claim(overflow,"publisherB").isEmpty());
                assertTrue(b.quarantineExhausted(overflow));
                db.getCollection(OUTBOX).insertOne(row("malformed",clock.instant(),0L,0L).append("attempts",0));
                assertTrue(b.claim(new Intent("org","malformed",0),"publisherB").isEmpty());

                // Structurally valid wake intents are not authority: this generation-zero slice
                // has no atomic WAIT transition or resume claim. Test actual persisted rows, not missing rows.
                var wake = new Intent("org", root, 1);
                Document pendingWake = row(root, clock.instant(), 0L, 0L)
                        .append("_id",root + ":1").append("wakeGeneration",1L);
                db.getCollection(OUTBOX).insertOne(pendingWake);
                assertTrue(b.claim(wake,"publisherB").isEmpty(),"Unsupported later generation must not claim a due row");
                assertEquals(pendingWake,db.getCollection(OUTBOX).find(eq("_id",root + ":1")).first());
                var heldWake = new Intent("org",root,2);
                Instant expiry = clock.instant().plusSeconds(30);
                Document liveWake = row(root,clock.instant(),1L,1L)
                        .append("_id",root + ":2").append("wakeGeneration",2L)
                        .append("status","LEASED").append("publisherOwner","publisherB")
                        .append("leaseUntil",Date.from(expiry));
                db.getCollection(OUTBOX).insertOne(liveWake);
                Lease fabricatedLaterLease = new Lease(heldWake,"publisherB",1L,1L,expiry);
                assertFalse(b.holdsLease(fabricatedLaterLease));
                var calls = new java.util.concurrent.atomic.AtomicInteger();
                var publisher = new DispatchLeasePublisher(b,(envelope,wait) -> {
                    calls.incrementAndGet();
                    return com.app.common.model.dispatch.DispatchPublishPort.Result.ROUTED;
                },clock);
                assertEquals(DispatchLeasePublisher.Outcome.STALE,publisher.publish(fabricatedLaterLease,Duration.ofSeconds(1)));
                assertEquals(0,calls.get());
                assertFalse(b.markSent(fabricatedLaterLease,ConfirmEvidence.POSITIVE_ROUTED));
                assertFalse(b.recordFailure(fabricatedLaterLease,FailureReason.AMBIGUOUS_CONFIRM));
                assertEquals(liveWake,db.getCollection(OUTBOX).find(eq("_id",root + ":2")).first());
                var exhaustedWake = new Intent("org",root,3);
                Document exhaustedLater = row(root,clock.instant(),3L,3L)
                        .append("_id",root + ":3").append("wakeGeneration",3L);
                db.getCollection(OUTBOX).insertOne(exhaustedLater);
                assertFalse(b.quarantineExhausted(exhaustedWake));
                assertEquals(exhaustedLater,db.getCollection(OUTBOX).find(eq("_id",root + ":3")).first());
                assertEquals(originalRoot,db.getCollection(ROOTS).find(eq("_id",root)).first());
                System.out.println("PASS: persisted positive generation due/live/exhausted rows never gain ownership or send; root and rows unchanged");
                System.out.println("PASS: two independent Mongo clients, one initial lease; exact expiry takeover fences stale owner; same-generation retry and terminal/quarantine; root unchanged");
            } finally {
                db.drop();
            }
        }
    }
    private static Document row(String root, Instant due, long attempts, long fence) {
        return new Document("_id",root+":0").append("schemaVersion",1)
                .append("organizationId","org").append("executionId",root).append("wakeGeneration",0L)
                .append("status","PENDING").append("dueAt",Date.from(due)).append("attempts",attempts)
                .append("publisherFence",fence);
    }
    private static final class MutableClock extends Clock {
        private final AtomicLong milliseconds;
        MutableClock(Instant start) { milliseconds = new AtomicLong(start.toEpochMilli()); }
        void advance(Duration duration) { milliseconds.addAndGet(duration.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException(); return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(milliseconds.get()); }
    }
}
