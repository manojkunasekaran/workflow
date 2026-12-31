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
                        .append("authorityEpoch",1L).append("credentialEpoch",1L).append("provider","GEMINI"));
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
                guards.updateOne(eq("_id",id),set("credentialEpoch",2)); // BSON INT32 instead of INT64
                assertTrue(gate.begin(actor,next).isEmpty());
                guards.updateOne(eq("_id",id),set("credentialEpoch",2L));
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
