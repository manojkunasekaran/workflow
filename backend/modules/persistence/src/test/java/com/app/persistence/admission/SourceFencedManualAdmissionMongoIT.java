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
import com.mongodb.MongoClientSettings;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.event.CommandFailedEvent;
import com.mongodb.event.CommandSucceededEvent;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

class SourceFencedManualAdmissionMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));


    @Test
    void actualAdmissionRetriesStaleSourceAndNeverChargesRejectedOrReplay() throws Exception {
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
        var observer=new SourceGuardCommandObserver();
        var settings=MongoClientSettings.builder().applyConnectionString(uri).addCommandListener(observer).build();
        try(var clientA=MongoClients.create(settings); var clientB=MongoClients.create(uri)) {
            Document hello=clientA.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_fenced_admission_"+UUID.randomUUID().toString().replace("-","");
            var db=clientA.getDatabase(name);
            var writerDb=clientB.getDatabase(name);
            var template=new MongoTemplate(clientA,name);
            var mapper=new WorkflowVersionSnapshotMapper();
            String org=new ObjectId().toHexString(), workflow=UUID.randomUUID().toString();
            var actor=user(SignInMethod.OAUTH,false);
            var member=membership(actor,org,OrganizationRole.MEMBER);
            var def=definition(workflow,org,130);
            var actorScope=ScopedSourceWriteFence.Scope.actor(actor.getId());
            var orgScope=ScopedSourceWriteFence.Scope.organization(org);
            var writerFence=new ScopedSourceWriteFence(clientB,name);
            var verified=new VerifiedActor(actor.getId(),org);
            var sourceGuards=db.getCollection(ScopedSourceWriteFence.COLLECTION);
            byte[] key=new byte[32]; Arrays.fill(key,(byte)83);
            var pool=Executors.newSingleThreadExecutor();
            try {
                template.insert(organization(org)); template.insert(actor); template.insert(member); template.insert(def);
                template.insert(snapshot(mapper,def,130,WorkflowVersionSnapshotType.PUBLISHED,actor));
                var indexes=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                assertTrue(ManualAdmissionStore.openSourceFenced(clientA,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).isEmpty());
                indexes.createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                var store=ManualAdmissionStore.openSourceFenced(clientA,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                store.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",2L).append("monthly",2L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                var first=new Command(org,actor.getId().toHexString(),workflow,null,"first");
                assertEquals(UNAVAILABLE,store.admit(first).decision());
                assertBusinessCounts(db,org,0);
                assertEquals(0L,sourceGuards.countDocuments());
                sourceGuards.insertMany(List.of(fixtureRow(actorScope),fixtureRow(orgScope)));

                // Pause the actual driver's first source guard find, after the store has read
                // source and quota in its existing snapshot; writer uses a real separate client.
                var accepted=race(pool,observer,()->store.admit(first),()->republish(clientB,writerDb,writerFence,
                        orgScope,template,mapper,def,actor,130,131));
                assertEquals(ACCEPTED,accepted.decision());
                assertEquals(Integer.valueOf(131),accepted.version());
                var mappedRoot=template.findById(accepted.rootId(),WorkflowExecution.class);
                assertNotNull(mappedRoot);
                assertEquals(Integer.valueOf(131),mappedRoot.getWorkflowVersion());
                assertBusinessCounts(db,org,1);
                assertEquals(1L,row(db,actorScope).getLong("serialization"));
                assertEquals(2L,row(db,orgScope).getLong("serialization"));
                assertEquals(2L,row(db,orgScope).getLong("authorityRevision"));

                // An authorized replay must serialize too, but keeps the original historical pin.
                var replay=race(pool,observer,()->store.admit(first),()->republish(clientB,writerDb,writerFence,
                        orgScope,template,mapper,def,actor,131,132));
                assertEquals(REPLAYED,replay.decision()); assertEquals(accepted.rootId(),replay.rootId());
                assertEquals(Integer.valueOf(131),replay.version());
                assertBusinessCounts(db,org,1);
                assertEquals(2L,row(db,actorScope).getLong("serialization"));
                assertEquals(4L,row(db,orgScope).getLong("serialization"));
                var actorBefore=row(db,actorScope); var orgBefore=row(db,orgScope);

                // Bad pin, altered fingerprint, and foreign actor deny without guard changes.
                assertEquals(DENIED,store.admit(new Command(org,actor.getId().toHexString(),workflow,130,"bad-pin")).decision());
                assertEquals(CONFLICT,store.admit(new Command(org,actor.getId().toHexString(),workflow,131,"first")).decision());
                assertEquals(DENIED,store.admit(new Command(org,new ObjectId().toHexString(),workflow,null,"foreign")).decision());
                db.getCollection(GUARDS).updateOne(eq("_id",org),combine(set("revision",2L),set("daily",1L)));
                assertEquals(DAILY_QUOTA,store.admit(new Command(org,actor.getId().toHexString(),workflow,null,"quota")).decision());
                db.getCollection(GUARDS).updateOne(eq("_id",org),combine(set("revision",3L),set("daily",2L)));
                assertEquals(actorBefore,row(db,actorScope)); assertEquals(orgBefore,row(db,orgScope));
                assertBusinessCounts(db,org,1);

                // After both guard touches AND quota/root writes, actual journal validation failure
                // must abort source guard increments along with all business side effects.
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document("action",new Document("$ne","ROOT_ADMISSION"))));
                assertEquals(UNAVAILABLE,store.admit(new Command(org,actor.getId().toHexString(),workflow,null,"audit-fail")).decision());
                assertEquals(actorBefore,row(db,actorScope)); assertEquals(orgBefore,row(db,orgScope));
                assertBusinessCounts(db,org,1);
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));

                // Concurrent membership removal rejects the actual fresh-admission retry;
                // no historical root/snapshot details are returned and no quota is charged.
                var denied=race(pool,observer,()->store.admit(new Command(org,actor.getId().toHexString(),workflow,null,"revoked-new")),
                        ()->revoke(clientB,writerDb,writerFence,orgScope,member));
                assertEquals(DENIED,denied.decision()); assertNull(denied.rootId()); assertNull(denied.version());
                assertEquals(actorBefore,row(db,actorScope));
                assertEquals(5L,row(db,orgScope).getLong("serialization"));
                assertBusinessCounts(db,org,1);

                // Restore only this synthetic fixture membership using the same coordinated writer,
                // then race a historical replay with a second removal. Replay must not disclose old root.
                var restored=new Document(); template.getConverter().write(member,restored);
                try(var writer=begin(clientB)) {
                    writerFence.fenceMutation(writer,List.of(orgScope));
                    writerDb.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).insertOne(writer,restored);
                    writer.commitTransaction();
                }
                var deniedReplay=race(pool,observer,()->store.admit(first),
                        ()->revoke(clientB,writerDb,writerFence,orgScope,member));
                assertEquals(DENIED,deniedReplay.decision()); assertNull(deniedReplay.rootId()); assertNull(deniedReplay.version());
                assertEquals(actorBefore,row(db,actorScope));
                assertEquals(7L,row(db,orgScope).getLong("serialization"));
                assertBusinessCounts(db,org,1);
                assertEquals(4,observer.writeConflicts.get());
                System.out.println("PASS: actual dormant ManualAdmissionStore same-transaction source guard; four actual server WriteConflict races re-pin new, preserve historical replay, deny revoked new/replay with zero recharge; missing readiness and journal rollback fail closed");
            } finally {
                pool.shutdownNow(); assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
                db.drop();
            }
        }
    }

    @Test
    void actualPublicationWriterSerializesWithAdmissionAndRollsBackPointer() throws Exception {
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
        var observer = new SourceGuardCommandObserver();
        var settings = MongoClientSettings.builder().applyConnectionString(uri).addCommandListener(observer).build();
        try (var clientA = MongoClients.create(settings); var clientB = MongoClients.create(uri)) {
            var hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            String name = "wap_qa_actual_publication_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var template = new MongoTemplate(clientA, name);
            var mapper = new WorkflowVersionSnapshotMapper();
            String org = new ObjectId().toHexString(), workflow = UUID.randomUUID().toString();
            var actor = user(SignInMethod.OAUTH, false);
            var member = membership(actor, org, OrganizationRole.ORGANIZATION_ADMIN);
            var def = definition(workflow, org, 130);
            def.setDraftVersion(131);
            var verified = new VerifiedActor(actor.getId(), org);
            var actorScope = ScopedSourceWriteFence.Scope.actor(actor.getId());
            var orgScope = ScopedSourceWriteFence.Scope.organization(org);
            byte[] key = new byte[32]; Arrays.fill(key, (byte) 83);
            var pool = Executors.newSingleThreadExecutor();
            try {
                template.insert(organization(org)); template.insert(actor); template.insert(member); template.insert(def);
                var old = template.insert(snapshot(mapper,def,130,WorkflowVersionSnapshotType.PUBLISHED,actor));
                var approved = template.insert(snapshot(mapper,def,131,WorkflowVersionSnapshotType.PUBLISHED,actor));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS)
                        .createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS)
                        .createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                var store = ManualAdmissionStore.openSourceFenced(clientA,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                store.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",3L).append("monthly",3L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(fixtureRow(actorScope),fixtureRow(orgScope)));
                var publisher = DormantPublicationControlStore.openSourceFenced(clientB,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                var shadow = DormantPublicationControlStore.openVerified(clientB,name,CLOCK,LIMITS,key,Duration.ofSeconds(5)).orElseThrow();
                for (String collection : List.of(DormantPublicationControlStore.CONTROLS, DormantPublicationControlStore.AUTHORITIES,
                        DormantPublicationControlStore.OPERATIONS, DormantPublicationControlStore.RECONCILIATION)) db.createCollection(collection);
                db.getCollection(DormantPublicationControlStore.CONTROLS).createIndex(new Document("organizationId",1).append("workflowId",1),new IndexOptions().unique(true));
                db.getCollection(DormantPublicationControlStore.AUTHORITIES).createIndex(new Document("organizationId",1).append("workflowId",1).append("actorRef",1),new IndexOptions().unique(true));
                db.getCollection(DormantPublicationControlStore.RECONCILIATION).createIndex(new Document("organizationId",1).append("workflowId",1).append("desiredGeneration",1),new IndexOptions().unique(true));
                String actorRef = actor.getId().toHexString();
                String controlId = publisher.controlKey(org,workflow), authorityId = publisher.authorityKey(org,workflow,actorRef);
                var controls = db.getCollection(DormantPublicationControlStore.CONTROLS);
                var grants = db.getCollection(DormantPublicationControlStore.AUTHORITIES);
                var defs = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                var scope = new Document("schemaVersion",1).append("organizationId",org).append("workflowId",workflow);
                var control = new Document(scope).append("_id",controlId).append("sourceMode","SOURCE_POINTER_QA")
                        .append("state","READY").append("revision",1L).append("generation",0L)
                        .append("desiredState","PUBLISHED").append("desiredVersion",130).append("lastPublishedVersion",130)
                        .append("expectedSourceStatus","PUBLISHED").append("expectedSourceVersion",130).append("expectedSourceDraftVersion",131)
                        .append("approvedVersion",131).append("approvedSnapshotId",approved.getId()).append("appliedBindingState","UNVERIFIED");
                var grant = new Document(scope).append("_id",authorityId).append("actorRef",actorRef)
                        .append("state","ACTIVE").append("revision",1L).append("fence",0L).append("canPublish",true);
                controls.insertOne(control); grants.insertOne(grant);
                var source = defs.find(eq("_id",workflow)).first();
                var oldSnapshot = versions.find(eq("_id",old.getId())).first();
                var approvedSnapshot = versions.find(eq("_id",approved.getId())).first();
                var publish = new DormantPublicationControlStore.Command(org,actorRef,workflow,1L,1L,0L,
                        DormantPublicationControlStore.Action.PUBLISH_APPROVED,131,"publish");
                assertEquals(DormantPublicationControlStore.Decision.UNAVAILABLE,shadow.transition(publish).decision());
                // A missing preapproved version or a stale draft version must not become a real pointer.
                controls.updateOne(eq("_id",controlId),combine(set("approvedVersion",132),set("approvedSnapshotId",UUID.randomUUID().toString())));
                var missing = new DormantPublicationControlStore.Command(org,actorRef,workflow,1L,1L,0L,
                        DormantPublicationControlStore.Action.PUBLISH_APPROVED,132,"missing");
                assertEquals(DormantPublicationControlStore.Decision.DENIED,publisher.transition(missing).decision());
                controls.replaceOne(eq("_id",controlId), control);
                defs.updateOne(eq("_id",workflow),set("draftVersion",132));
                assertEquals(DormantPublicationControlStore.Decision.DENIED,publisher.transition(publish).decision());
                defs.replaceOne(eq("_id",workflow),source);
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(eq("_id",member.getId()),set("role","MEMBER"));
                assertEquals(DormantPublicationControlStore.Decision.DENIED,publisher.transition(publish).decision());
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(eq("_id",member.getId()),set("role","ORGANIZATION_ADMIN"));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).deleteOne(eq("_id",orgScope.guardId()));
                assertEquals(DormantPublicationControlStore.Decision.UNAVAILABLE,publisher.transition(publish).decision());
                assertEquals(fixtureRow(actorScope),row(db,actorScope));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertOne(fixtureRow(orgScope));
                assertEquals(source,defs.find(eq("_id",workflow)).first());
                assertEquals(control,controls.find(eq("_id",controlId)).first());
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments());
                // Pause actual admission on stale source snapshot and invoke actual staged pointer writer.
                var published = new AtomicReference<DormantPublicationControlStore.Outcome>();
                var cmd = new Command(org,actorRef,workflow,null,"race-publish");
                var won = race(pool,observer,()->store.admit(cmd),()->published.set(publisher.transition(publish)));
                assertEquals(DormantPublicationControlStore.Decision.ACCEPTED,published.get().decision());
                assertEquals(ACCEPTED,won.decision()); assertEquals(131,won.version());
                assertEquals(131,defs.find(eq("_id",workflow)).first().getInteger("publishedVersion"));
                assertEquals(131,controls.find(eq("_id",controlId)).first().getInteger("expectedSourceVersion"));
                assertEquals(1L,db.getCollection(ROOTS).countDocuments());
                var after = controls.find(eq("_id",controlId)).first();
                var afterGrant = grants.find(eq("_id",authorityId)).first();
                var afterSource = defs.find(eq("_id",workflow)).first();
                var afterActor = row(db,actorScope); var afterOrg = row(db,orgScope);
                var intent = db.getCollection(DormantPublicationControlStore.RECONCILIATION).find().first();
                assertEquals("BLOCKED",intent.get("status")); assertFalse(intent.containsKey("dueAt"));
                assertEquals("PUBLICATION_SOURCE_POINTER_QA",db.getCollection(JOURNAL).find(eq("_id",published.get().eventId())).first().get("action"));
                var unpublish = new DormantPublicationControlStore.Command(org,actorRef,workflow,1L,2L,1L,
                        DormantPublicationControlStore.Action.UNPUBLISH,null,"unpublish");
                // Last-write rejection rolls back pointer, source counters, control, grant and audit atomically.
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document("sinkId","FAIL_QA_VALIDATOR")));
                assertEquals(DormantPublicationControlStore.Decision.UNAVAILABLE,publisher.transition(unpublish).decision());
                assertEquals(afterSource,defs.find(eq("_id",workflow)).first());
                assertEquals(after,controls.find(eq("_id",controlId)).first());
                assertEquals(afterGrant,grants.find(eq("_id",authorityId)).first());
                assertEquals(afterActor,row(db,actorScope)); assertEquals(afterOrg,row(db,orgScope));
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments()); assertEquals(2L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(1L,db.getCollection(DormantPublicationControlStore.RECONCILIATION).countDocuments());
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document()));
                // Actual unpublish races fresh admission, which retries and must deny without charging.
                var disabled = new AtomicReference<DormantPublicationControlStore.Outcome>();
                var denied = race(pool,observer,()->store.admit(new Command(org,actorRef,workflow,null,"race-unpublish")),
                        ()->disabled.set(publisher.transition(unpublish)));
                assertEquals(DormantPublicationControlStore.Decision.ACCEPTED,disabled.get().decision());
                assertEquals(DENIED,denied.decision()); assertNull(denied.rootId());
                assertEquals("DRAFT",defs.find(eq("_id",workflow)).first().get("status"));
                assertNull(defs.find(eq("_id",workflow)).first().get("publishedVersion"));
                assertEquals(131,controls.find(eq("_id",controlId)).first().getInteger("lastPublishedVersion"));
                assertEquals(REPLAYED,store.admit(cmd).decision());
                assertEquals(DormantPublicationControlStore.Decision.REPLAYED,publisher.transition(publish).decision());
                assertEquals(DormantPublicationControlStore.Decision.REPLAYED,publisher.transition(unpublish).decision());
                var reuse = new DormantPublicationControlStore.Command(org,actorRef,workflow,1L,3L,2L,
                        DormantPublicationControlStore.Action.PUBLISH_APPROVED,131,"reuse-old");
                assertEquals(DormantPublicationControlStore.Decision.DENIED,publisher.transition(reuse).decision());
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(eq("_id",member.getId()),set("role","MEMBER"));
                assertEquals(DormantPublicationControlStore.Decision.DENIED,publisher.transition(publish).decision());
                assertEquals(DormantPublicationControlStore.Decision.DENIED,publisher.transition(unpublish).decision());
                assertEquals(1L,db.getCollection(ROOTS).countDocuments());
                for (Document usage : db.getCollection(USAGE).find()) assertEquals(1L,usage.getLong("count"));
                assertEquals(3L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(3L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(2L,db.getCollection(DormantPublicationControlStore.RECONCILIATION).countDocuments());
                assertEquals(oldSnapshot,versions.find(eq("_id",old.getId())).first());
                assertEquals(approvedSnapshot,versions.find(eq("_id",approved.getId())).first());
                assertEquals(2,observer.writeConflicts.get());
                System.out.println("PASS: actual source-ready publication pointer and blocked intents; two real admission conflicts publish/re-pin and unpublish/deny; missing snapshot, stale draft, member deny; rollback, replay and immutable snapshots");
            } finally {
                pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); db.drop();
            }
        }
    }

    @Test
    void guardedDraftNameEditMonotoneEpochAndImmutablePublication() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port); assertTrue(number > 0 && number <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        var observer = new SourceGuardCommandObserver();
        var settings = MongoClientSettings.builder().applyConnectionString(uri).addCommandListener(observer).build();
        try (var clientA=MongoClients.create(settings); var clientB=MongoClients.create(uri)) {
            var hello=clientA.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            String name="wap_qa_draft_metadata_"+UUID.randomUUID().toString().replace("-","");
            var db=clientA.getDatabase(name);
            var template=new MongoTemplate(clientA,name);
            var mapper=new WorkflowVersionSnapshotMapper();
            String org=new ObjectId().toHexString(), workflow=UUID.randomUUID().toString();
            var actor=user(SignInMethod.OAUTH,false);
            var member=membership(actor,org,OrganizationRole.ORGANIZATION_ADMIN);
            var def=definition(workflow,org,130);
            def.setDraftVersion(132); def.setName("Synthetic original draft"); def.setHasUnpublishedChanges(false);
            var verified=new VerifiedActor(actor.getId(),org);
            var actorScope=ScopedSourceWriteFence.Scope.actor(actor.getId());
            var orgScope=ScopedSourceWriteFence.Scope.organization(org);
            byte[] key=new byte[32]; Arrays.fill(key,(byte)83);
            var pool=Executors.newSingleThreadExecutor();
            try {
                template.insert(organization(org)); template.insert(actor); template.insert(member); template.insert(def);
                var v=template.insert(snapshot(mapper,def,130,WorkflowVersionSnapshotType.PUBLISHED,actor));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                var admit=ManualAdmissionStore.openSourceFenced(clientA,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                admit.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",3L).append("monthly",3L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(fixtureRow(actorScope),fixtureRow(orgScope)));
                db.createCollection(DraftMetadataEditStore.EPOCHS);
                var a=DraftMetadataEditStore.openVerified(clientA,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                var b=DraftMetadataEditStore.openVerified(clientB,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                assertTrue(DraftMetadataEditStore.openVerified(clientA,"non-fixture",CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).isEmpty());
                String actorRef=actor.getId().toHexString(), epochId=a.epochKey(org,workflow);
                var epochs=db.getCollection(DraftMetadataEditStore.EPOCHS);
                var defs=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions=db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                var original=defs.find(eq("_id",workflow)).first();
                var immutable=versions.find(eq("_id",v.getId())).first();
                var first=new DraftMetadataEditStore.Command(org,actorRef,workflow,132,10L,"First bounded candidate");
                var second=new DraftMetadataEditStore.Command(org,actorRef,workflow,132,10L,"Winning bounded candidate");
                assertEquals(DraftMetadataEditStore.Decision.UNAVAILABLE,a.edit(first).decision());
                var ready=new Document("_id",epochId).append("organizationId",org).append("workflowId",workflow)
                        .append("protocol",1).append("state","READY").append("draftVersion",132).append("editEpoch",10L);
                epochs.insertOne(ready);
                assertEquals(DraftMetadataEditStore.Decision.DENIED,a.edit(new DraftMetadataEditStore.Command("foreign-org",actorRef,workflow,132,10L,"Denied candidate")).decision());
                assertEquals(DraftMetadataEditStore.Decision.DENIED,a.edit(new DraftMetadataEditStore.Command(org,new ObjectId().toHexString(),workflow,132,10L,"Denied candidate")).decision());
                assertEquals(DraftMetadataEditStore.Decision.CONFLICT,a.edit(new DraftMetadataEditStore.Command(org,actorRef,workflow,132,9L,"Stale candidate")).decision());
                assertEquals(DraftMetadataEditStore.Decision.CONFLICT,a.edit(new DraftMetadataEditStore.Command(org,actorRef,workflow,131,10L,"Stale draft candidate")).decision());
                assertThrows(IllegalArgumentException.class,()->new DraftMetadataEditStore.Command(org,actorRef,workflow,132,10L,"raw\nname"));
                assertEquals(original,defs.find(eq("_id",workflow)).first());
                assertEquals(ready,epochs.find(eq("_id",epochId)).first());
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments());
                // Two edits hold real snapshot contention. The old snapshot loses the source fence
                // then retries and sees both draft revision and epoch have advanced.
                var winner=new AtomicReference<DraftMetadataEditStore.Outcome>();
                var loser=race(pool,observer,()->a.edit(first),()->winner.set(b.edit(second)));
                assertEquals(DraftMetadataEditStore.Decision.ACCEPTED,winner.get().decision());
                assertEquals(133,winner.get().draftVersion()); assertEquals(11L,winner.get().editEpoch());
                assertEquals(DraftMetadataEditStore.Decision.CONFLICT,loser.decision()); assertNull(loser.draftVersion());
                assertEquals(DraftMetadataEditStore.Decision.CONFLICT,a.edit(second).decision());
                var saved=defs.find(eq("_id",workflow)).first();
                assertEquals("Winning bounded candidate",saved.get("name"));
                assertEquals(133,saved.getInteger("draftVersion"));
                assertEquals("PUBLISHED",saved.get("status")); assertEquals(130,saved.getInteger("publishedVersion"));
                assertEquals(Boolean.TRUE,saved.getBoolean("hasUnpublishedChanges"));
                assertEquals(immutable,versions.find(eq("_id",v.getId())).first());
                assertEquals(1L,versions.countDocuments());
                var savedEpoch=epochs.find(eq("_id",epochId)).first();
                assertEquals(133,savedEpoch.getInteger("draftVersion")); assertEquals(11L,savedEpoch.getLong("editEpoch"));
                var savedActor=row(db,actorScope); var savedOrg=row(db,orgScope);
                assertEquals(1L,savedActor.getLong("serialization")); assertEquals(2L,savedOrg.getLong("authorityRevision"));
                var event=db.getCollection(JOURNAL).find().first();
                assertEquals("DRAFT_NAME_EDIT_QA",event.get("action")); assertEquals(org,event.get("partitionScopeId"));
                assertEquals(1L,db.getCollection(DELIVERY).countDocuments());
                assertFalse(event.toJson().contains("Winning bounded candidate"));
                assertFalse(event.toJson().contains("Synthetic original draft"));
                assertFalse(event.toJson().contains("First bounded candidate"));
                assertEquals(new Document("previousDraftVersion",132).append("draftVersion",133)
                        .append("previousEditEpoch",10L).append("editEpoch",11L),event.get("metadata"));
                // The real staged publication writer must not act on a previously approved draft revision.
                var pub= DormantPublicationControlStore.openSourceFenced(clientB,name,CLOCK,LIMITS,key,verified,Duration.ofSeconds(5)).orElseThrow();
                for(String collection:List.of(DormantPublicationControlStore.CONTROLS,DormantPublicationControlStore.AUTHORITIES,
                        DormantPublicationControlStore.OPERATIONS,DormantPublicationControlStore.RECONCILIATION)) db.createCollection(collection);
                db.getCollection(DormantPublicationControlStore.CONTROLS).insertOne(new Document("_id",pub.controlKey(org,workflow))
                        .append("schemaVersion",1).append("organizationId",org).append("workflowId",workflow)
                        .append("sourceMode","SOURCE_POINTER_QA").append("state","READY").append("revision",1L).append("generation",0L)
                        .append("desiredState","PUBLISHED").append("desiredVersion",130).append("lastPublishedVersion",130)
                        .append("expectedSourceStatus","PUBLISHED").append("expectedSourceVersion",130).append("expectedSourceDraftVersion",132)
                        .append("approvedVersion",null).append("approvedSnapshotId",null).append("appliedBindingState","UNVERIFIED"));
                db.getCollection(DormantPublicationControlStore.AUTHORITIES).insertOne(new Document("_id",pub.authorityKey(org,workflow,actorRef))
                        .append("schemaVersion",1).append("organizationId",org).append("workflowId",workflow).append("actorRef",actorRef)
                        .append("state","ACTIVE").append("revision",1L).append("fence",0L).append("canPublish",true));
                var stalePublication=new DormantPublicationControlStore.Command(org,actorRef,workflow,1L,1L,0L,
                        DormantPublicationControlStore.Action.UNPUBLISH,null,"stale-pub");
                assertEquals(DormantPublicationControlStore.Decision.DENIED,pub.transition(stalePublication).decision());
                assertEquals(0L,db.getCollection(DormantPublicationControlStore.OPERATIONS).countDocuments());
                assertEquals(0L,db.getCollection(DormantPublicationControlStore.RECONCILIATION).countDocuments());
                // Actual last-write failure and unprivileged actor do not advance draft, epoch or source.
                var next=new DraftMetadataEditStore.Command(org,actorRef,workflow,133,11L,"Rollback candidate");
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document("sinkId","FAIL_QA_VALIDATOR")));
                assertEquals(DraftMetadataEditStore.Decision.UNAVAILABLE,a.edit(next).decision());
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document()));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).updateOne(eq("_id",member.getId()),set("role","MEMBER"));
                assertEquals(DraftMetadataEditStore.Decision.DENIED,a.edit(next).decision());
                assertEquals(saved,defs.find(eq("_id",workflow)).first());
                assertEquals(savedEpoch,epochs.find(eq("_id",epochId)).first());
                assertEquals(savedActor,row(db,actorScope)); assertEquals(savedOrg,row(db,orgScope));
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments()); assertEquals(1L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(0L,db.getCollection(ROOTS).countDocuments());
                // An actual new manual admission still resolves the old immutable published pin;
                // draft edit never promotes edited draft or creates new snapshot.
                var accepted=admit.admit(new Command(org,actorRef,workflow,null,"after-draft-edit"));
                assertEquals(ACCEPTED,accepted.decision()); assertEquals(130,accepted.version());
                assertEquals(immutable,versions.find(eq("_id",v.getId())).first());
                assertEquals(1,observer.writeConflicts.get());
                System.out.println("PASS: actual scoped mapped draft metadata edit, forced server WriteConflict one winner, monotone version+epoch, stale/replay/admin denial, atomic last-write rollback, no draft content audit, immutable published admission pin retained");
            } finally {
                pool.shutdownNow(); assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)); db.drop();
            }
        }
    }

    @Test
    void actualMemberRevocationFencesStaleAdmissionAndAuditsExactlyOnce() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int number=Integer.parseInt(port); assertTrue(number>0 && number<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+number
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        var observer=new SourceGuardCommandObserver();
        var settings=MongoClientSettings.builder().applyConnectionString(uri).addCommandListener(observer).build();
        try(var clientA=MongoClients.create(settings);var clientB=MongoClients.create(uri)){
            var hello=clientA.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName")); assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            String name="wap_qa_member_revoke_"+UUID.randomUUID().toString().replace("-","");
            var db=clientA.getDatabase(name); var template=new MongoTemplate(clientA,name);
            var mapper=new WorkflowVersionSnapshotMapper();
            String org=new ObjectId().toHexString(),foreign=new ObjectId().toHexString(),workflow=UUID.randomUUID().toString();
            var admin=user(SignInMethod.OAUTH,false); var target=user(SignInMethod.OAUTH,false);
            var otherAdmin=user(SignInMethod.OAUTH,false); var platform=user(SignInMethod.OAUTH,true);
            var foreignUser=user(SignInMethod.OAUTH,false);
            var adminMember=membership(admin,org,OrganizationRole.ORGANIZATION_ADMIN);
            var targetMember=membership(target,org,OrganizationRole.MEMBER);
            var otherAdminMember=membership(otherAdmin,org,OrganizationRole.ORGANIZATION_ADMIN);
            var platformMember=membership(platform,org,OrganizationRole.MEMBER);
            var foreignMember=membership(foreignUser,foreign,OrganizationRole.MEMBER);
            var def=definition(workflow,org,130);
            var adminScope=ScopedSourceWriteFence.Scope.actor(admin.getId());
            var targetScope=ScopedSourceWriteFence.Scope.actor(target.getId());
            var orgScope=ScopedSourceWriteFence.Scope.organization(org);
            byte[] key=new byte[32]; Arrays.fill(key,(byte)83);
            var pool=Executors.newSingleThreadExecutor();
            try{
                template.insert(organization(org)); template.insert(organization(foreign));
                for(var account:List.of(admin,target,otherAdmin,platform,foreignUser)) template.insert(account);
                for(var member:List.of(adminMember,targetMember,otherAdminMember,platformMember,foreignMember)) template.insert(member);
                template.insert(def); var snapshot=template.insert(snapshot(mapper,def,130,WorkflowVersionSnapshotType.PUBLISHED,target));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                var admit=ManualAdmissionStore.openSourceFenced(clientA,name,CLOCK,LIMITS,key,new VerifiedActor(target.getId(),org),Duration.ofSeconds(5)).orElseThrow();
                admit.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",3L).append("monthly",3L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(fixtureRow(adminScope),fixtureRow(targetScope),fixtureRow(orgScope)));
                db.createCollection(MemberRevocationStore.GRANTS); db.createCollection(MemberRevocationStore.OPERATIONS);
                var writer=MemberRevocationStore.openVerified(clientB,name,CLOCK,LIMITS,key,new VerifiedActor(admin.getId(),org),Duration.ofSeconds(5)).orElseThrow();
                assertTrue(MemberRevocationStore.openVerified(clientB,"non-fixture",CLOCK,LIMITS,key,new VerifiedActor(admin.getId(),org),Duration.ofSeconds(5)).isEmpty());
                String adminRef=admin.getId().toHexString(),targetRef=target.getId().toHexString();
                var cmd=new MemberRevocationStore.Command(org,adminRef,target.getId(),targetMember.getId(),1L,"opaque-member-request-qa");
                var grants=db.getCollection(MemberRevocationStore.GRANTS);
                String grantId=writer.grantKey(org,adminRef);
                var grant=new Document("_id",grantId).append("organizationId",org).append("actorRef",adminRef)
                        .append("state","ACTIVE").append("revision",1L).append("fence",0L).append("canRevokeMember",true);
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(cmd).decision());
                grants.insertOne(grant);
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(new MemberRevocationStore.Command(org,adminRef,admin.getId(),adminMember.getId(),1L,"self")).decision());
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(new MemberRevocationStore.Command(org,adminRef,otherAdmin.getId(),otherAdminMember.getId(),1L,"admin")).decision());
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(new MemberRevocationStore.Command(org,adminRef,platform.getId(),platformMember.getId(),1L,"platform")).decision());
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(new MemberRevocationStore.Command(org,adminRef,foreignUser.getId(),foreignMember.getId(),1L,"foreign")).decision());
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(new MemberRevocationStore.Command(org,adminRef,target.getId(),targetMember.getId(),2L,"stale-grant")).decision());
                var members=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                var targetOriginal=members.find(eq("_id",targetMember.getId())).first();
                var targetAccount=db.getCollection(CollectionNames.USER_ACCOUNTS).find(eq("_id",target.getId())).first();
                var immutable=db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(eq("_id",snapshot.getId())).first();
                assertEquals(5L,members.countDocuments());
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(grant,grants.find(eq("_id",grantId)).first());
                db.getCollection(ScopedSourceWriteFence.COLLECTION).deleteOne(eq("_id",targetScope.guardId()));
                assertEquals(MemberRevocationStore.Decision.UNAVAILABLE,writer.revoke(cmd).decision());
                assertEquals(targetOriginal,members.find(eq("_id",targetMember.getId())).first());
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertOne(fixtureRow(targetScope));
                var existing=new Command(org,targetRef,workflow,null,"before-revoke");
                assertEquals(ACCEPTED,admit.admit(existing).decision());
                var beforeAdmin=row(db,adminScope); var beforeTarget=row(db,targetScope); var beforeOrg=row(db,orgScope);
                // Server validation on final delivery rejects all prior member, guard, ledger and audit writes.
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document("sinkId","FAIL_QA_VALIDATOR")));
                assertEquals(MemberRevocationStore.Decision.UNAVAILABLE,writer.revoke(cmd).decision());
                assertEquals(targetOriginal,members.find(eq("_id",targetMember.getId())).first());
                assertEquals(beforeAdmin,row(db,adminScope)); assertEquals(beforeTarget,row(db,targetScope)); assertEquals(beforeOrg,row(db,orgScope));
                assertEquals(grant,grants.find(eq("_id",grantId)).first());
                assertEquals(0L,db.getCollection(MemberRevocationStore.OPERATIONS).countDocuments());
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments()); assertEquals(1L,db.getCollection(DELIVERY).countDocuments());
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document()));
                var revoked=new AtomicReference<MemberRevocationStore.Outcome>();
                var denied=race(pool,observer,()->admit.admit(new Command(org,targetRef,workflow,null,"before-revoke-race")),
                        ()->revoked.set(writer.revoke(cmd)));
                assertEquals(MemberRevocationStore.Decision.ACCEPTED,revoked.get().decision());
                assertEquals(DENIED,denied.decision()); assertNull(denied.rootId());
                assertEquals(DENIED,admit.admit(existing).decision());
                assertNull(members.find(eq("_id",targetMember.getId())).first());
                assertEquals(4L,members.countDocuments());
                assertEquals(targetAccount,db.getCollection(CollectionNames.USER_ACCOUNTS).find(eq("_id",target.getId())).first());
                assertEquals(immutable,db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(eq("_id",snapshot.getId())).first());
                assertEquals(1L,db.getCollection(ROOTS).countDocuments()); // committed work remains; not cancellation
                for(Document usage:db.getCollection(USAGE).find()) assertEquals(1L,usage.getLong("count"));
                var replay=writer.revoke(cmd);
                assertEquals(MemberRevocationStore.Decision.REPLAYED,replay.decision()); assertEquals(revoked.get().eventId(),replay.eventId());
                assertEquals(MemberRevocationStore.Decision.CONFLICT,writer.revoke(new MemberRevocationStore.Command(org,adminRef,target.getId(),new ObjectId(),1L,cmd.idempotencyKey())).decision());
                assertEquals(1L,db.getCollection(MemberRevocationStore.OPERATIONS).countDocuments());
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments()); assertEquals(2L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(2L,grants.find(eq("_id",grantId)).first().getLong("fence"));
                var audit=db.getCollection(JOURNAL).find(eq("_id",revoked.get().eventId())).first();
                assertEquals("MEMBER_REVOKE_QA",audit.get("action"));
                assertEquals(new Document("previousRole","MEMBER").append("targetUserRef",targetRef),audit.get("metadata"));
                assertFalse(audit.toJson().contains(cmd.idempotencyKey()));
                // Exact scoped replay reauthorization after grant revocation.
                grants.updateOne(eq("_id",grantId),set("state","REVOKED"));
                assertEquals(MemberRevocationStore.Decision.DENIED,writer.revoke(cmd).decision());
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(1,observer.writeConflicts.get());
                System.out.println("PASS: actual non-admin mapped member removal, source actor/target/org guards, stale admission real WriteConflict then denial, no recharge, scoped replay and audit rollback; admin/self/platform/foreign denied, committed work and accounts unchanged");
            }finally{pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));db.drop();}
        }
    }

    private static <T> T race(ExecutorService pool,SourceGuardCommandObserver observer,Callable<T> read,Runnable write) throws Exception {
        var pause=new Pause();
        assertTrue(observer.next.compareAndSet(null,pause));
        int before=observer.writeConflicts.get();
        var future=pool.submit(read);
        try {
            assertTrue(pause.reached.await(10,TimeUnit.SECONDS),"Actual admission guard find did not reach barrier");
            write.run();
        } finally {
            pause.proceed.countDown();
        }
        var result=future.get(40,TimeUnit.SECONDS);
        assertFalse(pause.timedOut);
        assertEquals(before+1,observer.writeConflicts.get(),"Expected one actual Mongo code 112 update failure");
        return result;
    }

    private static final class Pause {
        private final CountDownLatch reached=new CountDownLatch(1), proceed=new CountDownLatch(1);
        private volatile boolean timedOut;
    }
    /** Driver monitoring only in QA; never log/store Mongo command bodies or user data. */
    private static final class SourceGuardCommandObserver implements CommandListener {
        private final AtomicReference<Pause> next=new AtomicReference<>();
        private final AtomicInteger writeConflicts=new AtomicInteger();
        @Override public void commandStarted(CommandStartedEvent event) {
            if (!"find".equals(event.getCommandName()) || !event.getCommand().containsKey("find")
                    || !event.getCommand().get("find").isString()
                    || !ScopedSourceWriteFence.COLLECTION.equals(event.getCommand().getString("find").getValue())) return;
            var pause=next.getAndSet(null);
            if (pause==null) return;
            pause.reached.countDown();
            try { if(!pause.proceed.await(15,TimeUnit.SECONDS)) pause.timedOut=true; }
            catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); pause.timedOut=true; }
        }
        @Override public void commandFailed(CommandFailedEvent event) {
            if ("update".equals(event.getCommandName()) && event.getThrowable() instanceof MongoException failure
                    && failure.getCode()==112) writeConflicts.incrementAndGet();
        }
        @Override public void commandSucceeded(CommandSucceededEvent event) {
            if (!"update".equals(event.getCommandName()) || !event.getResponse().containsKey("writeErrors")
                    || !event.getResponse().get("writeErrors").isArray()) return;
            for(var value:event.getResponse().getArray("writeErrors"))
                if(value.isDocument() && value.asDocument().get("code")!=null && value.asDocument().get("code").isInt32()
                        && value.asDocument().getInt32("code").getValue()==112) writeConflicts.incrementAndGet();
        }
    }

    private static void republish(MongoClient client,MongoDatabase db,ScopedSourceWriteFence fence,
            ScopedSourceWriteFence.Scope scope,MongoTemplate template,WorkflowVersionSnapshotMapper mapper,
            WorkflowDefinition def,UserAccount actor,int previous,int next) {
        Document mapped=new Document();
        template.getConverter().write(snapshot(mapper,def,next,WorkflowVersionSnapshotType.PUBLISHED,actor),mapped);
        try(var writer=begin(client)) {
            fence.fenceMutation(writer,List.of(scope));
            db.getCollection(CollectionNames.WORKFLOW_VERSIONS).insertOne(writer,mapped);
            assertEquals(1L,db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).updateOne(writer,
                    and(eq("_id",def.getId()),eq("organizationId",def.getOrganizationId()),eq("publishedVersion",previous)),
                    set("publishedVersion",next)).getModifiedCount());
            writer.commitTransaction();
        }
    }
    private static void revoke(MongoClient client,MongoDatabase db,ScopedSourceWriteFence fence,
            ScopedSourceWriteFence.Scope scope,OrganizationMembership member) {
        try(var writer=begin(client)) {
            fence.fenceMutation(writer,List.of(scope));
            assertEquals(1L,db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).deleteOne(writer,
                    and(eq("_id",member.getId()),eq("organizationId",member.getOrganizationId()),eq("userId",member.getUserId()))).getDeletedCount());
            writer.commitTransaction();
        }
    }
    private static void assertBusinessCounts(MongoDatabase db,String org,long n) {
        for(String collection:List.of(ADMISSIONS,ROOTS,JOURNAL,DELIVERY,OUTBOX)) assertEquals(n,db.getCollection(collection).countDocuments(),collection);
        assertEquals(n==0 ? 0L : 2L,db.getCollection(USAGE).countDocuments());
        for(Document usage:db.getCollection(USAGE).find()) assertEquals(n,usage.getLong("count"));
        assertEquals(n,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("admissionSequence"));
    }
    private static ClientSession begin(MongoClient client) {
        var session=client.startSession();
        session.startTransaction(TransactionOptions.builder().readConcern(ReadConcern.SNAPSHOT)
                .readPreference(ReadPreference.primary()).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
        return session;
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
