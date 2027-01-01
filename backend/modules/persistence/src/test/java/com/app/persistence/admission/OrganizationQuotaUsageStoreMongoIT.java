package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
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
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.AcceptedRootQuotaAccounting.*;
import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class OrganizationQuotaUsageStoreMongoIT {
    @Test
    void authorizedSnapshotReadsActualCommittedCountersOnlyAfterAuditAndNeverRecharges() throws Exception {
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
            String name="wap_qa_audited_quota_usage_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            String org=new ObjectId().toHexString();
            ObjectId actor=new ObjectId(), membership=new ObjectId();
            String hash="a".repeat(64), admission="b".repeat(64), root=UUID.randomUUID().toString();
            Instant now=Instant.parse("2026-03-08T16:00:00Z");
            byte[] key=new byte[32];
            var limits=new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20));
            var hmac=new AdmissionHmac(key);
            var publication=new AcceptedRootPublication(client,name,key);
            var runner=new AdmissionTransactionRunner(client,Clock.fixed(now,ZoneOffset.UTC),limits);
            var usage=new OrganizationQuotaUsageStore(client,name,Clock.fixed(now,ZoneOffset.UTC),limits,key);
            var policy=new ExecutionQuotaPolicy(1,ZoneId.of("America/New_York"),new ExecutionQuotaPolicy.Limits(3,4),
                    new ExecutionQuotaPolicy.Limits(Long.MAX_VALUE,Long.MAX_VALUE));
            var windows=CalendarQuotaWindows.at(policy,now);
            var daily=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,policy.zone().getId(),
                    UsageBucketIdentity.Metric.DAILY,windows.daily());
            var monthly=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,policy.zone().getId(),
                    UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            var testDaily=UsageBucketIdentity.document(hmac,org,Pool.TEST,policy.zone().getId(),
                    UsageBucketIdentity.Metric.DAILY,windows.daily());
            var testMonthly=UsageBucketIdentity.document(hmac,org,Pool.TEST,policy.zone().getId(),
                    UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            try {
                for(String collection:List.of(GUARDS,USAGE,ADMISSIONS,ROOTS,ScopedSourceWriteFence.COLLECTION,
                        JOURNAL,DELIVERY,DISPATCH,SCHEMA,CollectionNames.AUTH_SESSIONS,
                        CollectionNames.USER_ACCOUNTS,CollectionNames.ORGANIZATIONS,CollectionNames.ORGANIZATION_MEMBERSHIPS))
                    db.createCollection(collection);
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(
                        new Document("userId",1).append("organizationId",1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),
                        new IndexOptions().name(OrganizationQuotaUsageStore.BUCKET_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1),
                        new IndexOptions().name(EVENT_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),new IndexOptions().unique(true));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),new IndexOptions().name(DELIVERY_INDEX).unique(true));
                db.getCollection(DISPATCH).createIndex(new Document("executionId",1).append("wakeGeneration",1),
                        new IndexOptions().name(DISPATCH_INDEX).unique(true));
                db.getCollection(CollectionNames.AUTH_SESSIONS).insertOne(new Document("_id",hash).append("userId",actor)
                        .append("activeOrganizationId",org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("expiresAt",Date.from(now.plusSeconds(3600))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id",actor)
                        .append("signInMethod","OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin",false));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id",new ObjectId(org)));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).insertOne(new Document("_id",membership)
                        .append("userId",actor).append("organizationId",org).append("role","ORGANIZATION_ADMIN"));
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("organizationId",org)
                        .append("state","ACTIVE").append("quotaAccountingProtocol",1).append("continuityReady",true)
                        .append("revision",1L).append("admissionSequence",0L).append("quotaReadSequence",0L)
                        .append("entitlementRevision",1L).append("entitlementDaily",3L).append("entitlementMonthly",4L)
                        .append("entitlementTestDaily",Long.MAX_VALUE).append("entitlementTestMonthly",Long.MAX_VALUE)
                        .append("zone",policy.zone().getId()).append("daily",3L).append("monthly",4L)
                        .append("testDaily",Long.MAX_VALUE).append("testMonthly",Long.MAX_VALUE));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(
                        guard("actor:"+actor.toHexString()),guard("org:"+org)));
                for(var bucket:List.of(daily,monthly,testDaily,testMonthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count",0L));
                db.getCollection(SCHEMA).insertOne(AcceptedRootPublication.preparationMarker());
                var bound=new SourceAuthorityPreparation.BoundContext(actor,org,hash);

                var accepted=runner.run((session,time)->{
                    prepare(db,session,actor,org,admission,root);
                    return publication.chargeAndRecord(session,actor,org,admission,root,Pool.PRODUCTION,time);
                });
                assertInstanceOf(AdmissionTransactionRunner.Committed.class,accepted);
                assertTotals(db,org,daily,monthly,testDaily,testMonthly,0L,1L);

                // No audit schema marker: never disclose real counters.
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class,usage.read(bound,UUID.randomUUID()));
                db.getCollection(SCHEMA).insertOne(OrganizationQuotaUsageStore.preparationMarker());
                String orgGuard=ScopedSourceWriteFence.Scope.organization(org).guardId();
                db.getCollection(ScopedSourceWriteFence.COLLECTION).updateOne(eq("_id",orgGuard),set("state","PREPARED"));
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class,usage.read(bound,UUID.randomUUID()));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).updateOne(eq("_id",orgGuard),set("state","READY"));
                assertTotals(db,org,daily,monthly,testDaily,testMonthly,0L,1L);

                UUID operation=UUID.randomUUID();
                var available=assertInstanceOf(OrganizationQuotaUsageStore.Available.class,usage.read(bound,operation));
                var snapshot=available.snapshot();
                assertEquals("1",snapshot.revision());
                assertEquals("America/New_York",snapshot.zone());
                assertEquals("1",snapshot.production().daily().accepted());
                assertEquals("2",snapshot.production().daily().remaining());
                assertEquals("3",snapshot.production().monthly().remaining());
                assertEquals("0",snapshot.test().daily().accepted());
                assertEquals(Long.toString(Long.MAX_VALUE),snapshot.test().monthly().cap());
                assertEquals("2026-03-08T05:00:00Z",snapshot.production().daily().windowStartUtc());
                assertEquals("2026-03-09T04:00:00Z",snapshot.production().daily().nextResetUtc());
                var mapper=new ObjectMapper();
                var json=mapper.valueToTree(available);
                assertEquals(2,json.size());
                assertEquals("available",json.get("status").asText());
                assertEquals(5,json.get("snapshot").size());
                assertTrue(json.at("/snapshot/production/daily/accepted").isTextual());
                assertEquals("1",json.at("/snapshot/production/daily/accepted").asText());
                assertFalse(mapper.writeValueAsString(available).contains(org));
                assertFalse(mapper.writeValueAsString(available).contains(hash));
                var event=db.getCollection(JOURNAL).find(eq("action","QUOTA_USAGE_ACCESS_AUTHORIZED")).first();
                assertNotNull(event);
                assertEquals(org,event.getString("organizationId"));
                assertEquals(actor.toHexString(),event.getString("actorRef"));
                assertEquals(hmac.digest("quota-read-v1",org,actor.toHexString(),operation.toString()),
                        event.getString("operationEventKey"));
                assertEquals("ACCEPTED",event.getString("outcome"));
                assertFalse(event.containsKey("metadata"));
                assertFalse(event.toJson().contains(hash));
                assertFalse(event.toJson().contains(operation.toString()));
                assertEquals("PENDING",db.getCollection(DELIVERY).find(eq("_id",event.get("_id"))).first().getString("status"));
                assertTotals(db,org,daily,monthly,testDaily,testMonthly,1L,2L);

                var replay=usage.read(bound,operation);
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class,replay);
                assertEquals("{\"status\":\"unavailable\"}",mapper.writeValueAsString(replay));
                var foreign=usage.read(new SourceAuthorityPreparation.BoundContext(actor,"foreign-org",hash),UUID.randomUUID());
                assertInstanceOf(OrganizationQuotaUsageStore.Denied.class,foreign);
                assertEquals("{\"status\":\"denied\"}",mapper.writeValueAsString(foreign));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(eq("_id",membership),set("role","MEMBER"));
                assertInstanceOf(OrganizationQuotaUsageStore.Denied.class,usage.read(bound,UUID.randomUUID()));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(eq("_id",membership),set("role","ORGANIZATION_ADMIN"));
                db.getCollection(CollectionNames.AUTH_SESSIONS).updateOne(eq("_id",hash),set("expiresAt",Date.from(now)));
                assertInstanceOf(OrganizationQuotaUsageStore.Denied.class,usage.read(bound,UUID.randomUUID()));
                db.getCollection(CollectionNames.AUTH_SESSIONS).updateOne(eq("_id",hash),set("expiresAt",Date.from(now.plusSeconds(3600))));
                assertTotals(db,org,daily,monthly,testDaily,testMonthly,1L,2L);

                // Never infer missing zero or use an unverified index.
                db.getCollection(USAGE).deleteOne(eq("_id",testDaily.get("_id")));
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class,usage.read(bound,UUID.randomUUID()));
                assertNull(db.getCollection(USAGE).find(eq("_id",testDaily.get("_id"))).first());
                db.getCollection(USAGE).insertOne(new Document(testDaily).append("count",0L));
                db.getCollection(USAGE).dropIndex(OrganizationQuotaUsageStore.BUCKET_INDEX);
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class,usage.read(bound,UUID.randomUUID()));
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),
                        new IndexOptions().name(OrganizationQuotaUsageStore.BUCKET_INDEX).unique(true));
                assertTotals(db,org,daily,monthly,testDaily,testMonthly,1L,2L);

                // Late actual Mongo validator rejects delivery after journal and both guard writes.
                long actorSerial=db.getCollection(ScopedSourceWriteFence.COLLECTION)
                        .find(eq("_id","actor:"+actor.toHexString())).first().getLong("serialization");
                db.runCommand(new Document("collMod",DELIVERY)
                        .append("validator",new Document("sinkId",new Document("$ne","CANONICAL_PROJECTION"))));
                assertInstanceOf(OrganizationQuotaUsageStore.Unavailable.class,usage.read(bound,UUID.randomUUID()));
                assertTotals(db,org,daily,monthly,testDaily,testMonthly,1L,2L);
                assertEquals(actorSerial,db.getCollection(ScopedSourceWriteFence.COLLECTION)
                        .find(eq("_id","actor:"+actor.toHexString())).first().getLong("serialization"));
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
    private static void assertTotals(MongoDatabase db,String org,Document daily,Document monthly,
                                     Document testDaily,Document testMonthly,long readSequence,long events) {
        assertEquals(1L,db.getCollection(ROOTS).countDocuments());
        assertEquals(1L,db.getCollection(ADMISSIONS).countDocuments());
        assertEquals(events,db.getCollection(JOURNAL).countDocuments());
        assertEquals(events,db.getCollection(DELIVERY).countDocuments());
        assertEquals(1L,db.getCollection(DISPATCH).countDocuments());
        assertEquals(1L,count(db,daily)); assertEquals(1L,count(db,monthly));
        assertEquals(0L,count(db,testDaily)); assertEquals(0L,count(db,testMonthly));
        var policy=db.getCollection(GUARDS).find(eq("_id",org)).first();
        assertEquals(1L,policy.getLong("admissionSequence"));
        assertEquals(readSequence,policy.getLong("quotaReadSequence"));
    }
    private static long count(MongoDatabase db,Document bucket) {
        return UsageBucketIdentity.verifiedCount(bucket,db.getCollection(USAGE).find(eq("_id",bucket.get("_id"))).first());
    }
}
