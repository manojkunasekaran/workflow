package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.app.persistence.admission.FixtureTerminalStore.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class FixtureTerminalMongoIT {
    @Test
    void finalizeOnlyClosedFixtureAndReleaseSlotAtomically() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_terminal_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
            var admissions = admissions(clientA, name, clock, limits);
            var a = new WorkerLeaseStore(clientA, name, clock, limits, Duration.ofSeconds(5));
            var b = new WorkerLeaseStore(clientB, name, clock, limits, Duration.ofSeconds(5));
            var occurrences = new TaskOccurrenceStore(clientA, name, clock, limits, 16);
            var adapter = new DeterministicFixtureTaskAdapter(occurrences);
            var terminalA = new FixtureTerminalStore(clientA, name, clock, limits);
            var terminalB = new FixtureTerminalStore(clientB, name, clock, limits);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                occurrences.createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                insertGuard(db, "org-a");
                insertGuard(db, "org-b");
                insertGuard(db, "org-c");
                var publisher = new DispatchOutboxStore(db, clock,
                        new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));

                Intent i1 = admitAndDispatch(admissions, publisher, "org-a", "key-1");
                Intent i2 = admitAndDispatch(admissions, publisher, "org-a", "key-2");
                Intent pendingRoot = admitAndDispatch(admissions, publisher, "org-b", "key-3");
                Intent expiredRoot = admitAndDispatch(admissions, publisher, "org-c", "key-4");
                var quotaBefore = snapshot(db, USAGE);
                var lease = a.claimWithTenantConcurrencySlot(i1, "worker-a").orElseThrow();
                assertTrue(b.claimWithTenantConcurrencySlot(i2, "worker-b").isEmpty());
                var plan = new VettedFixturePlan("workflow", "definition", 2, List.of("step-a", "step-b"));
                assertFalse(terminalA.complete(lease));
                assertFalse(terminalA.registerPlan(lease, new VettedFixturePlan("workflow", "definition", 3, List.of("step-a"))));

                // Plan binding is itself write-once and transactionally audited.
                var rootBeforeBinding = root(db, i1);
                long beforeBindingEvents = db.getCollection(JOURNAL).countDocuments();
                rejectAudit(db, "FIXTURE_PLAN_BOUND");
                assertThrows(FixtureTerminalStore.StoreUnavailable.class, () -> terminalA.registerPlan(lease, plan));
                assertEquals(rootBeforeBinding, root(db, i1));
                assertEquals(beforeBindingEvents, db.getCollection(JOURNAL).countDocuments());
                allowAudit(db);
                assertTrue(terminalA.registerPlan(lease, plan));
                assertFalse(terminalA.registerPlan(lease, new VettedFixturePlan("workflow", "definition", 2, List.of("step-a"))));
                assertFalse(terminalA.registerPlan(lease, plan));
                assertFalse(occurrences.prepare(lease, new TaskOccurrenceStore.Occurrence(0, "step-a")));
                assertFalse(adapter.execute(lease, task("org-a", 0, "wrong-step")));
                assertTrue(adapter.execute(lease, task("org-a", 0, "step-a")));
                assertFalse(terminalA.complete(lease)); // immutable plan cannot be shortened to cursor 1
                assertTrue(adapter.execute(lease, task("org-a", 1, "step-b")));
                assertFalse(adapter.execute(lease, task("org-a", 2, "extra")));
                assertFalse(occurrences.prepare(lease, new TaskOccurrenceStore.Occurrence(2, "extra")));

                // Even a completed fixture refuses malformed/stale/foreign proofs and guard/slot corruption.
                Document expectedRoot = root(db, i1);
                var foreign = new WorkerLeaseStore.Lease(new Intent("org-b", i1.executionId(), 0),
                        lease.owner(), lease.fence(), lease.expiresAt());
                assertFalse(terminalA.complete(foreign));
                assertFalse(terminalA.complete(new WorkerLeaseStore.Lease(i1, lease.owner(), 2L, lease.expiresAt())));
                assertFalse(terminalA.complete(new WorkerLeaseStore.Lease(i1, "other-worker", 1L, lease.expiresAt())));
                String rowId = i1.executionId() + ":1";
                db.getCollection(OCCURRENCES).updateOne(eq("_id", rowId), set("fixtureBooleanResult", List.of(true)));
                assertFalse(terminalA.complete(lease));
                db.getCollection(OCCURRENCES).updateOne(eq("_id", rowId), set("fixtureBooleanResult", true));
                db.getCollection(OCCURRENCES).updateOne(eq("_id", rowId), unset("fixtureResultClassification"));
                assertFalse(terminalA.complete(lease));
                db.getCollection(OCCURRENCES).updateOne(eq("_id", rowId), set("fixtureResultClassification",
                        DeterministicFixtureTaskAdapter.CLASSIFICATION));
                db.getCollection(OCCURRENCES).insertOne(new Document("_id", i1.executionId() + ":extra")
                        .append("organizationId", "org-a").append("rootExecutionId", i1.executionId()).append("ordinal", 99L)
                        .append("state", "OUTCOME_UNKNOWN"));
                assertFalse(terminalA.complete(lease));
                db.getCollection(OCCURRENCES).deleteOne(eq("_id", i1.executionId() + ":extra"));
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"), set("concurrencyEpoch", 2L));
                assertFalse(terminalA.complete(lease));
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"), set("concurrencyEpoch", 1L));
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"), set("concurrencyInUse", 0L));
                assertFalse(terminalA.complete(lease));
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"), set("concurrencyInUse", 1L));
                db.getCollection(CONCURRENCY_SLOTS).updateOne(eq("_id", i1.executionId()), set("status", List.of("HELD")));
                assertFalse(terminalA.complete(lease));
                db.getCollection(CONCURRENCY_SLOTS).updateOne(eq("_id", i1.executionId()), set("status", "HELD"));
                assertEquals(expectedRoot, root(db, i1));

                // Exact current expiry token required. Advance clock to renew, then use renewed lease.
                clock.advance(Duration.ofSeconds(1));
                var renewed = a.heartbeat(lease).orElseThrow();
                assertFalse(terminalA.complete(lease));

                // A settled policy revision/cap edit does not discard the held inventory.
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"),
                        combine(set("revision", 2L), set("concurrencyCap", 0L)));
                var beforeRoot = root(db, i1);
                var beforeGuard = guard(db, "org-a");
                var beforeSlot = slot(db, i1);
                long beforeJournal = db.getCollection(JOURNAL).countDocuments();
                long beforeDelivery = db.getCollection(DELIVERY).countDocuments();

                // Actual Mongo validator fails journal after root+slot+guard mutation; all roll back.
                rejectAudit(db, "FIXTURE_TERMINAL_RELEASE");
                assertThrows(FixtureTerminalStore.StoreUnavailable.class, () -> terminalA.complete(renewed));
                assertEquals(beforeRoot, root(db, i1));
                assertEquals(beforeGuard, guard(db, "org-a"));
                assertEquals(beforeSlot, slot(db, i1));
                assertEquals(beforeJournal, db.getCollection(JOURNAL).countDocuments());
                assertEquals(beforeDelivery, db.getCollection(DELIVERY).countDocuments());
                allowAudit(db);

                // Reject actual delivery write as a second rollback proof (earlier audit insert must roll back).
                db.runCommand(new Document("collMod", DELIVERY).append("validator",
                        new Document("status", new Document("$ne", "PENDING"))));
                assertThrows(FixtureTerminalStore.StoreUnavailable.class, () -> terminalA.complete(renewed));
                assertEquals(beforeRoot, root(db, i1));
                assertEquals(beforeGuard, guard(db, "org-a"));
                assertEquals(beforeSlot, slot(db, i1));
                assertEquals(beforeJournal, db.getCollection(JOURNAL).countDocuments());
                assertEquals(beforeDelivery, db.getCollection(DELIVERY).countDocuments());
                db.runCommand(new Document("collMod", DELIVERY).append("validator", new Document()));

                var pool = Executors.newFixedThreadPool(2);
                try {
                    var barrier = new CountDownLatch(2);
                    var first = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return terminalA.complete(renewed);
                    });
                    var second = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return terminalB.complete(renewed);
                    });
                    assertNotEquals(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertFalse(terminalA.complete(renewed));
                assertFalse(a.holdsLease(renewed));
                assertTrue(a.heartbeat(renewed).isEmpty());
                assertEquals(TERMINAL_STATUS, root(db, i1).getString("status"));
                assertEquals(Boolean.FALSE, root(db, i1).getBoolean("concurrencySlotHeld"));
                assertEquals("RELEASED", slot(db, i1).getString("status"));
                assertEquals(2L, slot(db, i1).getLong("releasePolicyRevision"));
                assertEquals(0L, guard(db, "org-a").getLong("concurrencyInUse"));
                assertEquals(beforeJournal + 1, db.getCollection(JOURNAL).countDocuments());
                assertEquals(beforeDelivery + 1, db.getCollection(DELIVERY).countDocuments());
                Document event = db.getCollection(JOURNAL).find(eq("action", "FIXTURE_TERMINAL_RELEASE")).first();
                assertNotNull(event);
                assertEquals("SYNTHETIC_FIXTURE", event.getString("evidenceKind"));
                assertEquals(2, event.getInteger("expectedFixtureSteps"));
                assertEquals(1L, event.getLong("inventoryEpoch"));
                assertEquals("org-a", event.getString("organizationId"));
                assertEquals(event.getString("eventId"), db.getCollection(DELIVERY)
                        .find(eq("_id", event.getString("eventId"))).first().getString("eventId"));
                assertTrue(b.claimWithTenantConcurrencySlot(i2, "worker-b").isEmpty()); // cap stays zero
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"),
                        combine(set("revision", 3L), set("concurrencyCap", 1L)));
                assertTrue(b.claimWithTenantConcurrencySlot(i2, "worker-b").isPresent());
                assertEquals(1L, guard(db, "org-a").getLong("concurrencyInUse"));
                assertEquals(quotaBefore, snapshot(db, USAGE));

                // Unresolved prepared, OUTCOME_UNKNOWN and expired completed proofs retain their slots.
                var pending = a.claimWithTenantConcurrencySlot(pendingRoot, "worker-a").orElseThrow();
                assertTrue(terminalA.registerPlan(pending, plan));
                var pendingTask = task("org-b", 0, "step-a");
                assertTrue(occurrences.prepareFixture(pending, pendingTask));
                assertFalse(terminalA.complete(pending));
                assertTrue(occurrences.markFixtureOutcomeUnknown(pending, pendingTask));
                assertFalse(terminalA.complete(pending));
                assertFalse(adapter.execute(pending, pendingTask));
                var expired = b.claimWithTenantConcurrencySlot(expiredRoot, "worker-b").orElseThrow();
                assertTrue(terminalA.registerPlan(expired, plan));
                assertTrue(adapter.execute(expired, task("org-c", 0, "step-a")));
                assertTrue(adapter.execute(expired, task("org-c", 1, "step-b")));
                clock.advance(Duration.ofSeconds(6));
                assertFalse(terminalA.complete(expired));
                assertFalse(terminalA.complete(pending));
                assertEquals(1L, guard(db, "org-b").getLong("concurrencyInUse"));
                assertEquals(1L, guard(db, "org-c").getLong("concurrencyInUse"));
                assertEquals("HELD", slot(db, pendingRoot).getString("status"));
                assertEquals("HELD", slot(db, expiredRoot).getString("status"));
                assertEquals(1L, db.getCollection(JOURNAL).countDocuments(eq("action", "FIXTURE_TERMINAL_RELEASE")));
                assertEquals(quotaBefore, snapshot(db, USAGE));
                System.out.println("PASS: bound immutable complete classified fixture; stale, malformed, foreign, pending/unknown/expired deny; journal and delivery validators roll back; concurrent terminal exactly one releases slot; cap policy honored, later claim succeeds, quota unchanged; no business completion");
            } finally {
                db.drop();
            }
        }
    }

    private static ManualAdmissionStore admissions(MongoClient client, String db, Clock clock, AdmissionTransactionRunner.Limits limits) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 27);
        return new ManualAdmissionStore(client, db, clock, limits, key, new ManualAdmissionStore.Authorization() {
            public ManualAdmissionStore.Pin resolveNew(ClientSession session, ManualAdmissionStore.Command command) {
                return new ManualAdmissionStore.Pin("definition", 2);
            }
            public boolean canReadExisting(ClientSession session, ManualAdmissionStore.Command command, String rootId,
                                           ManualAdmissionStore.Pin pin) { return true; }
        });
    }
    private static void insertGuard(MongoDatabase db, String org) {
        db.getCollection(GUARDS).insertOne(new Document("_id", org).append("state", "ACTIVE")
                .append("revision", 1L).append("zone", "UTC").append("daily", 10L).append("monthly", 10L)
                .append("testDaily", 0L).append("testMonthly", 0L).append("admissionSequence", 0L)
                .append("concurrencyState", "READY").append("concurrencyEpoch", 1L)
                .append("concurrencyCap", 1L).append("concurrencyInUse", 0L));
    }
    private static Intent admitAndDispatch(ManualAdmissionStore admissions, DispatchOutboxStore publisher, String org, String key) {
        var outcome = admissions.admit(new ManualAdmissionStore.Command(org, "actor", "workflow", null, key));
        assertEquals(ManualAdmissionStore.Decision.ACCEPTED, outcome.decision());
        var intent = new Intent(org, outcome.rootId(), 0L);
        assertTrue(publisher.markSent(publisher.claim(intent, "publisher").orElseThrow(), ConfirmEvidence.POSITIVE_ROUTED));
        return intent;
    }
    private static DeterministicFixtureTaskAdapter.VettedFixtureTask task(String org, long ordinal, String ref) {
        return new DeterministicFixtureTaskAdapter.VettedFixtureTask(org, "workflow", "definition", 2,
                new TaskOccurrenceStore.Occurrence(ordinal, ref));
    }
    private static Document root(MongoDatabase db, Intent intent) { return db.getCollection(ROOTS).find(eq("_id", intent.executionId())).first(); }
    private static Document slot(MongoDatabase db, Intent intent) { return db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", intent.executionId())).first(); }
    private static Document guard(MongoDatabase db, String org) { return db.getCollection(GUARDS).find(eq("_id", org)).first(); }
    private static List<Document> snapshot(MongoDatabase db, String collection) {
        return db.getCollection(collection).find().sort(ascending("_id")).into(new ArrayList<>());
    }
    private static void rejectAudit(MongoDatabase db, String action) {
        assertEquals(1.0, ((Number) db.runCommand(new Document("collMod", JOURNAL)
                .append("validator", new Document("action", new Document("$ne", action)))).get("ok")).doubleValue());
    }
    private static void allowAudit(MongoDatabase db) {
        assertEquals(1.0, ((Number) db.runCommand(new Document("collMod", JOURNAL)
                .append("validator", new Document())).get("ok")).doubleValue());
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
