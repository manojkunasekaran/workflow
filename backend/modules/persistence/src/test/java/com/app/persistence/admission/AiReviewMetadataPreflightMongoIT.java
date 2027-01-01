package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.ai.AiReviewAuthority;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

import java.nio.charset.StandardCharsets;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.AiReviewMetadataPreflight.Result.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class AiReviewMetadataPreflightMongoIT {
    @Test
    void realMappedScopeAndCredentialPreflightNeverIssuesAuthorityOrWrites() {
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
            Document hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String dbName="wap_qa_ai_metadata_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(dbName);
            try {
                for(String name:List.of(CollectionNames.AUTH_SESSIONS,CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS,CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.INTEGRATION_CREDENTIALS,
                        ScopedSourceWriteFence.COLLECTION)) db.createCollection(name);
                var sessions=db.getCollection(CollectionNames.AUTH_SESSIONS);
                var accounts=db.getCollection(CollectionNames.USER_ACCOUNTS);
                var organizations=db.getCollection(CollectionNames.ORGANIZATIONS);
                var members=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                var workflows=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var credentials=db.getCollection(CollectionNames.INTEGRATION_CREDENTIALS);
                var guards=db.getCollection(ScopedSourceWriteFence.COLLECTION);
                members.createIndex(new Document("userId",1).append("organizationId",1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                ObjectId owner=new ObjectId(), member=new ObjectId(), workflow=new ObjectId(), credential=new ObjectId();
                String org=new ObjectId().toHexString(), sessionHash="a".repeat(64);
                Instant now=Instant.parse("2026-12-31T06:00:00Z");
                Document sessionRow=new Document("_id",sessionHash).append("userId",owner)
                        .append("activeOrganizationId",org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("expiresAt",Date.from(now.plusSeconds(300)));
                Document workflowRow=new Document("_id",workflow).append("organizationId",org)
                        .append("status","DRAFT").append("draftVersion",7)
                        .append("tasks",List.of(new Document("privateSyntheticGraph","not projected")));
                Document credentialRow=new Document("_id",credential).append("organizationId",org)
                        .append("userId",owner.toHexString()).append("credentialScope","PERSONAL")
                        .append("connectorId","azure_openai").append("connectionStatus","ACTIVE")
                        .append("credentials",new Document("synthetic","not projected"));
                sessions.insertOne(sessionRow);
                accounts.insertOne(new Document("_id",owner).append("signInMethod","OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin",false));
                organizations.insertOne(new Document("_id",new ObjectId(org)));
                members.insertOne(new Document("_id",member).append("userId",owner).append("organizationId",org)
                        .append("role","ORGANIZATION_ADMIN"));
                workflows.insertOne(workflowRow);
                credentials.insertOne(credentialRow);

                var context=new SourceAuthorityPreparation.BoundContext(owner,org,sessionHash);
                var actor=new AiReviewAuthority.Actor(org,owner.toHexString());
                var request=new AiReviewAuthority.Request(workflow.toHexString(),7,1,credential.toHexString(),
                        AiReviewAuthority.Provider.AZURE_OPENAI);
                var preflight=new AiReviewMetadataPreflight(client,dbName,Clock.fixed(now,ZoneOffset.UTC),
                        new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)));
                assertEquals(MATCHED_METADATA_NOT_AUTHORIZED,preflight.inspect(context,actor,request));
                // No epoch fields or review grants exist; a different client-supplied epoch
                // remains non-authorizing and cannot fabricate a current source revision.
                var alternateEpoch=new AiReviewAuthority.Request(workflow.toHexString(),7,999,credential.toHexString(),
                        AiReviewAuthority.Provider.AZURE_OPENAI);
                assertEquals(MATCHED_METADATA_NOT_AUTHORIZED,preflight.inspect(context,actor,alternateEpoch));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,
                        new AiReviewAuthority.Actor(org,new ObjectId().toHexString()),request));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,
                        new AiReviewAuthority.Actor("foreign-org",owner.toHexString()),request));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,
                        new AiReviewAuthority.Request(workflow.toHexString(),7,1,credential.toHexString(),
                                AiReviewAuthority.Provider.OPENAI)));

                workflows.updateOne(eq("_id",workflow),set("draftVersion",8));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                workflows.replaceOne(eq("_id",workflow),workflowRow);
                workflows.updateOne(eq("_id",workflow),set("status","PUBLISHED"));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                workflows.replaceOne(eq("_id",workflow),workflowRow);
                credentials.updateOne(eq("_id",credential),set("userId",new ObjectId().toHexString()));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                credentials.replaceOne(eq("_id",credential),credentialRow);
                credentials.updateOne(eq("_id",credential),set("organizationId","foreign-org"));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                credentials.replaceOne(eq("_id",credential),credentialRow);
                credentials.updateOne(eq("_id",credential),set("credentialScope","ORG_SHARED"));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                credentials.replaceOne(eq("_id",credential),credentialRow);
                credentials.updateOne(eq("_id",credential),set("connectionStatus","UNKNOWN"));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                credentials.replaceOne(eq("_id",credential),credentialRow);
                credentials.insertOne(new Document(credentialRow).append("_id",credential.toHexString()));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                credentials.deleteOne(eq("_id",credential.toHexString()));

                members.updateOne(eq("_id",member),set("role","MEMBER"));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                members.updateOne(eq("_id",member),set("role","ORGANIZATION_ADMIN"));
                accounts.updateOne(eq("_id",owner),set("signInMethod","DEMO"));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                accounts.updateOne(eq("_id",owner),set("signInMethod","OAUTH"));
                sessions.updateOne(eq("_id",sessionHash),set("expiresAt",Date.from(now)));
                assertEquals(DENIED_OR_UNAVAILABLE,preflight.inspect(context,actor,request));
                sessions.replaceOne(eq("_id",sessionHash),sessionRow);
                assertEquals(MATCHED_METADATA_NOT_AUTHORIZED,preflight.inspect(context,actor,request));
                // The new HTTP-facing store validates a caller-supplied skeleton only.
                // Same factory/client, current scope and draft version, no credential or grant.
                var validator = new AiProposalValidationStore(client,
                        new SimpleMongoClientDatabaseFactory(client, dbName), Clock.fixed(now, ZoneOffset.UTC));
                byte[] supplied = ("{\"schemaVersion\":1,\"trigger\":\"MANUAL\",\"tasks\":["
                        + "{\"taskId\":\"step_1\",\"nextTaskId\":null,\"type\":\"WAIT\",\"parameters\":{\"duration\":1000}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                byte[] malformed = "{\"schemaVersion\":1,\"schemaVersion\":1}".getBytes(StandardCharsets.UTF_8);
                var accepted = assertInstanceOf(AiProposalValidationStore.Validated.class,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                assertEquals("WAIT", accepted.projection().tasks().getFirst().type());
                assertEquals(AiProposalValidationStore.Invalid.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, malformed));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 8, malformed));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, "foreign-org", sessionHash, workflow.toHexString(), 7, supplied));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(new ObjectId(), org, sessionHash, workflow.toHexString(), 7, supplied));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, new ObjectId().toHexString(), 7, malformed));

                credentials.updateOne(eq("_id",credential),set("connectionStatus","UNKNOWN"));
                // A local schema validation does not select/decrypt or authorize a BYOK key.
                assertInstanceOf(AiProposalValidationStore.Validated.class,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                credentials.replaceOne(eq("_id",credential),credentialRow);
                workflows.insertOne(new Document(workflowRow).append("_id",workflow.toHexString()));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                workflows.deleteOne(eq("_id",workflow.toHexString()));
                workflows.updateOne(eq("_id",workflow),set("status","PUBLISHED"));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                workflows.replaceOne(eq("_id",workflow),workflowRow);
                members.updateOne(eq("_id",member),set("role","MEMBER"));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, malformed));
                members.updateOne(eq("_id",member),set("role","ORGANIZATION_ADMIN"));
                sessions.updateOne(eq("_id",sessionHash),set("expiresAt",Date.from(now)));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                sessions.replaceOne(eq("_id",sessionHash),sessionRow);
                // OIDC grant provenance is checked by the reused source authority.
                sessions.updateOne(eq("_id",sessionHash),set("authenticationGrantEpoch","00000000-0000-0000-0000-000000000002"));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                sessions.replaceOne(eq("_id",sessionHash),sessionRow);
                sessions.updateOne(eq("_id",sessionHash),set("authenticationProtocol","LEGACY"));
                assertEquals(AiProposalValidationStore.Denied.INSTANCE,
                        validator.validate(owner, org, sessionHash, workflow.toHexString(), 7, supplied));
                sessions.replaceOne(eq("_id",sessionHash),sessionRow);
                assertEquals(workflowRow,workflows.find(eq("_id",workflow)).first());
                assertEquals(credentialRow,credentials.find(eq("_id",credential)).first());
                assertEquals(0,guards.countDocuments());
            } finally {
                db.drop();
            }
        }
    }
}
