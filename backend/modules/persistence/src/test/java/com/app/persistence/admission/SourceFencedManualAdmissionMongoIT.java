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

    private static Outcome race(ExecutorService pool,SourceGuardCommandObserver observer,Callable<Outcome> read,Runnable write) throws Exception {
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
