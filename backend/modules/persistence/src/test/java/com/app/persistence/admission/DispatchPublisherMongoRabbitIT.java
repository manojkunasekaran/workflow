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
                        .append("revision",1L).append("zone","UTC").append("daily",2L).append("monthly",2L)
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
                var delivered=channel.basicGet("qa.integrated.queue",true);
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
                System.out.println("PASS: real routed confirm marks SENT; expired fence publishes nothing; mandatory return retains then quarantines; execution roots unchanged");
            } finally { db.drop(); }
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
