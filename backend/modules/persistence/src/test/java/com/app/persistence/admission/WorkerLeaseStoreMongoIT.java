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

class WorkerLeaseStoreMongoIT {
    @Test
    void twoClientsClaimAndFenceInitialRoot() throws Exception {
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
            String name = "wap_qa_worker_" + UUID.randomUUID().toString().replace("-", "");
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
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",3L).append("monthly",3L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var admission = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admission.decision());
                String root = admission.rootId();
                Intent intent = new Intent("org", root, 0);
                var a = new WorkerLeaseStore(clientA,name,clock,new AdmissionTransactionRunner.Limits(10,3,Duration.ofSeconds(20)),Duration.ofSeconds(5));
                var b = new WorkerLeaseStore(clientB,name,clock,new AdmissionTransactionRunner.Limits(10,3,Duration.ofSeconds(20)),Duration.ofSeconds(5));
                var publisher = new DispatchOutboxStore(db,clock,new Limits(3,Duration.ofSeconds(2),Duration.ofSeconds(1),Duration.ofSeconds(4)));
                assertTrue(a.claim(intent,"workerA").isEmpty()); // no legitimate dispatch yet
                var dispatchLease = publisher.claim(intent,"publisherA").orElseThrow();
                assertTrue(publisher.markSent(dispatchLease,ConfirmEvidence.POSITIVE_ROUTED));
                assertTrue(b.claim(new Intent("foreign",root,0),"workerB").isEmpty());
                assertTrue(b.claim(new Intent("org",root,1),"workerB").isEmpty());

                var pool = Executors.newFixedThreadPool(2);
                WorkerLeaseStore.Lease first;
                try {
                    var barrier = new CountDownLatch(2);
                    var one = pool.submit((Callable<java.util.Optional<WorkerLeaseStore.Lease>>) () -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return a.claim(intent,"workerA");
                    });
                    var two = pool.submit((Callable<java.util.Optional<WorkerLeaseStore.Lease>>) () -> {
                        barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return b.claim(intent,"workerB");
                    });
                    var left = one.get(20,TimeUnit.SECONDS);
                    var right = two.get(20,TimeUnit.SECONDS);
                    assertNotEquals(left.isPresent(),right.isPresent());
                    first = left.orElseGet(right::orElseThrow);
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
                }
                assertEquals(1L, first.fence());
                assertTrue(a.holdsLease(first));
                assertTrue(b.claim(intent,first.owner()).isEmpty());
                var wrongFence = new WorkerLeaseStore.Lease(intent,first.owner(),2L,first.expiresAt());
                assertFalse(a.holdsLease(wrongFence));
                assertTrue(a.heartbeat(wrongFence).isEmpty());
                clock.advance(Duration.ofSeconds(2));
                var renewed = a.heartbeat(first).orElseThrow();
                assertEquals(first.fence(),renewed.fence());
                assertTrue(renewed.expiresAt().isAfter(first.expiresAt()));
                assertFalse(b.holdsLease(first));
                assertTrue(b.heartbeat(first).isEmpty());
                assertTrue(b.holdsLease(renewed));
                clock.advance(Duration.ofSeconds(5));
                assertFalse(b.holdsLease(renewed));
                assertTrue(b.heartbeat(renewed).isEmpty());
                assertTrue(b.claim(intent,renewed.owner()).isEmpty()); // no automatic recovery
                Document running = db.getCollection(ROOTS).find(eq("_id",root)).first();
                assertEquals("RUNNING",running.getString("status"));
                assertEquals(1L,running.getLong("workerFence"));
                assertEquals(0L,running.getLong("wakeGeneration"));
                assertEquals(2L,db.getCollection(ManualAdmissionStore.JOURNAL).countDocuments());
                assertEquals(2L,db.getCollection(ManualAdmissionStore.DELIVERY).countDocuments());
                assertEquals(1L,db.getCollection(ManualAdmissionStore.ADMISSIONS).countDocuments());
                for (Document bucket : db.getCollection(ManualAdmissionStore.USAGE).find()) assertEquals(1L,bucket.getLong("count"));
                System.out.println("PASS: admitted root, one worker claim with audit, owner/fence and heartbeat expiry reject stale tokens, no automatic recovery or extra charge");

                // A verified broker delivery may precede persistence of the publisher confirm.
                var second = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key-2"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,second.decision());
                Intent secondIntent = new Intent("org",second.rootId(),0);
                var secondDispatch = publisher.claim(secondIntent,"publisherB").orElseThrow();
                db.getCollection(OUTBOX).updateOne(eq("_id",second.rootId()+":0"),new Document("$set",new Document("organizationId",List.of("org","foreign"))));
                assertTrue(a.claim(secondIntent,"workerA").isEmpty()); // malformed array is not tenant identity
                db.getCollection(OUTBOX).updateOne(eq("_id",second.rootId()+":0"),new Document("$set",new Document("organizationId","org")));
                var secondWorker = a.claim(secondIntent,"workerA").orElseThrow();
                assertTrue(a.holdsLease(secondWorker));
                assertTrue(publisher.markSent(secondDispatch,ConfirmEvidence.POSITIVE_ROUTED));

                var third = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key-3"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,third.decision());
                Intent thirdIntent = new Intent("org",third.rootId(),0);
                publisher.claim(thirdIntent,"publisherB").orElseThrow();
                long auditBefore = db.getCollection(ManualAdmissionStore.JOURNAL).countDocuments();
                long deliveryBefore = db.getCollection(ManualAdmissionStore.DELIVERY).countDocuments();
                Document thirdRootBefore = db.getCollection(ROOTS).find(eq("_id",third.rootId())).first();
                // Actual server validation failure occurs after provisional root update.
                assertEquals(1.0,((Number)db.runCommand(new Document("collMod",ManualAdmissionStore.JOURNAL)
                        .append("validator",new Document("action",new Document("$ne","WORKER_CLAIM"))))
                        .get("ok")).doubleValue());
                assertThrows(WorkerLeaseStore.StoreUnavailable.class,()->b.claim(thirdIntent,"workerB"));
                assertEquals(thirdRootBefore,db.getCollection(ROOTS).find(eq("_id",third.rootId())).first());
                assertEquals(auditBefore,db.getCollection(ManualAdmissionStore.JOURNAL).countDocuments());
                assertEquals(deliveryBefore,db.getCollection(ManualAdmissionStore.DELIVERY).countDocuments());
                System.out.println("PASS: due LEASED dispatch can claim before confirm persistence; actual journal rejection rolls back root and audit delivery");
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
        @Override public Clock withZone(ZoneId zone) { if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException(); return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(milliseconds.get()); }
    }
}
