package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class WorkerConcurrencySlotsMongoIT {
    @Test
    void slotsFenceConcurrentClaimsAndRollbackWithWorkerAudit() throws Exception {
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
            String name = "wap_qa_slots_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 27);
            var admissions = new ManualAdmissionStore(clientA, name, clock, limits, key,
                    new ManualAdmissionStore.Authorization() {
                        public ManualAdmissionStore.Pin resolveNew(ClientSession session, ManualAdmissionStore.Command command) {
                            return new ManualAdmissionStore.Pin("definition", 1);
                        }
                        public boolean canReadExisting(ClientSession session, ManualAdmissionStore.Command command,
                                                       String rootId, ManualAdmissionStore.Pin pin) { return true; }
                    });
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                // Fresh isolated inventory is verified empty; the READY marker is synthetic.
                assertEquals(0L, db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                insertGuard(db, "org-a", 1L);
                insertGuard(db, "org-b", 2L);
                insertGuard(db, "org-zero", 0L);
                var publisher = new DispatchOutboxStore(db, clock,
                        new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                Intent a1 = admitAndDispatch(admissions, publisher, "org-a", "key-a1");
                Intent a2 = admitAndDispatch(admissions, publisher, "org-a", "key-a2");
                Intent b1 = admitAndDispatch(admissions, publisher, "org-b", "key-b1");
                Intent b2 = admitAndDispatch(admissions, publisher, "org-b", "key-b2");
                Intent zero = admitAndDispatch(admissions, publisher, "org-zero", "key-zero");
                List<Document> quotaBefore = db.getCollection(USAGE).find().sort(ascending("_id")).into(new java.util.ArrayList<>());
                var a = new WorkerLeaseStore(clientA, name, clock, limits, Duration.ofSeconds(5));
                var b = new WorkerLeaseStore(clientB, name, clock, limits, Duration.ofSeconds(5));
                var pool = Executors.newFixedThreadPool(2);
                WorkerLeaseStore.Lease first;
                try {
                    var barrier = new CountDownLatch(2);
                    var left = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return a.claimWithTenantConcurrencySlot(a1, "worker-a");
                    });
                    var right = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return b.claimWithTenantConcurrencySlot(a2, "worker-b");
                    });
                    Optional<WorkerLeaseStore.Lease> l = left.get(20, TimeUnit.SECONDS);
                    Optional<WorkerLeaseStore.Lease> r = right.get(20, TimeUnit.SECONDS);
                    assertNotEquals(l.isPresent(), r.isPresent());
                    first = l.orElseGet(r::orElseThrow);
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
                }

                Intent loser = first.intent().equals(a1) ? a2 : a1;
                assertHeld(db, first);
                assertEquals(1L, guard(db, "org-a").getLong("concurrencyInUse"));
                assertEquals(1L, db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                assertPristine(db, loser);
                assertTrue(b.claimWithTenantConcurrencySlot(first.intent(), "worker-b").isEmpty());
                assertTrue(b.claimWithTenantConcurrencySlot(loser, "worker-b").isEmpty());
                assertTrue(b.claim(loser, "legacy-fixture").isEmpty());
                assertTrue(b.claimWithTenantConcurrencySlot(new Intent("org-b", loser.executionId(), 0), "worker-b").isEmpty());
                assertTrue(b.claimWithTenantConcurrencySlot(zero, "worker-b").isEmpty());
                assertTrue(b.claim(zero, "legacy-fixture").isEmpty());
                assertPristine(db, zero);

                WorkerLeaseStore.Lease other = b.claimWithTenantConcurrencySlot(b1, "worker-b").orElseThrow();
                assertHeld(db, other);
                assertEquals(1L, guard(db, "org-b").getLong("concurrencyInUse"));
                assertEquals(2L, db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                assertEquals(7L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(7L, db.getCollection(DELIVERY).countDocuments());

                // Settled cap lowering changes policy revision; count and inventory epoch are preserved.
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"),
                        new Document("$set", new Document("revision", 2L).append("concurrencyCap", 0L)));
                assertEquals(1L, guard(db, "org-a").getLong("concurrencyInUse"));
                assertEquals(1L, guard(db, "org-a").getLong("concurrencyEpoch"));
                assertTrue(a.claimWithTenantConcurrencySlot(loser, "worker-a").isEmpty());
                clock.advance(Duration.ofSeconds(6));
                assertFalse(a.holdsLease(first));
                assertFalse(b.holdsLease(other));
                assertTrue(a.claimWithTenantConcurrencySlot(first.intent(), "worker-a").isEmpty());
                assertHeld(db, first);
                assertHeld(db, other);
                assertEquals(1L, guard(db, "org-a").getLong("concurrencyInUse"));
                assertPristine(db, loser);
                System.out.println("PASS: distinct admitted roots race at tenant cap one, duplicate and legacy deny, independent tenant succeeds, cap zero and lowered cap retain slots after expiry");

                // The _id is the established org key, but an optional redundant org must agree.
                for (Object invalidTenant : List.of("foreign", List.of("org-b"), List.of("org-b", "foreign"), 7)) {
                    db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("organizationId", invalidTenant));
                    assertTrue(b.claimWithTenantConcurrencySlot(b2, "worker-b").isEmpty());
                    assertPristine(db, b2);
                    assertEquals(1L, guard(db, "org-b").getLong("concurrencyInUse"));
                }
                db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("organizationId", null));
                assertTrue(b.claimWithTenantConcurrencySlot(b2, "worker-b").isEmpty());
                assertPristine(db, b2);
                db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("organizationId", "org-b"));

                // Wrong BSON type, exhausted policy revision or unfinished inventory never grants a slot.
                for (Object invalidRevision : List.of(1, List.of(1L), 0L, -1L, Long.MAX_VALUE)) {
                    db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("revision", invalidRevision));
                    assertTrue(b.claimWithTenantConcurrencySlot(b2, "worker-b").isEmpty());
                    assertPristine(db, b2);
                    assertEquals(1L, guard(db, "org-b").getLong("concurrencyInUse"));
                }
                db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("revision", 1L));
                for (Object invalid : List.of(2, List.of(2L), -1L)) {
                    db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("concurrencyCap", invalid));
                    assertTrue(b.claimWithTenantConcurrencySlot(b2, "worker-b").isEmpty());
                    assertPristine(db, b2);
                }
                db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("concurrencyCap", 2L));
                db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("concurrencyState", "BUILDING"));
                assertTrue(b.claimWithTenantConcurrencySlot(b2, "worker-b").isEmpty());
                db.getCollection(GUARDS).updateOne(eq("_id", "org-b"), set("concurrencyState", "READY"));
                // A mismatched pre-existing inventory row is not overwritten or charged.
                Document conflict = new Document("_id", b2.executionId()).append("organizationId", "foreign");
                db.getCollection(CONCURRENCY_SLOTS).insertOne(conflict);
                assertTrue(b.claimWithTenantConcurrencySlot(b2, "worker-b").isEmpty());
                assertEquals(conflict, db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", b2.executionId())).first());
                assertEquals(1L, guard(db, "org-b").getLong("concurrencyInUse"));
                db.getCollection(CONCURRENCY_SLOTS).deleteOne(eq("_id", b2.executionId())); // isolated synthetic row only

                Document rootBefore = root(db, b2);
                Document guardBefore = guard(db, "org-b");
                long journalBefore = db.getCollection(JOURNAL).countDocuments();
                long deliveryBefore = db.getCollection(DELIVERY).countDocuments();
                // Real server validator rejects the worker journal after guard, slot and root mutation.
                assertEquals(1.0, ((Number) db.runCommand(new Document("collMod", JOURNAL)
                        .append("validator", new Document("action", new Document("$ne", "WORKER_CLAIM"))))
                        .get("ok")).doubleValue());
                assertThrows(WorkerLeaseStore.StoreUnavailable.class,
                        () -> b.claimWithTenantConcurrencySlot(b2, "worker-b"));
                assertEquals(rootBefore, root(db, b2));
                assertEquals(guardBefore, guard(db, "org-b"));
                assertEquals(journalBefore, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveryBefore, db.getCollection(DELIVERY).countDocuments());
                assertNull(db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", b2.executionId())).first());
                assertEquals(2L, db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                assertEquals(1.0, ((Number) db.runCommand(new Document("collMod", JOURNAL)
                        .append("validator", new Document())).get("ok")).doubleValue());

                WorkerLeaseStore.Lease third = b.claimWithTenantConcurrencySlot(b2, "worker-b").orElseThrow();
                assertHeld(db, third);
                assertEquals(2L, guard(db, "org-b").getLong("concurrencyInUse"));
                assertEquals(1L, guard(db, "org-a").getLong("concurrencyInUse"));
                assertEquals(0L, guard(db, "org-zero").getLong("concurrencyInUse"));
                assertEquals(3L, db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                assertEquals(5L, db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(8L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(8L, db.getCollection(DELIVERY).countDocuments());
                assertEquals(quotaBefore, db.getCollection(USAGE).find().sort(ascending("_id")).into(new java.util.ArrayList<>()));
                System.out.println("PASS: malformed tenant/revision/cap and conflicting inventory deny, real server audit rejection rolls guard/slot/root/delivery back, subsequent repaired attempt gets one slot with unchanged quota buckets");
            } finally {
                db.drop();
            }
        }
    }

    private static void insertGuard(MongoDatabase db, String org, long cap) {
        db.getCollection(GUARDS).insertOne(new Document("_id", org).append("state", "ACTIVE")
                .append("revision", 1L).append("zone", "UTC").append("daily", 10L).append("monthly", 10L)
                .append("testDaily", 0L).append("testMonthly", 0L).append("admissionSequence", 0L)
                .append("concurrencyState", "READY").append("concurrencyEpoch", 1L)
                .append("concurrencyCap", cap).append("concurrencyInUse", 0L));
    }

    private static Intent admitAndDispatch(ManualAdmissionStore admissions, DispatchOutboxStore publisher,
                                          String org, String key) {
        var result = admissions.admit(new ManualAdmissionStore.Command(org, "actor", "workflow", null, key));
        assertEquals(ManualAdmissionStore.Decision.ACCEPTED, result.decision());
        Intent intent = new Intent(org, result.rootId(), 0);
        var lease = publisher.claim(intent, "publisher").orElseThrow();
        assertTrue(publisher.markSent(lease, ConfirmEvidence.POSITIVE_ROUTED));
        return intent;
    }

    private static Document guard(MongoDatabase db, String org) {
        return db.getCollection(GUARDS).find(eq("_id", org)).first();
    }

    private static Document root(MongoDatabase db, Intent intent) {
        return db.getCollection(ROOTS).find(eq("_id", intent.executionId())).first();
    }

    private static void assertPristine(MongoDatabase db, Intent intent) {
        Document root = root(db, intent);
        assertEquals("QUEUED", root.getString("status"));
        assertEquals(0L, root.getLong("workerFence"));
        assertFalse(root.containsKey("workerOwner"));
        assertFalse(root.containsKey("concurrencySlotHeld"));
        assertFalse(root.containsKey("concurrencySlotEpoch"));
    }

    private static void assertHeld(MongoDatabase db, WorkerLeaseStore.Lease lease) {
        Document root = root(db, lease.intent());
        Document slot = db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", lease.intent().executionId())).first();
        assertEquals("RUNNING", root.getString("status"));
        assertEquals(Boolean.TRUE, root.getBoolean("concurrencySlotHeld"));
        assertEquals(1L, root.getLong("concurrencySlotEpoch"));
        assertEquals(lease.fence(), root.getLong("workerFence"));
        assertEquals(lease.intent().organizationId(), slot.getString("organizationId"));
        assertEquals(lease.intent().executionId(), slot.getString("rootExecutionId"));
        assertEquals("HELD", slot.getString("status"));
        assertEquals(1L, slot.getLong("inventoryEpoch"));
        assertEquals(lease.fence(), slot.getLong("workerFence"));
        assertEquals(0L, slot.getLong("wakeGeneration"));
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;
        MutableClock(Instant start) { millis = new AtomicLong(start.toEpochMilli()); }
        void advance(Duration value) { millis.addAndGet(value.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException();
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    }
}
