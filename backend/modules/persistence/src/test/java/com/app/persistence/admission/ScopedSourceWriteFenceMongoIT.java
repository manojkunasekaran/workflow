package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.mongodb.ConnectionString;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.Decision.*;
import static com.app.persistence.admission.MongoManualAdmissionAuthorization.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class ScopedSourceWriteFenceMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));


    @Test
    void realSourceChangesConflictWithStaleAdmissionAndPartialGuardWritesRollBack() {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number=Integer.parseInt(port);
        assertTrue(number>0 && number<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+number
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try(var clientA=MongoClients.create(uri); var clientB=MongoClients.create(uri)) {
            Document hello=clientA.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_source_fence_"+UUID.randomUUID().toString().replace("-","");
            var db=clientA.getDatabase(name);
            var writerDb=clientB.getDatabase(name);
            var template=new MongoTemplate(clientA,name);
            var mapper=new WorkflowVersionSnapshotMapper();
            String orgA=new ObjectId().toHexString(), orgB="qa-other-org";
            var actor=user(SignInMethod.OAUTH,false);
            String workflowA=UUID.randomUUID().toString(), workflowB=UUID.randomUUID().toString();
            var actorScope=ScopedSourceWriteFence.Scope.actor(actor.getId());
            var orgAScope=ScopedSourceWriteFence.Scope.organization(orgA);
            var orgBScope=ScopedSourceWriteFence.Scope.organization(orgB);
            var fenceA=new ScopedSourceWriteFence(clientA,name);
            var fenceB=new ScopedSourceWriteFence(clientB,name);
            var verifiedA=new VerifiedActor(actor.getId(),orgA);
            var verifiedB=new VerifiedActor(actor.getId(),orgB);
            var guards=db.getCollection(ScopedSourceWriteFence.COLLECTION);
            try {
                template.insert(organization(orgA)); template.insert(organization(orgB));
                template.insert(actor);
                var memberA=membership(actor,orgA,OrganizationRole.MEMBER);
                template.insert(memberA);
                template.insert(membership(actor,orgB,OrganizationRole.MEMBER));
                var defA=definition(workflowA,orgA,130);
                var defB=definition(workflowB,orgB,7);
                template.insert(defA); template.insert(defB);
                template.insert(snapshot(mapper,defA,130,WorkflowVersionSnapshotType.PUBLISHED,actor));
                template.insert(snapshot(mapper,defB,7,WorkflowVersionSnapshotType.PUBLISHED,actor));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                var authA=openVerified(clientA,name,verifiedA,Duration.ofSeconds(5)).orElseThrow();
                var authB=openVerified(clientA,name,verifiedB,Duration.ofSeconds(5)).orElseThrow();
                var cmdA=new Command(orgA,actor.getId().toHexString(),workflowA,null,"first");
                var cmdB=new Command(orgB,actor.getId().toHexString(),workflowB,null,"second");
                // Guard rows deliberately provisioned only in this empty synthetic fixture.
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertOne(fixtureRow(actorScope));
                guards.insertOne(fixtureRow(orgBScope));
                assertThrows(ScopedSourceWriteFence.NotReady.class,()->fenceA.fenceAdmission(null,verifiedA));
                try(var absent=begin(clientA)) {
                    assertNotNull(authA.resolveNew(absent,cmdA));
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->fenceA.fenceAdmission(absent,verifiedA));
                    assertFalse(absent.hasActiveTransaction());
                }
                assertEquals(0L,row(db,actorScope).getLong("serialization"));
                guards.insertOne(fixtureRow(orgAScope));
                // Numeric coercion never creates readiness.
                guards.updateOne(eq("_id",orgAScope.guardId()),set("authorityRevision",1));
                try(var malformed=begin(clientA)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->fenceA.fenceAdmission(malformed,verifiedA));
                    assertFalse(malformed.hasActiveTransaction());
                }
                guards.updateOne(eq("_id",orgAScope.guardId()),set("authorityRevision",1L));
                assertEquals(0L,row(db,actorScope).getLong("serialization"));

                // Reject active transactions with incorrect consistency guarantees, and
                // abort even if a caller did a write before trying the invalid fence.
                try(var weak=clientA.startSession()) {
                    weak.startTransaction(TransactionOptions.builder().readConcern(ReadConcern.MAJORITY)
                            .readPreference(ReadPreference.primary()).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                    guards.updateOne(weak,eq("_id",orgBScope.guardId()),set("serialization",99L));
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->fenceA.fenceAdmission(weak,verifiedA));
                    assertFalse(weak.hasActiveTransaction());
                }
                assertEquals(0L,row(db,orgBScope).getLong("serialization"));
                assertEquals(0L,row(db,orgAScope).getLong("serialization"));

                // Source read alone starts a snapshot. Actual mapped publication source is
                // changed on the other client in one transaction with the same org guard.
                var next=snapshot(mapper,defA,131,WorkflowVersionSnapshotType.PUBLISHED,actor);
                Document mappedNext=new Document();
                template.getConverter().write(next,mappedNext);
                try(var stale=begin(clientA); var writer=begin(clientB)) {
                    assertEquals(130,authA.resolveNew(stale,cmdA).version());
                    fenceB.fenceMutation(writer,List.of(orgAScope));
                    writerDb.getCollection(CollectionNames.WORKFLOW_VERSIONS).insertOne(writer,mappedNext);
                    assertEquals(1L,writerDb.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).updateOne(writer,
                            and(eq("_id",workflowA),eq("organizationId",orgA),eq("publishedVersion",130)),
                            set("publishedVersion",131)).getModifiedCount());
                    writer.commitTransaction();
                    expectWriteConflict(stale,()->fenceA.fenceAdmission(stale,verifiedA));
                }
                assertEquals(0L,row(db,actorScope).getLong("serialization")); // first provisional guard write rolled back
                assertEquals(2L,row(db,orgAScope).getLong("authorityRevision"));
                assertEquals(1L,row(db,orgAScope).getLong("serialization"));
                assertEquals(0L,row(db,orgBScope).getLong("serialization"));
                // Fresh exact pin and successful gate decision: no root/admission commit in this narrow test.
                try(var fresh=begin(clientA)) {
                    assertEquals(131,authA.resolveNew(fresh,cmdA).version());
                    fenceA.fenceAdmission(fresh,verifiedA);
                    fresh.commitTransaction();
                }
                assertEquals(1L,row(db,actorScope).getLong("serialization"));
                assertEquals(2L,row(db,orgAScope).getLong("serialization"));

                // Actual mapped membership removal, tenant-scoped. Stale pin still exists
                // in the prior snapshot; the org guard forces abort including actor touch.
                try(var stale=begin(clientA); var writer=begin(clientB)) {
                    assertEquals(131,authA.resolveNew(stale,cmdA).version());
                    fenceB.fenceMutation(writer,List.of(orgAScope));
                    assertEquals(1L,writerDb.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).deleteOne(writer,
                            and(eq("_id",memberA.getId()),eq("organizationId",orgA),eq("userId",actor.getId()))).getDeletedCount());
                    writer.commitTransaction();
                    expectWriteConflict(stale,()->fenceA.fenceAdmission(stale,verifiedA));
                }
                assertEquals(1L,row(db,actorScope).getLong("serialization"));
                assertEquals(3L,row(db,orgAScope).getLong("authorityRevision"));
                try(var fresh=begin(clientA)) {
                    assertNull(authA.resolveNew(fresh,cmdA));
                    assertEquals(7,authB.resolveNew(fresh,cmdB).version());
                    fresh.abortTransaction();
                }

                // Global account source change fences every tenant via actor guard.
                try(var stale=begin(clientA); var writer=begin(clientB)) {
                    assertEquals(7,authB.resolveNew(stale,cmdB).version());
                    fenceB.fenceMutation(writer,List.of(actorScope));
                    assertEquals(1L,writerDb.getCollection(CollectionNames.USER_ACCOUNTS).updateOne(writer,
                            and(eq("_id",actor.getId()),eq("signInMethod","OAUTH")),set("signInMethod","DEMO")).getModifiedCount());
                    writer.commitTransaction();
                    expectWriteConflict(stale,()->fenceA.fenceAdmission(stale,verifiedB));
                }
                assertEquals(2L,row(db,actorScope).getLong("authorityRevision"));
                assertEquals(2L,row(db,actorScope).getLong("serialization"));
                assertEquals(0L,row(db,orgBScope).getLong("serialization"));
                try(var fresh=begin(clientA)) {
                    assertNull(authB.resolveNew(fresh,cmdB));
                    fresh.abortTransaction();
                }

                // Writer guard advance + actual source change aborted together.
                var before=row(db,actorScope);
                try(var aborted=begin(clientB)) {
                    fenceB.fenceMutation(aborted,List.of(actorScope));
                    assertEquals(1L,writerDb.getCollection(CollectionNames.USER_ACCOUNTS).updateOne(aborted,
                            and(eq("_id",actor.getId()),eq("signInMethod","DEMO")),set("signInMethod","OAUTH")).getModifiedCount());
                    aborted.abortTransaction();
                }
                assertEquals(before,row(db,actorScope));
                assertEquals("DEMO",db.getCollection(CollectionNames.USER_ACCOUNTS).find(eq("_id",actor.getId())).first().getString("signInMethod"));
                assertEquals(0L,db.getCollection(ROOTS).countDocuments());
                assertEquals(0L,db.getCollection(ADMISSIONS).countDocuments());
                System.out.println("PASS: actual mapped source publication, membership removal and global account mutation each cause real server stale-snapshot WriteConflict; all provisional gate writes roll back; absent/malformed readiness denied; no admission or production writer enabled");
            } finally { db.drop(); }
        }
    }
    private static ClientSession begin(MongoClient client) {
        var session=client.startSession();
        session.startTransaction(TransactionOptions.builder().readConcern(ReadConcern.SNAPSHOT)
                .readPreference(ReadPreference.primary()).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
        return session;
    }
    private static void expectWriteConflict(ClientSession session,Runnable action) {
        var conflict=assertThrows(MongoException.class,action::run);
        assertEquals(112,conflict.getCode());
        assertTrue(conflict.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL));
        try { if(session.hasActiveTransaction()) session.abortTransaction(); }
        catch(MongoException alreadyAborted) { assertEquals(251,alreadyAborted.getCode()); }
    }
    private static Document fixtureRow(ScopedSourceWriteFence.Scope scope) {
        return new Document("_id",scope.guardId()).append("state","READY").append("protocol",1)
                .append("authorityRevision",1L).append("serialization",0L);
    }
    private static Document row(MongoDatabase db,ScopedSourceWriteFence.Scope scope) {
        return db.getCollection(ScopedSourceWriteFence.COLLECTION).find(eq("_id",scope.guardId())).first();
    }
    private static Organization organization(String id) {
        var org = new Organization();
        org.setId(id);
        org.setName("Synthetic QA organization");
        org.setSettings(java.util.Map.of());
        return org;
    }
    private static UserAccount user(SignInMethod method,boolean platformAdmin) {
        var user = new UserAccount();
        user.setId(new ObjectId());
        user.setSignInMethod(method);
        user.setPlatformAdmin(platformAdmin);
        user.setProviderUserId("synthetic-" + UUID.randomUUID());
        return user;
    }
    private static OrganizationMembership membership(UserAccount user,String org,OrganizationRole role) {
        var membership = new OrganizationMembership();
        membership.setId(new ObjectId());
        membership.setUserId(user.getId());
        membership.setOrganizationId(org);
        membership.setRole(role);
        return membership;
    }
    private static WorkflowDefinition definition(String id,String org,int version) {
        var definition = new WorkflowDefinition();
        definition.setId(id);
        definition.setOrganizationId(org);
        definition.setName("Synthetic QA workflow");
        definition.setTasks(List.of());
        definition.setStatus(WorkflowStatus.PUBLISHED);
        definition.setPublishedVersion(version);
        return definition;
    }
    private static WorkflowVersion snapshot(WorkflowVersionSnapshotMapper mapper,WorkflowDefinition definition,int version,
                                            WorkflowVersionSnapshotType type,UserAccount actor) {
        var snapshot = mapper.toSnapshot(definition,version,type,actor.getId().toHexString(),null,null,null);
        snapshot.setId(UUID.randomUUID().toString());
        return snapshot;
    }
}
