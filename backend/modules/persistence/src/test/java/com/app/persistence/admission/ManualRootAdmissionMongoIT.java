package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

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
import static com.app.persistence.admission.ManualRootAdmission.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class ManualRootAdmissionMongoIT {
    @Test
    void actualMappedSessionAndMembershipResolveImmutablePinAndCommitQuotaAuditDispatch() {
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
            String name="wap_qa_manual_root_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            Instant now=Instant.parse("2026-12-31T12:00:00Z");
            ObjectId actor=new ObjectId(),memberId=new ObjectId(),orgId=new ObjectId(),workflow=new ObjectId();
            String org=orgId.toHexString(),wf=workflow.toHexString(),hash="a".repeat(64);
            byte[] key=new byte[32];
            var hmac=new AdmissionHmac(key);
            var policy=new ExecutionQuotaPolicy(1,ZoneId.of("UTC"),new ExecutionQuotaPolicy.Limits(2,2),
                    new ExecutionQuotaPolicy.Limits(0,0));
            var windows=CalendarQuotaWindows.at(policy,now);
            var daily=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.DAILY,windows.daily());
            var monthly=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            var store=new ManualRootAdmission(client,name,Clock.fixed(now,ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)),key);
            var context=new SourceAuthorityPreparation.BoundContext(actor,org,hash);
            try {
                for(String collection:List.of(CollectionNames.AUTH_SESSIONS,CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS,CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,
                        GUARDS,USAGE,ADMISSIONS,ROOTS,ScopedSourceWriteFence.COLLECTION,JOURNAL,DELIVERY,DISPATCH,SCHEMA))
                    db.createCollection(collection);
                var memberships=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                memberships.createIndex(new Document("userId",1).append("organizationId",1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                var versions=db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                versions.createIndex(new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),
                        new IndexOptions().name(VERSION_INDEX).unique(true));
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),new IndexOptions().unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1),
                        new IndexOptions().name(EVENT_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),new IndexOptions().unique(true));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),new IndexOptions().name(DELIVERY_INDEX).unique(true));
                db.getCollection(DISPATCH).createIndex(new Document("executionId",1).append("wakeGeneration",1),
                        new IndexOptions().name(DISPATCH_INDEX).unique(true));
                db.getCollection(SCHEMA).insertOne(preparationMarker());
                var sessions=db.getCollection(CollectionNames.AUTH_SESSIONS);
                sessions.insertOne(new Document("_id",hash).append("userId",actor).append("activeOrganizationId",org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                        .append("expiresAt",Date.from(now.plusSeconds(3600))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id",actor)
                        .append("signInMethod","OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin",false));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id",orgId));
                memberships.insertOne(new Document("_id",memberId).append("userId",actor)
                        .append("organizationId",org).append("role","MEMBER"));
                var definitions=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                definitions.insertOne(new Document("_id",workflow).append("organizationId",org)
                        .append("status","PUBLISHED").append("publishedVersion",1));
                var template=new MongoTemplate(client,name);
                template.insert(NativeGraphAdmissionFixture.compatible(org,wf,1));
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("organizationId",org)
                        .append("state","ACTIVE").append("quotaAccountingProtocol",1).append("continuityReady",true)
                        .append("revision",1L).append("admissionSequence",0L).append("quotaReadSequence",0L).append("zone","UTC")
                        .append("entitlementRevision",1L).append("entitlementDaily",2L).append("entitlementMonthly",2L)
                        .append("entitlementTestDaily",0L).append("entitlementTestMonthly",0L)
                        .append("daily",2L).append("monthly",2L).append("testDaily",0L).append("testMonthly",0L));
                var guards=db.getCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertMany(List.of(guard("actor:"+actor.toHexString()),guard("org:"+org)));
                for(var bucket:List.of(daily,monthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count",0L));

                var command=new Command(context,wf,null,"opaque-request-key");
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE,store.admit(command).decision()); // PREPARED is not READY
                assertEquals(0L,db.getCollection(ROOTS).countDocuments());
                assertEquals(0L,db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments());
                // Isolated positive fixture only: no production API can create READY.
                guards.updateMany(new Document(),set("state","READY"));
                var accepted=store.admit(command);
                assertEquals(ManualRootAdmission.Decision.ACCEPTED,accepted.decision());
                assertEquals(1,accepted.version());
                var root=db.getCollection(ROOTS).find(eq("_id",accepted.executionId())).first();
                assertEquals(org,root.getString("organizationId"));
                assertEquals(1,root.getInteger("workflowVersion"));
                assertEquals(actor.toHexString(),root.getString("createdBy"));
                String admission=root.getString("admissionId");
                var stored=db.getCollection(ADMISSIONS).find(eq("_id",admission)).first();
                assertEquals("CHARGED",stored.getString("quotaState"));
                assertFalse(stored.containsValue("opaque-request-key"));
                assertFalse(stored.containsValue(hash));
                var event=db.getCollection(JOURNAL).find(eq("_id",stored.getString("eventId"))).first();
                assertEquals(accepted.executionId(),event.getString("rootRunId"));
                var graph=NativeGraphBinding.readPair(root,stored).orElseThrow();
                assertTrue(graph.matches(event));
                assertEquals(1,stored.getInteger("admittedGraphProtocol"));
                assertFalse(root.toJson().contains("synthetic-literal"));
                assertFalse(stored.toJson().contains("synthetic-literal"));
                assertFalse(event.toJson().contains("synthetic-literal"));

                // The same version and compatible operation with a changed literal
                // must not be treated as an exact historical pending replay.
                var priorSnapshot=versions.find(eq("version",1)).first();
                versions.updateOne(eq("_id",priorSnapshot.get("_id")),set("tasks.0.parameters.inputData","different-valid-literal"));
                assertEquals(ManualRootAdmission.Decision.DENIED,store.admit(command).decision());
                versions.replaceOne(eq("_id",priorSnapshot.get("_id")),priorSnapshot);
                db.getCollection(ADMISSIONS).updateOne(eq("_id",admission),set("admittedSourceDigest","0".repeat(64)));
                assertEquals(ManualRootAdmission.Decision.DENIED,store.admit(command).decision());
                db.getCollection(ADMISSIONS).updateOne(eq("_id",admission),set("admittedSourceDigest",graph.digest()));
                assertEquals(ManualRootAdmission.Decision.REPLAYED,store.admit(command).decision());
                assertEquals(ManualRootAdmission.Decision.CONFLICT,store.admit(new Command(context,wf,1,"opaque-request-key")).decision());
                assertEquals(1L,db.getCollection(ROOTS).countDocuments());

                // A legitimate no-input manual WAIT graph is not in this native
                // deterministic subset. Rejection must precede any quota/root/audit mutation.
                template.insert(NativeGraphAdmissionFixture.unsupportedWait(org,wf,2));
                definitions.updateOne(eq("_id",workflow),set("publishedVersion",2));
                var guardBefore=db.getCollection(GUARDS).find(eq("_id",org)).first();
                var sourceBefore=guards.find(eq("_id","actor:"+actor.toHexString())).first();
                assertEquals(ManualRootAdmission.Decision.DENIED,store.admit(
                        new Command(context,wf,null,"unsupported-wait")).decision());
                assertEquals(guardBefore,db.getCollection(GUARDS).find(eq("_id",org)).first());
                assertEquals(sourceBefore,guards.find(eq("_id","actor:"+actor.toHexString())).first());
                assertEquals(1L,db.getCollection(ROOTS).countDocuments());
                assertEquals(1L,db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(1L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(1L,db.getCollection(DISPATCH).countDocuments());
                assertEquals(1L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE)
                        .find(eq("_id",daily.get("_id"))).first()));

                // Historical exact admitted graph remains independently replayable after republish.
                template.insert(NativeGraphAdmissionFixture.compatible(org,wf,3));
                definitions.updateOne(eq("_id",workflow),set("publishedVersion",3));
                assertEquals(1,store.admit(command).version());
                assertEquals(ManualRootAdmission.Decision.DENIED,store.admit(new Command(context,wf,1,"stale-explicit-pin")).decision());
                var fresh=store.admit(new Command(context,wf,null,"second-request"));
                assertEquals(ManualRootAdmission.Decision.ACCEPTED,fresh.decision());
                assertEquals(3,fresh.version());
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE,store.admit(new Command(context,wf,null,"over-cap")).decision());
                assertEquals(ManualRootAdmission.Decision.DENIED,store.admit(new Command(
                        new SourceAuthorityPreparation.BoundContext(actor,"foreign-org",hash),wf,null,"foreign")).decision());
                sessions.deleteOne(eq("_id",hash));
                assertEquals(ManualRootAdmission.Decision.DENIED,store.admit(command).decision());
                assertEquals(2L,db.getCollection(ROOTS).countDocuments());
                assertEquals(2L,db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(2L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(2L,db.getCollection(DISPATCH).countDocuments());
                assertEquals(2L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE).find(eq("_id",daily.get("_id"))).first()));
                assertEquals(2L,UsageBucketIdentity.verifiedCount(monthly,db.getCollection(USAGE).find(eq("_id",monthly.get("_id"))).first()));
            } finally { db.drop(); }
        }
    }

    private static Document guard(String id) {
        return new Document("_id",id).append("state","PREPARED").append("protocol",1)
                .append("authorityRevision",1L).append("serialization",0L);
    }
}
