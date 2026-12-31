package com.app.persistence.ai;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.*;
import com.app.common.enums.WorkflowStatus;
import com.app.common.model.ai.AiDraftProposalParser;
import com.app.common.model.ai.AiReviewAuthority;
import com.mongodb.ConnectionString;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoClient;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import static com.app.common.model.ai.AiReviewAuthority.*;
import static com.app.persistence.ai.MongoAiReviewFixtureReader.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class MongoAiReviewFixtureReaderIT {
    private static final byte[] CONTROLLED_RESPONSE = """
            {"schemaVersion":1,"trigger":"MANUAL","tasks":[
              {"taskId":"step_1","type":"WAIT","nextTaskId":null,"parameters":{"duration":1500}}
            ]}
            """.getBytes(StandardCharsets.UTF_8);

    @Test void actualMappedSourceAndSyntheticMonotonicGuardDenyStaleAndForeignReview() {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int p=Integer.parseInt(port); assertTrue(p>0&&p<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+p+
                "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"+
                "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try(var client=MongoClients.create(uri); var writer=MongoClients.create(uri)) {
            var hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_ai_review_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name); var write=writer.getDatabase(name);
            var template=new MongoTemplate(client,name);
            try {
                String orgA=new ObjectId().toHexString(), orgB="qa-org-B";
                var user=new UserAccount(); user.setId(new ObjectId()); user.setSignInMethod(SignInMethod.OAUTH); template.insert(user);
                var org=new Organization(); org.setId(orgA); org.setName("QA A"); template.insert(org);
                var other=new Organization(); other.setId(orgB); other.setName("QA B"); template.insert(other);
                var member=new OrganizationMembership();member.setId(new ObjectId());member.setOrganizationId(orgA);
                member.setUserId(user.getId());member.setRole(OrganizationRole.ORGANIZATION_ADMIN);template.insert(member);
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                String workflow=UUID.randomUUID().toString(), cred=new ObjectId().toHexString();
                var definition=WorkflowDefinition.builder().id(workflow).organizationId(orgA).status(WorkflowStatus.DRAFT)
                        .draftVersion(7).name("original fixture draft").build(); template.insert(definition);
                var connection=new IntegrationCredential(); connection.setId(cred);connection.setOrganizationId(orgA);
                connection.setUserId(user.getId().toHexString());connection.setCredentialScope(CredentialScope.PERSONAL);
                connection.setConnectorId("gemini");connection.setConnectionStatus(ConnectionStatus.ACTIVE);template.insert(connection);
                // No secret fields or keys are required or seeded; metadata only.
                var defs=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var creds=db.getCollection(CollectionNames.INTEGRATION_CREDENTIALS);
                var guards=db.getCollection(GUARDS);
                var memberRows=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                var actor=new Actor(orgA,user.getId().toHexString()); var request=new Request(workflow,7,81,cred,Provider.GEMINI);
                assertEquals(actor.userId(),creds.find(eq("_id",new ObjectId(cred))).first().get("userId"));
                assertEquals(Integer.valueOf(7),defs.find(eq("_id",workflow)).first().get("draftVersion"));
                assertEquals("ORGANIZATION_ADMIN",memberRows.find(eq("_id",member.getId())).first().get("role"));
                var gate=new AiReviewAuthority(new MongoAiReviewFixtureReader(client,name,actor,Duration.ofSeconds(2)),
                        AiDraftProposalParser.Limits.defaults());
                assertTrue(gate.begin(actor,request).isEmpty()); // no synthetic readiness, baseline cannot self-enable
                String id=guardId(actor,request);
                guards.insertOne(new Document("_id",id).append("organizationId",orgA).append("actorId",actor.userId())
                        .append("workflowId",workflow).append("credentialId",cred).append("fixtureReady",true)
                        .append("reviewGranted",true).append("draftVersion",7).append("editEpoch",81L)
                        .append("authorityEpoch",1L).append("credentialEpoch",1L).append("provider","GEMINI").append("reviewSerial",0L));
                var before=defs.find(eq("_id",workflow)).first();
                var beforeCred=creds.find(eq("_id",new ObjectId(cred))).first();
                var beforeGuard=guards.find(eq("_id",id)).first();
                var ticket=gate.begin(actor,request).orElseThrow();
                var result=gate.complete(actor,ticket,CONTROLLED_RESPONSE).orElseThrow();
                assertEquals("WAIT",result.tasks().getFirst().type());
                assertEquals(before,defs.find(eq("_id",workflow)).first());
                assertEquals(beforeCred,creds.find(eq("_id",new ObjectId(cred))).first());
                assertEquals(beforeGuard,guards.find(eq("_id",id)).first());
                assertFalse(db.listCollectionNames().into(new java.util.ArrayList<>()).contains(CollectionNames.WORKFLOW_AUDIT_LOGS));
                assertTrue(gate.begin(new Actor(orgB,actor.userId()),request).isEmpty());
                var otherGate=new AiReviewAuthority(new MongoAiReviewFixtureReader(client,name,new Actor(orgB,actor.userId()),Duration.ofSeconds(2)),
                        AiDraftProposalParser.Limits.defaults());
                assertTrue(otherGate.begin(new Actor(orgB,actor.userId()),request).isEmpty());
                assertTrue(gate.begin(actor,new Request(workflow,7,81,cred,Provider.OPENAI)).isEmpty());
                exerciseAuditedOperation(client,writer,name,actor,request,id);

                // Every simulated writer is explicit and transactionally updates its synthetic epoch.
                var old=gate.begin(actor,request).orElseThrow();
                try(var s=writer.startSession()) {
                    s.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
                            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                    write.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).updateOne(s,eq("_id",workflow),set("name","edited same draftVersion"));
                    write.getCollection(GUARDS).updateOne(s,eq("_id",id),inc("editEpoch",1L));s.commitTransaction();
                }
                assertTrue(gate.complete(actor,old,CONTROLLED_RESPONSE).isEmpty());
                assertTrue(gate.begin(actor,request).isEmpty());
                var next=new Request(workflow,7,82,cred,Provider.GEMINI);
                var rotating=gate.begin(actor,next).orElseThrow();
                transact(writer,name,id,cred,member.getId(),true);
                assertTrue(gate.complete(actor,rotating,CONTROLLED_RESPONSE).isEmpty());
                var revoked=gate.begin(actor,next).orElseThrow();
                transact(writer,name,id,cred,member.getId(),false);
                assertTrue(gate.complete(actor,revoked,CONTROLLED_RESPONSE).isEmpty());
                assertTrue(gate.begin(actor,next).isEmpty());
                // Actual source role restored; a malformed readiness field must still fail closed.
                memberRows.updateOne(eq("_id",member.getId()),set("role","ORGANIZATION_ADMIN"));
                guards.updateOne(eq("_id",id),set("credentialEpoch",3)); // BSON INT32 instead of INT64
                assertTrue(gate.begin(actor,next).isEmpty());
                guards.updateOne(eq("_id",id),set("credentialEpoch",3L));
                creds.updateOne(eq("_id",new ObjectId(cred)),set("credentialScope","PLATFORM"));
                assertTrue(gate.begin(actor,next).isEmpty());
                creds.updateOne(eq("_id",new ObjectId(cred)),combine(set("credentialScope","PERSONAL"),set("organizationId",orgB)));
                assertTrue(gate.begin(actor,next).isEmpty());
                creds.updateOne(eq("_id",new ObjectId(cred)),set("organizationId",orgA));
                assertTrue(gate.begin(actor,next).isPresent());
                var removed=gate.begin(actor,next).orElseThrow();
                try(var s=writer.startSession()) {
                    s.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
                            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                    write.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).deleteOne(s,eq("_id",member.getId()));
                    write.getCollection(GUARDS).updateOne(s,eq("_id",id),inc("authorityEpoch",1L));
                    s.commitTransaction();
                }
                assertTrue(gate.complete(actor,removed,CONTROLLED_RESPONSE).isEmpty());
                assertTrue(gate.begin(actor,next).isEmpty());
                template.insert(member);
                var deactivated=gate.begin(actor,next).orElseThrow();
                try(var s=writer.startSession()) {
                    s.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
                            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                    write.getCollection(CollectionNames.INTEGRATION_CREDENTIALS).updateOne(s,eq("_id",new ObjectId(cred)),set("connectionStatus","REVOKED"));
                    write.getCollection(GUARDS).updateOne(s,eq("_id",id),inc("credentialEpoch",1L));
                    s.commitTransaction();
                }
                assertTrue(gate.complete(actor,deactivated,CONTROLLED_RESPONSE).isEmpty());
                assertTrue(gate.begin(actor,next).isEmpty());
                creds.updateOne(eq("_id",new ObjectId(cred)),set("connectionStatus","ACTIVE"));
                assertTrue(gate.begin(actor,next).isPresent());
                memberRows.dropIndex(MEMBER_INDEX);
                assertTrue(gate.begin(actor,next).isEmpty());
                System.out.println("PASS: actual mapped scoped review metadata, synthetic epoch changes suppress stale response, no credential or draft writes by reader");
            } finally { db.drop(); }
        }
    }

    private static void exerciseAuditedOperation(MongoClient client,MongoClient writer,String name,
                                                   Actor actor,Request request,String guardId) {
        var db=writer.getDatabase(name);
        var service=new MongoAuditedAiReviewFixture(client,name,actor,Duration.ofSeconds(2),java.time.Clock.systemUTC());
        var independent=new MongoAuditedAiReviewFixture(writer,name,actor,Duration.ofSeconds(2),java.time.Clock.systemUTC());
        var journal=db.getCollection(MongoAuditedAiReviewFixture.JOURNAL);
        var delivery=db.getCollection(MongoAuditedAiReviewFixture.DELIVERY);
        var ledger=db.getCollection(MongoAuditedAiReviewFixture.OPERATIONS);
        var guards=db.getCollection(GUARDS);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        MongoAuditedAiReviewFixture.ControlledResponse provider=()->{
            calls.incrementAndGet();
            assertTrue(journal.countDocuments(eq("action","REVIEW_STARTED"))>=1);
            assertEquals(journal.countDocuments(),delivery.countDocuments());
            return CONTROLLED_RESPONSE.clone();
        };
        UUID accepted=UUID.randomUUID();
        assertTrue(service.review(actor,request,accepted,()->false,provider).isPresent());
        assertEquals(1,calls.get()); assertEquals(2,journal.countDocuments());assertEquals(2,delivery.countDocuments());
        assertEquals(1,ledger.countDocuments(eq("state","REVIEW_READY")));assertEquals(2L,guards.find(eq("_id",guardId)).first().getLong("reviewSerial"));
        assertTrue(independent.review(actor,request,accepted,()->false,provider).isEmpty());assertEquals(1,calls.get());

        // Raw payloads, credential identifiers, provider errors and result values are absent.
        for (var event:journal.find()) assertEquals(java.util.Set.of("_id","organizationId","actorId","workflowId","draftVersion","correlationId","action","recordedAt"),event.keySet());
        for (var row:ledger.find()) assertEquals(java.util.Set.of("_id","organizationId","actorId","workflowId","draftVersion","state","createdAt","completedAt"),row.keySet());

        // Actual server-side validation failure on either pre-event write rolls back guard and ledger, no callback.
        var pre=UUID.randomUUID();
        validator(db,MongoAuditedAiReviewFixture.JOURNAL,new Document("action",new Document("$ne","REVIEW_STARTED")));
        assertTrue(service.review(actor,request,pre,()->false,provider).isEmpty());
        assertEquals(1,calls.get());assertEquals(1,ledger.countDocuments());assertEquals(2L,guards.find(eq("_id",guardId)).first().getLong("reviewSerial"));
        validator(db,MongoAuditedAiReviewFixture.JOURNAL,new Document());
        validator(db,MongoAuditedAiReviewFixture.DELIVERY,new Document("state","DENIED"));
        assertTrue(service.review(actor,request,pre,()->false,provider).isEmpty());
        assertEquals(1,calls.get());assertEquals(1,ledger.countDocuments());assertEquals(2,journal.countDocuments());
        assertEquals(2L,guards.find(eq("_id",guardId)).first().getLong("reviewSerial"));
        validator(db,MongoAuditedAiReviewFixture.DELIVERY,new Document());

        // A terminal validator rolls back terminal status, guard and journal; the admitted operation never replays.
        UUID terminal=UUID.randomUUID();
        validator(db,MongoAuditedAiReviewFixture.JOURNAL,new Document("action",new Document("$ne","REVIEW_READY")));
        assertTrue(service.review(actor,request,terminal,()->false,provider).isEmpty());
        assertEquals(2,calls.get());assertEquals(1,ledger.countDocuments(eq("state","STARTED")));
        assertEquals(3,journal.countDocuments());assertEquals(3,delivery.countDocuments());
        assertEquals(3L,guards.find(eq("_id",guardId)).first().getLong("reviewSerial"));
        validator(db,MongoAuditedAiReviewFixture.JOURNAL,new Document());
        assertTrue(independent.review(actor,request,terminal,()->false,provider).isEmpty());assertEquals(2,calls.get());

        // Terminal delivery failure also rolls back the terminal journal and ledger transition.
        UUID terminalDelivery=UUID.randomUUID();
        validator(db,MongoAuditedAiReviewFixture.DELIVERY,new Document("_id",new Document("$not",new Document("$regex",":REVIEW_READY$"))));
        assertTrue(service.review(actor,request,terminalDelivery,()->false,provider).isEmpty());
        validator(db,MongoAuditedAiReviewFixture.DELIVERY,new Document());
        assertEquals(3,calls.get());assertEquals(2,ledger.countDocuments(eq("state","STARTED")));
        assertEquals(4,journal.countDocuments());assertEquals(4,delivery.countDocuments());
        assertEquals(4L,guards.find(eq("_id",guardId)).first().getLong("reviewSerial"));

        // Provider exception/invalid and cancellation remain STARTED; cancellation before admission writes nothing.
        assertTrue(service.review(actor,request,UUID.randomUUID(),()->true,provider).isEmpty());
        assertEquals(3,calls.get());assertEquals(3,ledger.countDocuments());
        UUID unknown=UUID.randomUUID();
        assertTrue(service.review(actor,request,unknown,()->false,()->{calls.incrementAndGet();throw new IllegalStateException("synthetic private provider error");}).isEmpty());
        assertTrue(independent.review(actor,request,unknown,()->false,provider).isEmpty());
        var cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        UUID aborted=UUID.randomUUID();
        assertTrue(service.review(actor,request,aborted,cancelled::get,()->{calls.incrementAndGet();cancelled.set(true);return CONTROLLED_RESPONSE.clone();}).isEmpty());
        assertTrue(service.review(actor,request,UUID.randomUUID(),()->false,()->{calls.incrementAndGet();return "synthetic raw invalid".getBytes(StandardCharsets.UTF_8);}).isEmpty());
        assertEquals(6,calls.get());assertEquals(5L,ledger.countDocuments(eq("state","STARTED")));

        // Two independent clients contest one operation. Mongo unique identity/guard CAS allows one callback.
        UUID concurrent=UUID.randomUUID();
        try(var exec=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var release=new java.util.concurrent.CountDownLatch(1);
            var one=exec.submit(()->{release.await();return service.review(actor,request,concurrent,()->false,provider);});
            var two=exec.submit(()->{release.await();return independent.review(actor,request,concurrent,()->false,provider);});
            release.countDown();
            assertEquals(1,(one.get(10,java.util.concurrent.TimeUnit.SECONDS).isPresent()?1:0)
                    +(two.get(10,java.util.concurrent.TimeUnit.SECONDS).isPresent()?1:0));
        } catch(Exception error) {throw new AssertionError("Concurrent review fixture failed",error);}
        assertEquals(7,calls.get());assertEquals(2,ledger.countDocuments(eq("state","REVIEW_READY")));

        // Actual source metadata and synthetic credential epoch change AFTER confirmed start, before completion.
        UUID stale=UUID.randomUUID();
        assertTrue(service.review(actor,request,stale,()->false,()->{
            calls.incrementAndGet();
            try(var s=writer.startSession()) {
                s.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
                        .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                db.getCollection(CollectionNames.INTEGRATION_CREDENTIALS).updateOne(s,eq("_id",new ObjectId(request.credentialId())),set("name","rotated in mock"));
                guards.updateOne(s,eq("_id",guardId),inc("credentialEpoch",1L));s.commitTransaction();
            }
            return CONTROLLED_RESPONSE.clone();
        }).isEmpty());
        assertTrue(service.review(actor,request,stale,()->false,provider).isEmpty());assertEquals(8,calls.get());
        assertEquals(6,ledger.countDocuments(eq("state","STARTED")));assertEquals(2,ledger.countDocuments(eq("state","REVIEW_READY")));
        assertEquals(10,journal.countDocuments());assertEquals(10,delivery.countDocuments());
        // Subsequent source tests observe the higher monotonic credential epoch.
        System.out.println("PASS: actual Mongo audited review precommit before controlled callback, idempotency, validator rollback and stale/cancel/unknown suppression; metadata only");
    }

    private static void validator(com.mongodb.client.MongoDatabase db,String collection,Document rule) {
        db.runCommand(new Document("collMod",collection).append("validator",rule).append("validationLevel","strict").append("validationAction","error"));
    }

    private static void transact(MongoClient writer,String name,String id,String cred,ObjectId member,boolean rotate) {
        try(var s=writer.startSession()) {
            s.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
                    .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
            var db=writer.getDatabase(name);
            if (rotate) {
                // Synthetic metadata rotation; no key material in this fixture.
                db.getCollection(CollectionNames.INTEGRATION_CREDENTIALS).updateOne(s,eq("_id",new ObjectId(cred)),set("name","rotated-metadata-fixture"));
                db.getCollection(GUARDS).updateOne(s,eq("_id",id),inc("credentialEpoch",1L));
            } else {
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(s,eq("_id",member),set("role","MEMBER"));
                db.getCollection(GUARDS).updateOne(s,eq("_id",id),inc("authorityEpoch",1L));
            }
            s.commitTransaction();
        }
    }
}
