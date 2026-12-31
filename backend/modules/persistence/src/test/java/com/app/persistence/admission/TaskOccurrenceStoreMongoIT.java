package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.*;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class TaskOccurrenceStoreMongoIT {
    @Test
    void fencedOccurrenceAndAuditMoveTogetherWithoutReplayAuthority() throws Exception {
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
            String name = "wap_qa_task_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 19);
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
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
                var a = new TaskOccurrenceStore(clientA, name, clock, limits, 2);
                var b = new TaskOccurrenceStore(clientB, name, clock, limits, 2);
                a.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",3L).append("monthly",3L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var workers = new WorkerLeaseStore(clientA, name, clock, limits, Duration.ofSeconds(5));
                var publisher = new DispatchOutboxStore(db,clock,new DispatchOutboxStore.Limits(
                        3,Duration.ofSeconds(2),Duration.ofSeconds(1),Duration.ofSeconds(4)));
                var admitted = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"first"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admitted.decision());
                String rootId = admitted.rootId();
                Intent intent = new Intent("org",rootId,0);
                assertTrue(publisher.markSent(publisher.claim(intent,"publisher").orElseThrow(),ConfirmEvidence.POSITIVE_ROUTED));
                var lease = workers.claim(intent,"workerA").orElseThrow();
                var first = new Occurrence(0,"taskA");
                var second = new Occurrence(1,"taskA"); // same graph node, distinct occurrence
                assertFalse(b.prepare(lease,second));
                assertFalse(b.prepare(lease,new Occurrence(2,"taskB")));
                assertFalse(b.commitResult(lease,first));
                assertFalse(b.markOutcomeUnknown(lease,first));
                var foreign = new WorkerLeaseStore.Lease(new Intent("foreign",rootId,0),
                        lease.owner(),lease.fence(),lease.expiresAt());
                assertFalse(b.prepare(foreign,first));

                Document pristine = db.getCollection(ROOTS).find(eq("_id",rootId)).first();
                db.runCommand(new Document("collMod", JOURNAL).append("validator",
                        new Document("action", new Document("$ne", "TASK_PREPARED"))));
                assertThrows(TaskOccurrenceStore.StoreUnavailable.class, () -> a.prepare(lease,first));
                assertEquals(pristine, db.getCollection(ROOTS).find(eq("_id",rootId)).first());
                assertEquals(0L, db.getCollection(OCCURRENCES).countDocuments());
                assertEquals(2L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(2L, db.getCollection(DELIVERY).countDocuments());
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));

                var pool = Executors.newFixedThreadPool(2);
                try {
                    var barrier = new CountDownLatch(2);
                    var one = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5,TimeUnit.SECONDS));
                        return a.prepare(lease,first);
                    });
                    var two = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5,TimeUnit.SECONDS));
                        return b.prepare(lease,first);
                    });
                    assertNotEquals(one.get(20,TimeUnit.SECONDS),two.get(20,TimeUnit.SECONDS));
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
                }
                String firstId = rootId + ":0";
                assertEquals(1, db.getCollection(OCCURRENCES).countDocuments());
                Document prepared = db.getCollection(OCCURRENCES).find(eq("_id",firstId)).first();
                assertNotNull(prepared);
                assertEquals("PREPARED", prepared.getString("state"));
                assertEquals(0L, prepared.getLong("ordinal"));
                assertEquals("definition", prepared.getString("workflowDefinitionId"));
                assertEquals(1, prepared.getInteger("workflowVersion"));
                assertEquals("workerA", prepared.getString("workerOwner"));
                assertEquals(1L, prepared.getLong("workerFence"));
                assertEquals(0L, prepared.getLong("wakeGeneration"));
                assertFalse(prepared.containsKey("payload"));
                assertFalse(a.prepare(lease,first)); // existing PREPARED never grants authority
                assertFalse(a.prepare(lease,second));
                assertFalse(a.commitResult(lease,new Occurrence(0,"other")));
                assertFalse(a.commitResult(foreign,first));
                assertEquals(3L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(3L, db.getCollection(DELIVERY).countDocuments());

                clock.advance(Duration.ofSeconds(1));
                var renewed = workers.heartbeat(lease).orElseThrow();
                assertFalse(b.commitResult(lease,first)); // stale prior expiry token
                assertFalse(b.commitResult(new WorkerLeaseStore.Lease(intent,"other",1L,renewed.expiresAt()),first));
                assertFalse(b.commitResult(new WorkerLeaseStore.Lease(intent,renewed.owner(),2L,renewed.expiresAt()),first));
                Document rootBefore = db.getCollection(ROOTS).find(eq("_id",rootId)).first();

                // Actual journal validation fails after both provisional root and attempt mutations.
                assertEquals(1.0,((Number)db.runCommand(new Document("collMod",JOURNAL)
                        .append("validator",new Document("action",new Document("$ne","TASK_RESULT_COMMITTED"))))
                        .get("ok")).doubleValue());
                assertThrows(TaskOccurrenceStore.StoreUnavailable.class,()->b.commitResult(renewed,first));
                assertEquals(rootBefore, db.getCollection(ROOTS).find(eq("_id",rootId)).first());
                assertEquals(prepared, db.getCollection(OCCURRENCES).find(eq("_id",firstId)).first());
                assertEquals(3L, db.getCollection(JOURNAL).countDocuments());
                assertEquals(3L, db.getCollection(DELIVERY).countDocuments());
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));

                assertTrue(a.commitResult(renewed,first));
                assertFalse(b.commitResult(renewed,first));
                assertFalse(b.prepare(renewed,first));
                Document committed = db.getCollection(OCCURRENCES).find(eq("_id",firstId)).first();
                assertEquals("RESULT_COMMITTED", committed.getString("state"));
                assertEquals(prepared.getDate("preparedAt"), committed.getDate("preparedAt"));
                Document advanced = db.getCollection(ROOTS).find(eq("_id",rootId)).first();
                assertEquals(1L, advanced.getLong("taskOccurrenceCursor"));
                assertFalse(advanced.containsKey("pendingTaskOccurrenceId"));
                assertTrue(a.prepare(renewed,second));
                assertTrue(b.markOutcomeUnknown(renewed,second));
                assertFalse(a.commitResult(renewed,second));
                assertFalse(a.prepare(renewed,second));
                assertFalse(b.markOutcomeUnknown(renewed,second));
                Document frozen = db.getCollection(ROOTS).find(eq("_id",rootId)).first();
                assertEquals(1L,frozen.getLong("taskOccurrenceCursor"));
                assertEquals(rootId+":1",frozen.getString("pendingTaskOccurrenceId"));
                assertEquals(Boolean.TRUE,frozen.getBoolean("taskOccurrenceBlocked"));
                assertEquals("OUTCOME_UNKNOWN", db.getCollection(OCCURRENCES).find(eq("_id",rootId+":1")).first().getString("state"));
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","TASK_RESULT_COMMITTED")));
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments(eq("action","TASK_PREPARED")));
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","TASK_OUTCOME_UNKNOWN")));
                assertEquals(6L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(6L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(1L,db.getCollection(ADMISSIONS).countDocuments());
                for (Document bucket : db.getCollection(USAGE).find()) assertEquals(1L,bucket.getLong("count"));

                // Malformed tenant/attempt BSON and expiry are denied, never coerced to scalar identity.
                var other = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"second"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,other.decision());
                Intent otherIntent = new Intent("org",other.rootId(),0);
                publisher.claim(otherIntent,"publisher").orElseThrow();
                var otherLease = workers.claim(otherIntent,"workerB").orElseThrow();
                db.getCollection(ROOTS).updateOne(eq("_id",other.rootId()),
                        new Document("$set",new Document("organizationId",List.of("org","foreign"))));
                assertFalse(a.prepare(otherLease,first));
                db.getCollection(ROOTS).updateOne(eq("_id",other.rootId()),
                        new Document("$set",new Document("organizationId","org")));
                assertTrue(a.prepare(otherLease,first));
                db.getCollection(OCCURRENCES).updateOne(eq("_id",other.rootId()+":0"),
                        new Document("$set",new Document("organizationId",List.of("org","foreign"))));
                assertFalse(a.commitResult(otherLease,first));
                db.getCollection(OCCURRENCES).updateOne(eq("_id",other.rootId()+":0"),
                        new Document("$set",new Document("organizationId","org")));
                clock.advance(Duration.ofSeconds(5));
                assertFalse(b.commitResult(otherLease,first));
                assertFalse(b.markOutcomeUnknown(otherLease,first));
                assertFalse(b.prepare(otherLease,first));
                assertTrue(workers.claim(otherIntent,"workerC").isEmpty());
                assertEquals("PREPARED",db.getCollection(OCCURRENCES).find(eq("_id",other.rootId()+":0")).first().getString("state"));
                System.out.println("PASS: concurrent occurrence preparation has one winner; atomic result/cursor/audit rollback and replay rejection; frozen unknown, malformed tenant and expired lease denied");
            } finally {
                db.drop();
            }
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong milliseconds;
        MutableClock(Instant start) { milliseconds = new AtomicLong(start.toEpochMilli()); }
        void advance(Duration duration) { milliseconds.addAndGet(duration.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException();
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(milliseconds.get()); }
    }
}
