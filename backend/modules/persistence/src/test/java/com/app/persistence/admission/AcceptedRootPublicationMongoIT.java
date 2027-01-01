package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ConnectionString;
import com.mongodb.MongoException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.CreateCollectionOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ValidationOptions;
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
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class AcceptedRootPublicationMongoIT {
    @Test
    void chargeJournalDeliveryAndDispatchCommitTogetherAndRollbackOnRealValidationFailure() {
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
            String rootA=UUID.randomUUID().toString(),rootB=UUID.randomUUID().toString(),rootC=UUID.randomUUID().toString();
            String idA="a".repeat(64),idB="b".repeat(64),idC="c".repeat(64);
            byte[] key=new byte[32];
            var hmac=new AdmissionHmac(key);
            var publication=new AcceptedRootPublication(client,name,key);
            var runner=new AdmissionTransactionRunner(client,Clock.fixed(now,ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)));
            var policy=new ExecutionQuotaPolicy(1,ZoneId.of("UTC"),new ExecutionQuotaPolicy.Limits(3,3),
                    new ExecutionQuotaPolicy.Limits(0,0));
            var windows=CalendarQuotaWindows.at(policy,now);
            var daily=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.DAILY,windows.daily());
            var monthly=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            try {
                for(String collection:List.of(GUARDS,USAGE,ADMISSIONS,ROOTS,ScopedSourceWriteFence.COLLECTION,JOURNAL,DELIVERY,SCHEMA))
                    db.createCollection(collection);
                // Actual late Mongo validator rejects only rootB's final dispatch insert.
                db.createCollection(DISPATCH,new CreateCollectionOptions().validationOptions(new ValidationOptions()
                        .validator(new Document("executionId",new Document("$ne",rootB)))));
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
                        .append("revision",1L).append("admissionSequence",0L).append("quotaReadSequence",0L).append("zone","UTC")
                        .append("entitlementRevision",1L).append("entitlementDaily",3L).append("entitlementMonthly",3L)
                        .append("entitlementTestDaily",0L).append("entitlementTestMonthly",0L)
                        .append("daily",3L).append("monthly",3L).append("testDaily",0L).append("testMonthly",0L));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(
                        guard("actor:"+actor.toHexString()),guard("org:"+org)));
                for(var bucket:List.of(daily,monthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count",0L));

                var unprepared=runner.run((session,time)->{
                    prepare(db,session,actor,org,idA,rootA);
                    return publication.chargeAndRecord(session,actor,org,idA,rootA,Pool.PRODUCTION,time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,unprepared);
                assertEquals(0L,db.getCollection(ROOTS).countDocuments());
                var oldMarker=preparationMarker();
                oldMarker.remove("admittedGraphProtocol");
                db.getCollection(SCHEMA).insertOne(oldMarker);
                var oldSchema=runner.run((session,time)->{
                    prepare(db,session,actor,org,idA,rootA);
                    return publication.chargeAndRecord(session,actor,org,idA,rootA,Pool.PRODUCTION,time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,oldSchema);
                db.getCollection(SCHEMA).replaceOne(eq("_id",MARKER),preparationMarker());
                var mismatchedGraph=runner.run((session,time)->{
                    prepare(db,session,actor,org,idA,rootA);
                    db.getCollection(ADMISSIONS).updateOne(session,eq("_id",idA),
                            set("admittedSourceDigest","0".repeat(64)));
                    return publication.chargeAndRecord(session,actor,org,idA,rootA,Pool.PRODUCTION,time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,mismatchedGraph);
                assertEquals(0L,db.getCollection(ROOTS).countDocuments());
                assertEquals(0L,db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(0L,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("admissionSequence"));
                assertEquals(0L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE)
                        .find(eq("_id",daily.get("_id"))).first()));

                var accepted=runner.run((session,time)->{
                    prepare(db,session,actor,org,idA,rootA);
                    return publication.chargeAndRecord(session,actor,org,idA,rootA,Pool.PRODUCTION,time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Committed.class,accepted);
                var receipt=((AdmissionTransactionRunner.Committed<Receipt>)accepted).value();
                assertEquals(Decision.CHARGED,receipt.decision());
                String event=receipt.eventId();
                assertEquals(event,db.getCollection(ADMISSIONS).find(eq("_id",idA)).first().getString("eventId"));
                var journal=db.getCollection(JOURNAL).find(eq("_id",event)).first();
                assertEquals("ROOT_ADMISSION",journal.getString("action"));
                assertEquals(org,journal.getString("organizationId"));
                assertEquals(actor.toHexString(),journal.getString("actorRef"));
                assertEquals(hmac.digest("accepted-event-v1",idA),journal.getString("operationEventKey"));
                assertFalse(journal.containsKey("metadata"));
                assertFalse(journal.containsKey("triggerInputs"));
                assertEquals("PENDING",db.getCollection(DELIVERY).find(eq("_id",event)).first().getString("status"));
                assertEquals("PENDING",db.getCollection(DISPATCH).find(eq("_id",rootA+":0")).first().getString("status"));
                assertTotals(db,daily,monthly);

                var replay=runner.run((session,time)->publication.chargeAndRecord(session,actor,org,idA,rootA,Pool.PRODUCTION,time));
                assertEquals(new AdmissionTransactionRunner.Committed<>(new Receipt(Decision.ALREADY_CHARGED,event),now),replay);
                assertTotals(db,daily,monthly);

                var rejected=runner.run((session,time)->{
                    prepare(db,session,actor,org,idB,rootB);
                    var failure=assertThrows(MongoException.class,()->publication.chargeAndRecord(session,actor,org,idB,rootB,Pool.PRODUCTION,time));
                    assertEquals(121,failure.getCode());
                    throw failure;
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,rejected);
                assertNull(db.getCollection(ROOTS).find(eq("_id",rootB)).first());
                assertNull(db.getCollection(ADMISSIONS).find(eq("_id",idB)).first());
                assertTotals(db,daily,monthly);

                // Lost or altered evidence is not silently reconstructed on replay.
                db.getCollection(DISPATCH).updateOne(eq("_id",rootA+":0"),set("status","PUBLISHED"));
                var tampered=runner.run((session,time)->publication.chargeAndRecord(session,actor,org,idA,rootA,Pool.PRODUCTION,time));
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,tampered);
                assertTotals(db,daily,monthly);
                db.getCollection(DISPATCH).dropIndex(DISPATCH_INDEX);
                var missingIndex=runner.run((session,time)->{
                    prepare(db,session,actor,org,idC,rootC);
                    return publication.chargeAndRecord(session,actor,org,idC,rootC,Pool.PRODUCTION,time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,missingIndex);
                assertNull(db.getCollection(ROOTS).find(eq("_id",rootC)).first());
                assertTotals(db,daily,monthly);
            } finally { db.drop(); }
        }
    }

    private static Document guard(String id) {
        return new Document("_id",id).append("state","READY").append("protocol",1)
                .append("authorityRevision",1L).append("serialization",0L);
    }
    private static void prepare(MongoDatabase db,ClientSession session,ObjectId actor,String org,String id,String root) {
        // Non-worker synthetic publication fixture; never an actual source authorization.
        var graph=NativeGraphAdmissionFixture.syntheticBinding(org);
        db.getCollection(ADMISSIONS).insertOne(session,graph.stamp(new Document("_id",id)
                .append("organizationId",org).append("actorRef",actor.toHexString()).append("originNamespace","MANUAL_V1")
                .append("rootExecutionId",root).append("workflowId","wf").append("workflowDefinitionId","wf")
                .append("workflowVersion",1).append("pool","PRODUCTION").append("quotaAccountingProtocol",1).append("quotaState","PREPARED")));
        db.getCollection(ROOTS).insertOne(session,graph.stamp(new Document("_id",root).append("organizationId",org)
                .append("createdBy",actor.toHexString()).append("admissionId",id).append("workflowId","wf")
                .append("workflowDefinitionId","wf").append("workflowVersion",1).append("pool","PRODUCTION")
                .append("status","QUEUED").append("executionType","ASYNC").append("triggeredBy","MANUAL")
                .append("wakeGeneration",0L).append("workerFence",0L)));
    }
    private static void assertTotals(MongoDatabase db,Document daily,Document monthly) {
        assertEquals(1L,db.getCollection(ROOTS).countDocuments());
        assertEquals(1L,db.getCollection(ADMISSIONS).countDocuments());
        assertEquals(1L,db.getCollection(JOURNAL).countDocuments());
        assertEquals(1L,db.getCollection(DELIVERY).countDocuments());
        assertEquals(1L,db.getCollection(DISPATCH).countDocuments());
        assertEquals(1L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE).find(eq("_id",daily.get("_id"))).first()));
        assertEquals(1L,UsageBucketIdentity.verifiedCount(monthly,db.getCollection(USAGE).find(eq("_id",monthly.get("_id"))).first()));
        assertEquals(1L,db.getCollection(GUARDS).find(eq("_id","tenant-a")).first().getLong("admissionSequence"));
    }
}
