package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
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
import static com.app.persistence.admission.DeterministicFixtureTaskAdapter.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class DeterministicFixtureTaskMongoIT {
    @Test
    void closedFixtureResultCommitsWithCursorAndAuditAndCannotReenter() throws Exception {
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
            String name = "wap_qa_fixture_task_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 21); // Synthetic fixture only.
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
                        .append("revision",1L).append("zone","UTC").append("daily",8L).append("monthly",8L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var workers = new WorkerLeaseStore(clientA, name, clock, limits, Duration.ofSeconds(5));
                var publisher = new DispatchOutboxStore(db, clock, new DispatchOutboxStore.Limits(
                        3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                var adapterA = new DeterministicFixtureTaskAdapter(a);
                var adapterB = new DeterministicFixtureTaskAdapter(b);
                var task = new VettedFixtureTask("org","workflow","definition",1,new Occurrence(0,"fixtureTask"));
                var lease = admitAndClaim(admissions, workers, publisher, "success");
                String rootId = lease.intent().executionId();
                String occurrenceId = rootId + ":0";
                var pristine = root(db, rootId);

                // The synthetic trusted graph tuple must match the actual admitted root pin.
                assertFalse(adapterA.execute(lease,new VettedFixtureTask("foreign","workflow","definition",1,task.occurrence())));
                var foreignLease = new WorkerLeaseStore.Lease(new Intent("foreign",rootId,0),lease.owner(),lease.fence(),lease.expiresAt());
                assertFalse(adapterA.execute(foreignLease,new VettedFixtureTask("foreign","workflow","definition",1,task.occurrence())));
                assertFalse(adapterA.execute(lease,new VettedFixtureTask("org","other","definition",1,task.occurrence())));
                assertFalse(adapterA.execute(lease,new VettedFixtureTask("org","workflow","other",1,task.occurrence())));
                assertFalse(adapterA.execute(lease,new VettedFixtureTask("org","workflow","definition",2,task.occurrence())));
                assertFalse(adapterA.execute(lease,new VettedFixtureTask("org","workflow","definition",1,new Occurrence(1,"fixtureTask"))));
                assertThrows(IllegalArgumentException.class, () -> new VettedFixtureTask("org","workflow","definition",0,task.occurrence()));
                assertEquals(pristine, root(db, rootId));
                assertEquals(0L,db.getCollection(OCCURRENCES).countDocuments());
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments());

                // Two actual Mongo clients execute the closed operation through the adapter.
                var pool = Executors.newFixedThreadPool(2);
                try {
                    var barrier = new CountDownLatch(2);
                    var first = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5,TimeUnit.SECONDS));
                        return adapterA.execute(lease,task);
                    });
                    var second = pool.submit(() -> {
                        barrier.countDown(); assertTrue(barrier.await(5,TimeUnit.SECONDS));
                        return adapterB.execute(lease,task);
                    });
                    assertNotEquals(first.get(20,TimeUnit.SECONDS),second.get(20,TimeUnit.SECONDS));
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
                }
                Document result = occurrence(db,occurrenceId);
                assertEquals("RESULT_COMMITTED",result.getString("state"));
                assertEquals(OPERATION,result.getString("fixtureOperation"));
                assertEquals(CLASSIFICATION,result.getString("fixtureResultClassification"));
                assertEquals(Boolean.TRUE,result.get("fixtureBooleanResult"));
                assertEquals("definition",result.getString("workflowDefinitionId"));
                assertEquals(1,result.getInteger("workflowVersion"));
                assertFalse(result.containsKey("payload"));
                var advanced = root(db,rootId);
                assertEquals(1L,advanced.getLong("taskOccurrenceCursor"));
                assertFalse(advanced.containsKey("pendingTaskOccurrenceId"));
                assertFalse(advanced.containsKey("pendingTaskFixtureOperation"));
                var resultEvent = db.getCollection(JOURNAL).find(and(eq("rootRunId",rootId),
                        eq("action","FIXTURE_TASK_RESULT_COMMITTED"))).first();
                assertNotNull(resultEvent);
                assertEquals("SYNTHETIC_FIXTURE",resultEvent.getString("evidenceKind"));
                assertFalse(resultEvent.containsKey("fixtureBooleanResult"));
                assertFalse(resultEvent.containsKey("payload"));
                assertEquals(1L,db.getCollection(DELIVERY).countDocuments(eq("eventId",resultEvent.getString("eventId"))));
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","FIXTURE_TASK_PREPARED")));
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","FIXTURE_TASK_RESULT_COMMITTED")));
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments(eq("action","TASK_RESULT_COMMITTED")));
                assertFalse(adapterA.execute(lease,task));
                assertFalse(b.commitFixtureResult(lease,task,Result.CONSTANT_TRUE));
                assertEquals(1L,db.getCollection(OCCURRENCES).countDocuments());
                assertEquals(4L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(4L,db.getCollection(DELIVERY).countDocuments());

                // Server validator aborts either preparation or result commit. No testing hook
                // can mark a failed call successful; the adapter must not retry pending work.
                var failureLease = admitAndClaim(admissions,workers,publisher,"auditFailure");
                String failedRoot = failureLease.intent().executionId();
                String failedOccurrence = failedRoot+":0";
                var beforeFailure = root(db,failedRoot);
                rejectAction(db,"FIXTURE_TASK_PREPARED");
                assertThrows(TaskOccurrenceStore.StoreUnavailable.class,()->adapterA.execute(failureLease,task));
                assertEquals(beforeFailure,root(db,failedRoot));
                assertNull(db.getCollection(OCCURRENCES).find(eq("_id",failedOccurrence)).first());
                assertEquals(6L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(6L,db.getCollection(DELIVERY).countDocuments());

                rejectAction(db,"FIXTURE_TASK_RESULT_COMMITTED");
                assertThrows(TaskOccurrenceStore.StoreUnavailable.class,()->adapterA.execute(failureLease,task));
                var pending = root(db,failedRoot);
                var unresolved = occurrence(db,failedOccurrence);
                assertEquals(0L,pending.getLong("taskOccurrenceCursor"));
                assertEquals(failedOccurrence,pending.getString("pendingTaskOccurrenceId"));
                assertEquals(OPERATION,pending.getString("pendingTaskFixtureOperation"));
                assertEquals("PREPARED",unresolved.getString("state"));
                assertFalse(unresolved.containsKey("fixtureBooleanResult"));
                assertFalse(unresolved.containsKey("fixtureResultClassification"));
                assertFalse(unresolved.containsKey("resolvedAt"));
                assertEquals(7L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(7L,db.getCollection(DELIVERY).countDocuments());
                clearValidator(db);
                assertFalse(adapterB.execute(failureLease,task)); // no fresh preparation, no evaluation
                assertFalse(a.commitResult(failureLease,task.occurrence())); // legacy marker cannot bypass fixture result
                assertFalse(a.markOutcomeUnknown(failureLease,task.occurrence()));
                assertEquals(pending,root(db,failedRoot));
                assertEquals(unresolved,occurrence(db,failedOccurrence));

                // Tampered operation discriminator cannot cross the metadata/fixture boundary.
                db.getCollection(OCCURRENCES).updateOne(eq("_id",failedOccurrence),set("fixtureOperation",List.of(OPERATION)));
                assertFalse(a.commitFixtureResult(failureLease,task,Result.CONSTANT_TRUE));
                db.getCollection(OCCURRENCES).updateOne(eq("_id",failedOccurrence),new Document("$unset",new Document("fixtureOperation","")));
                assertFalse(a.commitResult(failureLease,task.occurrence()));
                db.getCollection(OCCURRENCES).updateOne(eq("_id",failedOccurrence),set("fixtureOperation",OPERATION));
                assertFalse(a.commitFixtureResult(failureLease,new VettedFixtureTask("org","workflow","definition",2,task.occurrence()),Result.CONSTANT_TRUE));
                db.getCollection(ROOTS).updateOne(eq("_id",failedRoot),set("pendingTaskFixtureOperation",List.of(OPERATION)));
                assertFalse(a.commitFixtureResult(failureLease,task,Result.CONSTANT_TRUE));
                db.getCollection(ROOTS).updateOne(eq("_id",failedRoot),set("pendingTaskFixtureOperation",OPERATION));
                db.getCollection(OCCURRENCES).updateOne(eq("_id",failedOccurrence),set("fixtureBooleanResult",true));
                assertFalse(a.commitFixtureResult(failureLease,task,Result.CONSTANT_TRUE));
                db.getCollection(OCCURRENCES).updateOne(eq("_id",failedOccurrence),new Document("$unset",new Document("fixtureBooleanResult","")));
                clock.advance(Duration.ofSeconds(1));
                var renewed = workers.heartbeat(failureLease).orElseThrow();
                assertFalse(a.commitFixtureResult(failureLease,task,Result.CONSTANT_TRUE));
                assertTrue(a.markFixtureOutcomeUnknown(renewed,task));
                assertFalse(adapterA.execute(renewed,task));
                assertFalse(a.commitFixtureResult(renewed,task,Result.CONSTANT_TRUE));
                assertEquals(Boolean.TRUE,root(db,failedRoot).getBoolean("taskOccurrenceBlocked"));
                assertEquals("OUTCOME_UNKNOWN",occurrence(db,failedOccurrence).getString("state"));
                assertFalse(occurrence(db,failedOccurrence).containsKey("fixtureBooleanResult"));
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","FIXTURE_TASK_OUTCOME_UNKNOWN")));

                // Metadata-only attempts still work, but cannot be committed as fixture results.
                var metadataLease = admitAndClaim(admissions,workers,publisher,"legacy");
                assertTrue(a.prepare(metadataLease,task.occurrence()));
                assertFalse(a.commitFixtureResult(metadataLease,task,Result.CONSTANT_TRUE));
                assertFalse(adapterB.execute(metadataLease,task));
                assertTrue(a.commitResult(metadataLease,task.occurrence()));
                assertFalse(occurrence(db,metadataLease.intent().executionId()+":0").containsKey("fixtureBooleanResult"));

                // Unresolved fixture PREPARED is not recovered after expiry.
                var expiredLease = admitAndClaim(admissions,workers,publisher,"expiry");
                assertTrue(a.prepareFixture(expiredLease,task)); // model worker death before result
                clock.advance(Duration.ofSeconds(5));
                assertFalse(a.commitFixtureResult(expiredLease,task,Result.CONSTANT_TRUE));
                assertFalse(adapterB.execute(expiredLease,task));
                assertTrue(workers.claim(expiredLease.intent(),"workerC").isEmpty());
                assertEquals("PREPARED",occurrence(db,expiredLease.intent().executionId()+":0").getString("state"));
                assertEquals(4L,db.getCollection(ADMISSIONS).countDocuments());
                for (Document bucket : db.getCollection(USAGE).find()) assertEquals(4L,bucket.getLong("count"));
                System.out.println("PASS: closed synthetic Boolean one winner; classified result/cursor/audit atomic, rollback and no reentry, exact pin/fence, unknown/expiry blocked");
            } finally {
                db.drop();
            }
        }
    }

    private static WorkerLeaseStore.Lease admitAndClaim(ManualAdmissionStore admissions, WorkerLeaseStore workers,
                                                        DispatchOutboxStore publisher, String key) {
        var admitted = admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,key));
        assertEquals(ManualAdmissionStore.Decision.ACCEPTED,admitted.decision());
        Intent intent = new Intent("org",admitted.rootId(),0);
        assertTrue(publisher.markSent(publisher.claim(intent,"publisher").orElseThrow(),ConfirmEvidence.POSITIVE_ROUTED));
        return workers.claim(intent,"workerA").orElseThrow();
    }

    private static Document root(MongoDatabase db, String id) {
        Document document = db.getCollection(ROOTS).find(eq("_id",id)).first();
        assertNotNull(document);
        return document;
    }

    private static Document occurrence(MongoDatabase db, String id) {
        Document document = db.getCollection(OCCURRENCES).find(eq("_id",id)).first();
        assertNotNull(document);
        return document;
    }

    private static void rejectAction(MongoDatabase db,String action) {
        assertEquals(1.0,((Number)db.runCommand(new Document("collMod",JOURNAL)
                .append("validator",new Document("action",new Document("$ne",action)))).get("ok")).doubleValue());
    }

    private static void clearValidator(MongoDatabase db) {
        db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));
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
