package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.rabbitmq.client.ConnectionFactory;
import com.app.messaging.dispatch.RabbitDispatchPublishPort;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.Channel;
import com.app.common.model.dispatch.DispatchPublishPort;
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
import static com.app.persistence.admission.ManualAdmissionStore.ADMISSIONS;
import static com.app.persistence.admission.ManualAdmissionStore.JOURNAL;
import static com.app.persistence.admission.ManualAdmissionStore.DELIVERY;
import static com.app.persistence.admission.ManualAdmissionStore.USAGE;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class DispatchPublisherMongoRabbitIT {
    @Test
    void realMandatoryRoutingWorkerAndSyntheticFixtureCheckpoint() throws Exception {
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
            String rabbitPort=System.getenv("WAP_QA_RABBIT_PORT");
            assertNotNull(rabbitPort);
            assertTrue(rabbitPort.matches("[0-9]{1,5}"));
            int rp=Integer.parseInt(rabbitPort);
            assertTrue(rp>0 && rp<=65535);
            ConnectionFactory factory=new ConnectionFactory();
            factory.setHost("127.0.0.1"); factory.setPort(rp);
            factory.setUsername("wap_qa"); factory.setPassword("synthetic_fixture_only");
            factory.setVirtualHost("wap_qa"); factory.setAutomaticRecoveryEnabled(false);
            factory.setTopologyRecoveryEnabled(false); factory.setConnectionTimeout(5000);
            factory.setHandshakeTimeout(5000); factory.setChannelRpcTimeout(5000);
            try (var connection=factory.newConnection("wap-qa-integrated"); var channel=connection.createChannel()) {
                admissions.createSchemaForVerifiedEmptyFixture();
                var limits=new Limits(2,Duration.ofSeconds(30),Duration.ofSeconds(1),Duration.ofSeconds(4));
                var store=new DispatchOutboxStore(db,clock,limits);
                store.createClaimIndexesForFixture();
                var taskLimits=new AdmissionTransactionRunner.Limits(8,3,Duration.ofSeconds(20));
                var taskStoreA=new TaskOccurrenceStore(clientA,name,clock,taskLimits,2);
                var taskStoreB=new TaskOccurrenceStore(clientB,name,clock,taskLimits,2);
                taskStoreA.createSchemaForVerifiedEmptyFixture();
                var taskAdapterA=new DeterministicFixtureTaskAdapter(taskStoreA);
                var taskAdapterB=new DeterministicFixtureTaskAdapter(taskStoreB);
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",5L).append("monthly",5L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var root=admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,root.decision());
                var intent=new Intent("org",root.rootId(),0);
                var original=db.getCollection(ROOTS).find(eq("_id",root.rootId())).first();
                channel.exchangeDeclare("qa.integrated","direct",true);
                channel.queueDeclare("qa.integrated.queue",true,false,false,null);
                channel.queueBind("qa.integrated.queue","qa.integrated","routed");
                var rabbitPortAdapter=new RabbitDispatchPublishPort(connection,"qa.integrated","routed");
                var routed=new DispatchLeasePublisher(store,rabbitPortAdapter,clock);
                var stale=store.claim(intent,"owner").orElseThrow();
                clock.advance(Duration.ofSeconds(30));
                var current=store.claim(intent,"owner").orElseThrow();
                assertEquals(DispatchLeasePublisher.Outcome.STALE,routed.publish(stale,Duration.ofSeconds(10)));
                assertNull(channel.basicGet("qa.integrated.queue",true));
                assertEquals(DispatchLeasePublisher.Outcome.SENT,routed.publish(current,Duration.ofSeconds(10)));
                var delivered=channel.basicGet("qa.integrated.queue",true); // QA fixture drains only; not a runtime ACK protocol
                assertNotNull(delivered);
                assertEquals(root.rootId()+":0",delivered.getProps().getMessageId());
                assertEquals(2,delivered.getProps().getDeliveryMode());
                var body=new com.fasterxml.jackson.databind.ObjectMapper().readTree(delivered.getBody());
                assertEquals(4,body.size());
                assertEquals(1,body.get("schemaVersion").intValue());
                assertEquals(root.rootId(),body.get("executionId").textValue());
                assertEquals(0L,body.get("wakeGeneration").longValue());
                assertEquals(root.rootId()+":0",body.get("intentId").textValue());
                assertNull(channel.basicGet("qa.integrated.queue",true));
                assertEquals("SENT",db.getCollection(OUTBOX).find(eq("_id",root.rootId()+":0")).first().getString("status"));
                assertEquals(original,db.getCollection(ROOTS).find(eq("_id",root.rootId())).first());
                var workerA=new WorkerLeaseStore(clientA,name,clock,new AdmissionTransactionRunner.Limits(8,3,Duration.ofSeconds(20)),Duration.ofSeconds(30));
                var workerB=new WorkerLeaseStore(clientB,name,clock,new AdmissionTransactionRunner.Limits(8,3,Duration.ofSeconds(20)),Duration.ofSeconds(30));
                // This fixture is the trusted synthetic consumer. Resolve tenant from the authoritative
                // durable dispatch intent, never from the broker envelope or assumed request scope.
                var resolved=resolveDeliveredIntent(db,delivered);
                assertEquals(intent,resolved);
                var worker=workerA.claim(resolved,"workerA").orElseThrow();
                assertTrue(workerA.holdsLease(worker));
                assertTrue(workerB.claim(resolved,"workerB").isEmpty());
                assertClaimJournal(db,resolved,worker);
                assertEquals("SENT",db.getCollection(OUTBOX).find(eq("_id",resolved.executionId()+":0")).first().getString("status"));
                var firstTask=resolveFixtureTask(db,resolved);
                assertTrue(taskAdapterA.execute(worker,firstTask));
                assertFixtureResult(db,resolved,firstTask);
                // A genuine new broker delivery of the same envelope models at-least-once
                // duplicate transport. This manual test publish is NOT a runtime retry path.
                var duplicate=republishDuplicate(db,rabbitPortAdapter,channel,resolved);
                assertTrue(workerB.claim(duplicate,"workerB").isEmpty());
                assertFalse(taskAdapterB.execute(worker,firstTask)); // old trusted token cannot re-enter either
                assertFixtureResult(db,resolved,firstTask);
                System.out.println("PASS: actual SENT delivery resolved durable tenant/pin, one worker and synthetic result; genuine duplicate rejected");
                var other=admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key2"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,other.decision());
                var otherIntent=new Intent("org",other.rootId(),0);
                var otherOriginal=db.getCollection(ROOTS).find(eq("_id",other.rootId())).first();
                var unrouted=new DispatchLeasePublisher(store,new RabbitDispatchPublishPort(connection,"qa.integrated","unrouted"),clock);
                assertEquals(DispatchLeasePublisher.Outcome.RETAINED,unrouted.publish(store.claim(otherIntent,"owner").orElseThrow(),Duration.ofSeconds(10)));
                var pending=db.getCollection(OUTBOX).find(eq("_id",other.rootId()+":0")).first();
                assertEquals("PENDING",pending.getString("status"));
                assertEquals("UNROUTABLE",pending.getString("lastReason"));
                clock.advance(Duration.ofSeconds(4));
                assertEquals(DispatchLeasePublisher.Outcome.RETAINED,unrouted.publish(store.claim(otherIntent,"owner").orElseThrow(),Duration.ofSeconds(10)));
                assertEquals("QUARANTINED",db.getCollection(OUTBOX).find(eq("_id",other.rootId()+":0")).first().getString("status"));
                assertNull(channel.basicGet("qa.integrated.queue",true));
                assertEquals(otherOriginal,db.getCollection(ROOTS).find(eq("_id",other.rootId())).first());
                System.out.println("PASS: real routed confirm marks SENT; expired fence publishes nothing; mandatory return retains then quarantines; publisher left roots unchanged before worker claim");

                // Deliver a third genuine message before publisher markSent to exercise the
                // legitimate race: broker confirms, consumer receives while intent is still LEASED.
                var earlyRoot=admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key3"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,earlyRoot.decision());
                var earlyIntent=new Intent("org",earlyRoot.rootId(),0);
                var earlyPublisher=store.claim(earlyIntent,"owner").orElseThrow();
                var envelope=new com.app.common.model.dispatch.DispatchPublishPort.Envelope(1,earlyIntent.executionId(),0,earlyIntent.executionId()+":0");
                assertEquals(DispatchPublishPort.Result.ROUTED,rabbitPortAdapter.publish(envelope,Duration.ofSeconds(10)));
                var earlyDelivery=channel.basicGet("qa.integrated.queue",true);
                assertNotNull(earlyDelivery);
                var actualEarly=resolveDeliveredIntent(db,earlyDelivery);
                assertEquals(earlyIntent,actualEarly);
                assertEquals("LEASED",db.getCollection(OUTBOX).find(eq("_id",actualEarly.executionId()+":0")).first().getString("status"));
                var earlyWorker=workerB.claim(actualEarly,"workerB").orElseThrow();
                assertTrue(workerA.claim(actualEarly,"workerA").isEmpty());
                assertClaimJournal(db,actualEarly,earlyWorker);
                var earlyTask=resolveFixtureTask(db,actualEarly);
                assertTrue(taskAdapterB.execute(earlyWorker,earlyTask));
                assertFixtureResult(db,actualEarly,earlyTask);
                assertEquals("LEASED",db.getCollection(OUTBOX).find(eq("_id",actualEarly.executionId()+":0")).first().getString("status"));
                var duplicateEarly=republishDuplicate(db,rabbitPortAdapter,channel,actualEarly);
                assertTrue(workerA.claim(duplicateEarly,"workerA").isEmpty());
                assertFalse(taskAdapterA.execute(earlyWorker,earlyTask));
                assertTrue(store.markSent(earlyPublisher,ConfirmEvidence.POSITIVE_ROUTED));
                assertEquals("SENT",db.getCollection(OUTBOX).find(eq("_id",actualEarly.executionId()+":0")).first().getString("status"));
                assertNull(channel.basicGet("qa.integrated.queue",true));
                assertFixtureResult(db,actualEarly,earlyTask);
                System.out.println("PASS: real pre-confirm LEASED envelope, one synthetic result committed before SENT, genuine duplicate rejected");

                // Actual journal server validation rejects result audit after provisional cursor/result
                // mutations. The freshly PREPARED occurrence persists, not the result transaction.
                var failedRoot=admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key4"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,failedRoot.decision());
                var failedIntent=new Intent("org",failedRoot.rootId(),0);
                var deliveredFailed=publishAndReceive(db,store,routed,channel,failedIntent);
                var failedWorker=workerA.claim(deliveredFailed,"workerA").orElseThrow();
                assertClaimJournal(db,deliveredFailed,failedWorker);
                var failedTask=resolveFixtureTask(db,deliveredFailed);
                assertEquals(1.0,((Number)db.runCommand(new Document("collMod",JOURNAL)
                        .append("validator",new Document("action",new Document("$ne","FIXTURE_TASK_RESULT_COMMITTED"))))
                        .get("ok")).doubleValue());
                assertThrows(TaskOccurrenceStore.StoreUnavailable.class,()->taskAdapterA.execute(failedWorker,failedTask));
                assertPendingFixture(db,deliveredFailed);
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));
                assertTrue(workerB.claim(republishDuplicate(db,rabbitPortAdapter,channel,deliveredFailed),"workerB").isEmpty());
                assertFalse(taskAdapterB.execute(failedWorker,failedTask));
                assertPendingFixture(db,deliveredFailed);
                System.out.println("PASS: actual journal validator aborts combined synthetic result, cursor and delivery; genuine duplicate cannot resume PREPARED");

                // Model death immediately after a known PREPARE on a separate real delivery.
                // No result method invoked and no actual commit-response-loss claim.
                var pendingRoot=admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key5"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,pendingRoot.decision());
                var pendingIntent=new Intent("org",pendingRoot.rootId(),0);
                var deliveredPending=publishAndReceive(db,store,routed,channel,pendingIntent);
                var pendingWorker=workerB.claim(deliveredPending,"workerB").orElseThrow();
                assertClaimJournal(db,deliveredPending,pendingWorker);
                var pendingTask=resolveFixtureTask(db,deliveredPending);
                assertTrue(taskStoreB.prepareFixture(pendingWorker,pendingTask));
                clock.advance(Duration.ofSeconds(30));
                assertTrue(workerA.claim(republishDuplicate(db,rabbitPortAdapter,channel,deliveredPending),"workerA").isEmpty());
                assertFalse(taskAdapterA.execute(pendingWorker,pendingTask));
                assertPendingFixture(db,deliveredPending);
                System.out.println("PASS: modeled death after PREPARED remains unresolved after expiry and genuine duplicate; no reclaim");
                assertNull(channel.basicGet("qa.integrated.queue",true));
                assertEquals(5L,db.getCollection(ADMISSIONS).countDocuments());
                for (Document bucket:db.getCollection(USAGE).find()) assertEquals(5L,bucket.getLong("count"));
                assertEquals(4L,db.getCollection(OCCURRENCES).countDocuments());
                assertEquals(15L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(15L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(4L,db.getCollection(JOURNAL).countDocuments(eq("action","WORKER_CLAIM")));
                assertEquals(4L,db.getCollection(JOURNAL).countDocuments(eq("action","FIXTURE_TASK_PREPARED")));
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments(eq("action","FIXTURE_TASK_RESULT_COMMITTED")));
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments(eq("action","TASK_RESULT_COMMITTED")));
                System.out.println("PASS: five distinct admitted roots charged once, two closed fixture results, two unresolved and one unrouted; no business task effect");
            } finally { db.drop(); }
        }
    }
    private static Intent publishAndReceive(MongoDatabase db,DispatchOutboxStore store,DispatchLeasePublisher publisher,
                                            Channel channel,Intent intent) throws Exception {
        assertEquals(DispatchLeasePublisher.Outcome.SENT,
                publisher.publish(store.claim(intent,"owner").orElseThrow(),Duration.ofSeconds(10)));
        GetResponse delivered=channel.basicGet("qa.integrated.queue",true); // QA drain only
        assertNotNull(delivered);
        Intent resolved=resolveDeliveredIntent(db,delivered);
        assertEquals(intent,resolved);
        return resolved;
    }

    private static Intent republishDuplicate(MongoDatabase db, RabbitDispatchPublishPort port, Channel channel,
                                             Intent intent) throws Exception {
        var envelope=new DispatchPublishPort.Envelope(1,intent.executionId(),0,intent.executionId()+":0");
        assertEquals(DispatchPublishPort.Result.ROUTED,port.publish(envelope,Duration.ofSeconds(10)));
        var delivered=channel.basicGet("qa.integrated.queue",true); // independent genuine QA delivery
        assertNotNull(delivered);
        Intent resolved=resolveDeliveredIntent(db,delivered);
        assertEquals(intent,resolved);
        return resolved;
    }

    /** Fixture-specific known synthetic graph and pin, never trust tenant or task identity in broker data. */
    private static DeterministicFixtureTaskAdapter.VettedFixtureTask resolveFixtureTask(MongoDatabase db,Intent intent) {
        var majority=db.withReadPreference(com.mongodb.ReadPreference.primary()).withReadConcern(com.mongodb.ReadConcern.MAJORITY);
        var root=majority.getCollection(ROOTS).find(and(eq("_id",intent.executionId()),eq("organizationId",intent.organizationId()))).first();
        assertNotNull(root);
        assertEquals(intent.organizationId(),root.getString("organizationId"));
        assertEquals("workflow",root.getString("workflowId"));
        assertEquals("definition",root.getString("workflowDefinitionId"));
        assertEquals(1,root.getInteger("workflowVersion"));
        var admission=majority.getCollection(ADMISSIONS).find(and(eq("_id",root.getString("admissionId")),
                eq("organizationId",intent.organizationId()),eq("rootExecutionId",intent.executionId()))).first();
        assertNotNull(admission);
        assertEquals(intent.organizationId(),admission.getString("organizationId"));
        assertEquals(intent.executionId(),admission.getString("rootExecutionId"));
        assertEquals(root.getString("workflowId"),admission.getString("workflowId"));
        assertEquals(root.getString("workflowDefinitionId"),admission.getString("workflowDefinitionId"));
        assertEquals(root.getInteger("workflowVersion"),admission.getInteger("workflowVersion"));
        return new DeterministicFixtureTaskAdapter.VettedFixtureTask(intent.organizationId(),"workflow","definition",1,
                new TaskOccurrenceStore.Occurrence(0,"fixtureTask"));
    }

    private static void assertFixtureResult(MongoDatabase db,Intent intent,
                                            DeterministicFixtureTaskAdapter.VettedFixtureTask task) {
        String rootId=intent.executionId();
        Document root=db.getCollection(ROOTS).find(eq("_id",rootId)).first();
        assertEquals("RUNNING",root.getString("status")); // not a terminal business execution
        assertEquals(1L,root.getLong("taskOccurrenceCursor"));
        assertFalse(root.containsKey("pendingTaskOccurrenceId"));
        assertFalse(root.containsKey("pendingTaskFixtureOperation"));
        Document result=db.getCollection(OCCURRENCES).find(and(eq("rootExecutionId",rootId),eq("organizationId",intent.organizationId()))).first();
        assertNotNull(result);
        assertEquals(rootId+":0",result.getString("_id"));
        assertEquals(task.occurrence().taskRef(),result.getString("taskRef"));
        assertEquals(task.definitionId(),result.getString("workflowDefinitionId"));
        assertEquals(task.version(),result.getInteger("workflowVersion"));
        assertEquals("RESULT_COMMITTED",result.getString("state"));
        assertEquals(Boolean.TRUE,result.get("fixtureBooleanResult"));
        assertEquals(DeterministicFixtureTaskAdapter.CLASSIFICATION,result.getString("fixtureResultClassification"));
        assertEquals(1L,db.getCollection(OCCURRENCES).countDocuments(eq("rootExecutionId",rootId)));
        assertFixtureAudit(db,intent,"FIXTURE_TASK_PREPARED");
        assertFixtureAudit(db,intent,"FIXTURE_TASK_RESULT_COMMITTED");
    }
    private static void assertPendingFixture(MongoDatabase db,Intent intent) {
        String id=intent.executionId();
        Document root=db.getCollection(ROOTS).find(eq("_id",id)).first();
        assertEquals(0L,root.getLong("taskOccurrenceCursor"));
        assertEquals(id+":0",root.getString("pendingTaskOccurrenceId"));
        Document pending=db.getCollection(OCCURRENCES).find(eq("_id",id+":0")).first();
        assertEquals("PREPARED",pending.getString("state"));
        assertFalse(pending.containsKey("fixtureBooleanResult"));
        assertFalse(pending.containsKey("fixtureResultClassification"));
        assertFalse(pending.containsKey("resolvedAt"));
        assertFixtureAudit(db,intent,"FIXTURE_TASK_PREPARED");
        assertEquals(0L,db.getCollection(JOURNAL).countDocuments(and(eq("rootRunId",id),eq("action","FIXTURE_TASK_RESULT_COMMITTED"))));
    }

    private static void assertFixtureAudit(MongoDatabase db,Intent intent,String action) {
        var filter=and(eq("rootRunId",intent.executionId()),eq("action",action));
        assertEquals(1L,db.getCollection(JOURNAL).countDocuments(filter));
        var event=db.getCollection(JOURNAL).find(filter).first();
        assertEquals("SYNTHETIC_FIXTURE",event.getString("evidenceKind"));
        assertEquals(intent.organizationId(),event.getString("organizationId"));
        assertFalse(event.containsKey("fixtureBooleanResult"));
        var delivery=db.getCollection(DELIVERY).find(eq("_id",event.getString("eventId"))).first();
        assertNotNull(delivery);
        assertEquals("PENDING",delivery.getString("status"));
        assertEquals(intent.organizationId(),delivery.getString("partitionScopeId"));
    }

    private static Intent resolveDeliveredIntent(com.mongodb.client.MongoDatabase db, com.rabbitmq.client.GetResponse message) throws Exception {
        var body=new com.fasterxml.jackson.databind.ObjectMapper().readTree(message.getBody());
        assertTrue(body.isObject());
        assertEquals(4,body.size());
        assertTrue(body.path("schemaVersion").isIntegralNumber());
        assertEquals(1,body.path("schemaVersion").intValue());
        assertTrue(body.path("executionId").isTextual());
        String executionId=body.path("executionId").textValue();
        assertTrue(executionId.matches("[A-Za-z0-9_-]{1,128}"));
        assertTrue(body.path("wakeGeneration").isIntegralNumber() && body.path("wakeGeneration").canConvertToLong());
        long generation=body.path("wakeGeneration").longValue();
        assertEquals(0L,generation); // this dormant vertical only handles initial generation
        String intentId=executionId+":"+generation;
        assertTrue(body.path("intentId").isTextual());
        assertEquals(intentId,body.path("intentId").textValue());
        assertEquals(intentId,message.getProps().getMessageId());
        assertEquals(2,message.getProps().getDeliveryMode());
        var durable=db.withReadPreference(com.mongodb.ReadPreference.primary())
                .withReadConcern(com.mongodb.ReadConcern.MAJORITY).getCollection(OUTBOX)
                .find(eq("_id",intentId)).first();
        assertNotNull(durable);
        assertEquals(1,durable.getInteger("schemaVersion"));
        assertEquals(executionId,durable.getString("executionId"));
        assertEquals(generation,durable.getLong("wakeGeneration"));
        assertTrue(List.of("LEASED","SENT").contains(durable.getString("status")));
        return new Intent(durable.getString("organizationId"),executionId,generation);
    }
    private static void assertClaimJournal(com.mongodb.client.MongoDatabase db, Intent intent, WorkerLeaseStore.Lease worker) {
        Document running=db.getCollection(ROOTS).find(eq("_id",intent.executionId())).first();
        assertEquals("RUNNING",running.getString("status"));
        assertEquals(intent.organizationId(),running.getString("organizationId"));
        assertEquals(1L,running.getLong("workerFence"));
        assertEquals(worker.owner(),running.getString("workerOwner"));
        var filter=com.mongodb.client.model.Filters.and(eq("rootRunId",intent.executionId()),eq("action","WORKER_CLAIM"));
        assertEquals(1L,db.getCollection(ManualAdmissionStore.JOURNAL).countDocuments(filter));
        var journal=db.getCollection(ManualAdmissionStore.JOURNAL).find(filter).first();
        assertEquals(intent.organizationId(),journal.getString("organizationId"));
        assertEquals(1L,journal.getLong("workerFence"));
        assertEquals(0L,journal.getLong("wakeGeneration"));
        var delivery=db.getCollection(ManualAdmissionStore.DELIVERY).find(eq("_id",journal.getString("eventId"))).first();
        assertNotNull(delivery);
        assertEquals("PENDING",delivery.getString("status"));
        assertEquals(intent.organizationId(),delivery.getString("partitionScopeId"));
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
