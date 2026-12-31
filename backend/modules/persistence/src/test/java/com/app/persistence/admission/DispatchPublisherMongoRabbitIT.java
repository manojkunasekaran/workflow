package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ConnectionString;
import com.app.common.model.dispatch.DispatchPublishPort;
import com.app.messaging.dispatch.RabbitDispatchPublishPort;
import com.rabbitmq.client.ConnectionFactory;
import java.util.concurrent.atomic.AtomicLong;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.AcceptedRootQuotaAccounting.*;
import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class DispatchPublisherMongoRabbitIT {
    @Test
    void actualPublishedRootsUseRealConfirmOrFreezeWithoutResend() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try(var client=MongoClients.create(uri)) {
            var hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_root_publication_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            String org="tenant-a";
            ObjectId actor=new ObjectId();
            Instant now=Instant.parse("2026-12-31T12:00:00Z");
            String rootA=UUID.randomUUID().toString(),rootB=UUID.randomUUID().toString(),rootC=UUID.randomUUID().toString(),rootD=UUID.randomUUID().toString();
            String idA="a".repeat(64),idB="b".repeat(64),idC="c".repeat(64),idD="d".repeat(64);
            byte[] key=new byte[32];
            var hmac=new AdmissionHmac(key);
            var publication=new AcceptedRootPublication(client,name,key);
            var runner=new AdmissionTransactionRunner(client,Clock.fixed(now,ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)));
            var policy=new ExecutionQuotaPolicy(1,ZoneId.of("UTC"),new ExecutionQuotaPolicy.Limits(4,4),
                    new ExecutionQuotaPolicy.Limits(0,0));
            var windows=CalendarQuotaWindows.at(policy,now);
            var daily=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.DAILY,windows.daily());
            var monthly=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            try {
                for(String collection:List.of(GUARDS,USAGE,ADMISSIONS,ROOTS,ScopedSourceWriteFence.COLLECTION,JOURNAL,DELIVERY,SCHEMA))
                    db.createCollection(collection);
                db.createCollection(DISPATCH);
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),new IndexOptions().unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1),
                        new IndexOptions().name(EVENT_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),new IndexOptions().unique(true));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),new IndexOptions().name(DELIVERY_INDEX).unique(true));
                db.getCollection(DISPATCH).createIndex(new Document("executionId",1).append("wakeGeneration",1),
                        new IndexOptions().name(DISPATCH_INDEX).unique(true));
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("organizationId",org)
                        .append("state","ACTIVE").append("quotaAccountingProtocol",1).append("continuityReady",true)
                        .append("revision",1L).append("admissionSequence",0L).append("zone","UTC")
                        .append("daily",4L).append("monthly",4L).append("testDaily",0L).append("testMonthly",0L));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(
                        guard("actor:"+actor.toHexString()),guard("org:"+org)));
                for(var bucket:List.of(daily,monthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count",0L));

                db.getCollection(SCHEMA).insertOne(preparationMarker());
                for(var ids: List.of(List.of(idA,rootA),List.of(idB,rootB),List.of(idC,rootC),List.of(idD,rootD))) {
                    var result=runner.run((session,time)->{
                        prepare(db,session,actor,org,ids.get(0),ids.get(1));
                        return publication.chargeAndRecord(session,actor,org,ids.get(0),ids.get(1),Pool.PRODUCTION,time);
                    });
                    assertInstanceOf(AdmissionTransactionRunner.Committed.class,result);
                }
                // Snapshot actual product-published records: publisher must not mutate them.
                var beforeRoots=db.getCollection(ROOTS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var beforeLedger=db.getCollection(ADMISSIONS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var beforeJournal=db.getCollection(JOURNAL).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var beforeDelivery=db.getCollection(DELIVERY).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var clock=new MutableClock(now);
                var store=new DispatchOutboxStore(db,clock,Duration.ofSeconds(30),3);
                var intentA=new DispatchOutboxStore.Intent(org,rootA,0);
                var intentB=new DispatchOutboxStore.Intent(org,rootB,0);
                var intentC=new DispatchOutboxStore.Intent(org,rootC,0);
                var intentD=new DispatchOutboxStore.Intent(org,rootD,0);
                assertThrows(DispatchOutboxStore.Unavailable.class,()->store.claim(intentA,"owner"));
                db.getCollection(SCHEMA).insertOne(DispatchOutboxStore.preparationMarker());
                assertTrue(store.claim(new DispatchOutboxStore.Intent("foreign",rootA,0),"owner").isEmpty());

                String rabbitPort=System.getenv("WAP_QA_RABBIT_PORT");
                assertNotNull(rabbitPort);
                assertTrue(rabbitPort.matches("[0-9]{1,5}"));
                assertTrue(Integer.parseInt(rabbitPort)>0 && Integer.parseInt(rabbitPort)<=65535);
                ConnectionFactory factory=new ConnectionFactory();
                factory.setHost("127.0.0.1"); factory.setPort(Integer.parseInt(rabbitPort));
                factory.setUsername("wap_qa"); factory.setPassword("synthetic_fixture_only");
                factory.setVirtualHost("wap_qa"); factory.setAutomaticRecoveryEnabled(false);
                factory.setTopologyRecoveryEnabled(false); factory.setConnectionTimeout(5000);
                factory.setHandshakeTimeout(5000); factory.setChannelRpcTimeout(5000);
                try(var connection=factory.newConnection("wap-product-dispatch");var channel=connection.createChannel()) {
                    channel.exchangeDeclare("qa.product.dispatch","direct",true);
                    channel.queueDeclare("qa.product.dispatch.queue",true,false,false,null);
                    channel.queueBind("qa.product.dispatch.queue","qa.product.dispatch","routed");
                    var rabbit=new RabbitDispatchPublishPort(connection,"qa.product.dispatch","routed");
                    var publisher=new DispatchLeasePublisher(store,rabbit,clock);
                    var stale=store.claim(intentA,"first").orElseThrow();
                    clock.advance(Duration.ofSeconds(30));
                    var fresh=store.claim(intentA,"second").orElseThrow();
                    assertTrue(fresh.fence()>stale.fence());
                    assertEquals(DispatchLeasePublisher.Outcome.STALE_OR_UNCERTAIN,publisher.publish(stale,Duration.ofSeconds(10)));
                    assertNull(channel.basicGet("qa.product.dispatch.queue",true));
                    assertEquals(DispatchLeasePublisher.Outcome.SENT,publisher.publish(fresh,Duration.ofSeconds(10)));
                    assertEquals("SENT",state(db,rootA));
                    assertMessage(channel.basicGet("qa.product.dispatch.queue",true),rootA);
                    assertTrue(store.claim(intentA,"third").isEmpty());

                    var returned=new DispatchLeasePublisher(store,
                            new RabbitDispatchPublishPort(connection,"qa.product.dispatch","unrouted"),clock);
                    assertEquals(DispatchLeasePublisher.Outcome.BLOCKED,returned.publish(store.claim(intentB,"owner").orElseThrow(),Duration.ofSeconds(10)));
                    assertEquals("BLOCKED",state(db,rootB));
                    assertEquals("UNROUTABLE",db.getCollection(DISPATCH).find(eq("_id",rootB+":0")).first().getString("lastReason"));
                    assertTrue(store.claim(intentB,"owner").isEmpty());
                    assertNull(channel.basicGet("qa.product.dispatch.queue",true));

                    // Simulate lost application evidence AFTER a genuine broker-confirmed route.
                    // This is not a network-lost-confirm test, nor a business execution.
                    DispatchPublishPort lostEvidence=(envelope,timeout)->{
                        assertEquals(DispatchPublishPort.Result.ROUTED,rabbit.publish(envelope,timeout));
                        return DispatchPublishPort.Result.AMBIGUOUS;
                    };
                    var ambiguous=new DispatchLeasePublisher(store,lostEvidence,clock);
                    assertEquals(DispatchLeasePublisher.Outcome.BLOCKED,ambiguous.publish(store.claim(intentC,"owner").orElseThrow(),Duration.ofSeconds(10)));
                    assertMessage(channel.basicGet("qa.product.dispatch.queue",true),rootC);
                    assertEquals("RECONCILIATION_REQUIRED",state(db,rootC));
                    assertTrue(store.claim(intentC,"owner").isEmpty());

                    // Crash after confirmed beginPublish, before database settlement. Even
                    // though this fixture sends nothing here, the durable state is uncertain.
                    var expired=store.claim(intentD,"owner").orElseThrow();
                    assertTrue(store.beginPublish(expired));
                    clock.advance(Duration.ofSeconds(30));
                    assertTrue(store.claim(intentD,"replacement").isEmpty());
                    assertFalse(store.markRouted(expired));
                    assertTrue(store.freezeExpiredPublishing(intentD));
                    assertEquals("RECONCILIATION_REQUIRED",state(db,rootD));
                    assertTrue(store.claim(intentD,"replacement").isEmpty());
                    assertNull(channel.basicGet("qa.product.dispatch.queue",true));
                }
                assertEquals(beforeRoots,db.getCollection(ROOTS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(beforeLedger,db.getCollection(ADMISSIONS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(beforeJournal,db.getCollection(JOURNAL).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(beforeDelivery,db.getCollection(DELIVERY).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(4L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE).find(eq("_id",daily.get("_id"))).first()));
                assertEquals(4L,UsageBucketIdentity.verifiedCount(monthly,db.getCollection(USAGE).find(eq("_id",monthly.get("_id"))).first()));
                System.out.println("PASS: actual product accepted roots, real Rabbit mandatory confirm/return and conservative fenced unknown dispatch");
            } finally { db.drop(); }
        }
    }
    private static String state(MongoDatabase db,String root) {
        return db.getCollection(DISPATCH).find(eq("_id",root+":0")).first().getString("status");
    }
    private static void assertMessage(com.rabbitmq.client.GetResponse message,String root) throws Exception {
        assertNotNull(message);
        assertEquals(root+":0",message.getProps().getMessageId());
        assertEquals(2,message.getProps().getDeliveryMode());
        var tree=new com.fasterxml.jackson.databind.ObjectMapper().readTree(message.getBody());
        assertEquals(4,tree.size());
        assertEquals(1,tree.get("schemaVersion").intValue());
        assertEquals(root,tree.get("executionId").textValue());
        assertEquals(0L,tree.get("wakeGeneration").longValue());
        assertEquals(root+":0",tree.get("intentId").textValue());
    }
    private static final class MutableClock extends Clock {
        private final AtomicLong millis;
        MutableClock(Instant initial) { millis=new AtomicLong(initial.toEpochMilli()); }
        void advance(Duration duration) { millis.addAndGet(duration.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if(!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException();
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    }

    private static Document guard(String id) {
        return new Document("_id",id).append("state","READY").append("protocol",1)
                .append("authorityRevision",1L).append("serialization",0L);
    }
    private static void prepare(MongoDatabase db,ClientSession session,ObjectId actor,String org,String id,String root) {
        db.getCollection(ADMISSIONS).insertOne(session,new Document("_id",id)
                .append("organizationId",org).append("actorRef",actor.toHexString()).append("originNamespace","MANUAL_V1")
                .append("rootExecutionId",root).append("workflowId","wf").append("workflowDefinitionId","wf")
                .append("workflowVersion",1).append("pool","PRODUCTION").append("quotaAccountingProtocol",1).append("quotaState","PREPARED"));
        db.getCollection(ROOTS).insertOne(session,new Document("_id",root).append("organizationId",org)
                .append("createdBy",actor.toHexString()).append("admissionId",id).append("workflowId","wf")
                .append("workflowDefinitionId","wf").append("workflowVersion",1).append("pool","PRODUCTION")
                .append("status","QUEUED").append("executionType","ASYNC").append("triggeredBy","MANUAL")
                .append("wakeGeneration",0L).append("workerFence",0L));
    }
}
