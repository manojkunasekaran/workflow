package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.rabbitmq.client.ConnectionFactory;
import com.app.messaging.dispatch.RabbitDispatchPublishPort;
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

class DispatchPublisherMongoRabbitIT {
    @Test
    void realMandatoryRoutingAndFencedStore() throws Exception {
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
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",3L).append("monthly",3L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var root=admissions.admit(new ManualAdmissionStore.Command("org","actor","workflow",null,"key"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,root.decision());
                var intent=new Intent("org",root.rootId(),0);
                var original=db.getCollection(ROOTS).find(eq("_id",root.rootId())).first();
                channel.exchangeDeclare("qa.integrated","direct",true);
                channel.queueDeclare("qa.integrated.queue",true,false,false,null);
                channel.queueBind("qa.integrated.queue","qa.integrated","routed");
                var routed=new DispatchLeasePublisher(store,new RabbitDispatchPublishPort(connection,"qa.integrated","routed"),clock);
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
                System.out.println("PASS: actual SENT broker envelope resolved exact durable tenant and one audited worker claim; duplicate rejected");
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
                assertEquals(com.app.common.model.dispatch.DispatchPublishPort.Result.ROUTED,
                        new RabbitDispatchPublishPort(connection,"qa.integrated","routed").publish(envelope,Duration.ofSeconds(10)));
                var earlyDelivery=channel.basicGet("qa.integrated.queue",true);
                assertNotNull(earlyDelivery);
                var actualEarly=resolveDeliveredIntent(db,earlyDelivery);
                assertEquals(earlyIntent,actualEarly);
                assertEquals("LEASED",db.getCollection(OUTBOX).find(eq("_id",actualEarly.executionId()+":0")).first().getString("status"));
                var earlyWorker=workerB.claim(actualEarly,"workerB").orElseThrow();
                assertTrue(workerA.claim(actualEarly,"workerA").isEmpty());
                assertClaimJournal(db,actualEarly,earlyWorker);
                assertTrue(store.markSent(earlyPublisher,ConfirmEvidence.POSITIVE_ROUTED));
                assertEquals("SENT",db.getCollection(OUTBOX).find(eq("_id",actualEarly.executionId()+":0")).first().getString("status"));
                assertNull(channel.basicGet("qa.integrated.queue",true));
                assertEquals(3L,db.getCollection(ManualAdmissionStore.ADMISSIONS).countDocuments());
                for (Document bucket:db.getCollection(ManualAdmissionStore.USAGE).find()) assertEquals(3L,bucket.getLong("count"));
                assertEquals(5L,db.getCollection(ManualAdmissionStore.JOURNAL).countDocuments());
                assertEquals(5L,db.getCollection(ManualAdmissionStore.DELIVERY).countDocuments());
                System.out.println("PASS: genuine early LEASED delivery claims once with audit before SENT; no extra quota charge");
            } finally { db.drop(); }
        }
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
