package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.mongodb.ConnectionString;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.app.persistence.admission.MongoManualAdmissionAuthorization.*;
import static com.mongodb.client.model.Filters.*;
import static org.junit.jupiter.api.Assertions.*;

/** QA ONLY: composition of dormant actual-source admission and strict slot primitives. */
class PreDispatchCancellationMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));

    @Test
    void actualSourceCancellationBeforeDispatchPreservesQuotaAndAtomicAudit() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name = "wap_qa_cancel_" + UUID.randomUUID().toString().replace("-","");
            var db = clientA.getDatabase(name);
            var template = new MongoTemplate(clientA,name);
            String orgA = new ObjectId().toHexString();
            String orgB = "qa-other-org";
            String workflowA = UUID.randomUUID().toString();
            String workflowB = UUID.randomUUID().toString();
            var actor = new UserAccount();
            actor.setId(new ObjectId());
            actor.setSignInMethod(SignInMethod.OAUTH);
            actor.setProviderUserId("synthetic-source-slot");
            actor.setPlatformAdmin(false);
            byte[] key = new byte[32];
            Arrays.fill(key,(byte)67);
            try {
                template.insert(actor);
                seedSource(template,actor,orgA,workflowA);
                seedSource(template,actor,orgB,workflowB);
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS)
                        .createIndex(memberKeys(),new IndexOptions().name(MEMBER_INDEX).unique(true));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS)
                        .createIndex(versionKeys(),new IndexOptions().name(VERSION_INDEX).unique(true));
                // Actual source authority, NOT a fake AdmissionStore.Authorization returning synthetic Pin.
                var admissionsA = admissions(clientA,db,actor,orgA,key);
                var admissionsB = admissions(clientA,db,actor,orgB,key);
                admissionsA.createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                db.getCollection(GUARDS).insertMany(List.of(guard(orgA,3),guard(orgB,2)));

                var cmd = command(actor,orgA,workflowA,"cancel-first");
                Outcome first = admissionsA.admit(cmd);
                assertEquals(Decision.ACCEPTED,first.decision());
                var cancelA = new PreDispatchCancellationStore(clientA,name,CLOCK,LIMITS,
                        openVerified(clientA,name,new VerifiedActor(actor.getId(),orgA),Duration.ofSeconds(5)).orElseThrow());
                var cancelB = new PreDispatchCancellationStore(clientB,name,CLOCK,LIMITS,
                        openVerified(clientB,name,new VerifiedActor(actor.getId(),orgA),Duration.ofSeconds(5)).orElseThrow());
                var publisher = new DispatchOutboxStore(db,CLOCK,new DispatchOutboxStore.Limits(
                        3,Duration.ofSeconds(5),Duration.ofSeconds(1),Duration.ofSeconds(4)));
                var intent = new Intent(orgA,first.rootId(),0);
                var quotaBefore = rows(db,USAGE);
                var before = rows(db,ROOTS);
                var guardBefore = rows(db,GUARDS);
                var outboxBefore = rows(db,OUTBOX);
                var journalBefore = rows(db,JOURNAL);
                var deliveryBefore = rows(db,DELIVERY);
                db.runCommand(new Document("collMod",DELIVERY).append("validator",
                        new Document("eventId",new Document("$in",deliveryBefore.stream().map(x -> x.getString("eventId")).toList()))));
                assertEquals(PreDispatchCancellationStore.Decision.UNAVAILABLE,cancelA.cancel(cmd,first.rootId()));
                assertEquals(before,rows(db,ROOTS));
                assertEquals(guardBefore,rows(db,GUARDS));
                assertEquals(outboxBefore,rows(db,OUTBOX));
                assertEquals(journalBefore,rows(db,JOURNAL));
                assertEquals(deliveryBefore,rows(db,DELIVERY));
                assertEquals(quotaBefore,rows(db,USAGE));
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document()));

                // Two independent cancellation clients: one new atomic terminal, one reauthorized replay.
                var pool = Executors.newFixedThreadPool(2);
                try {
                    var gate = new CountDownLatch(2);
                    var f1 = pool.submit(() -> { gate.countDown(); assertTrue(gate.await(10,TimeUnit.SECONDS));
                        return cancelA.cancel(cmd,first.rootId()); });
                    var f2 = pool.submit(() -> { gate.countDown(); assertTrue(gate.await(10,TimeUnit.SECONDS));
                        return cancelB.cancel(cmd,first.rootId()); });
                    assertEquals(java.util.Set.of(PreDispatchCancellationStore.Decision.CANCELLED,
                            PreDispatchCancellationStore.Decision.REPLAYED),
                            java.util.Set.of(f1.get(40,TimeUnit.SECONDS),f2.get(40,TimeUnit.SECONDS)));
                    assertTrue(publisher.claim(intent,"qa-publisher").isEmpty());
                    var workers = new WorkerLeaseStore(clientA,name,CLOCK,LIMITS,Duration.ofSeconds(10));
                    assertTrue(workers.claimWithTenantConcurrencySlot(intent,"qa-worker").isEmpty());
                    assertEquals(PreDispatchCancellationStore.CANCELLED,root(db,intent).getString("status"));
                    assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action",PreDispatchCancellationStore.CANCELLED)));
                    assertEquals(0L,db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                    assertEquals(quotaBefore,rows(db,USAGE));
                    assertEquals(Decision.REPLAYED,admissionsA.admit(cmd).decision());

                    // Actual mapped membership revoked: no replay, even for own historical root.
                    var membership = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                    Document member = membership.find(and(eq("organizationId",orgA),eq("userId",actor.getId()))).first();
                    membership.deleteOne(eq("_id",member.get("_id")));
                    assertEquals(PreDispatchCancellationStore.Decision.DENIED,cancelA.cancel(cmd,first.rootId()));
                    membership.insertOne(member);
                    assertEquals(PreDispatchCancellationStore.Decision.DENIED,cancelA.cancel(
                            command(actor,orgB,workflowB,"other"),first.rootId()));

                    // Publisher-vs-cancel race: exactly one wins, no cancellation after any ownership.
                    var cmd2 = command(actor,orgA,workflowA,"race");
                    Outcome second = admissionsA.admit(cmd2);
                    assertEquals(Decision.ACCEPTED,second.decision());
                    var intent2 = new Intent(orgA,second.rootId(),0);
                    var gate2 = new CountDownLatch(2);
                    var c = pool.submit(() -> { gate2.countDown(); assertTrue(gate2.await(10,TimeUnit.SECONDS));
                        return cancelB.cancel(cmd2,second.rootId()); });
                    var p = pool.submit(() -> { gate2.countDown(); assertTrue(gate2.await(10,TimeUnit.SECONDS));
                        return publisher.claim(intent2,"qa-racer"); });
                    var cancelOutcome = c.get(40,TimeUnit.SECONDS);
                    var publisherOutcome = p.get(40,TimeUnit.SECONDS);
                    if (publisherOutcome.isPresent()) {
                        assertEquals(PreDispatchCancellationStore.Decision.DENIED,cancelOutcome);
                        assertTrue(publisher.recordFailure(publisherOutcome.orElseThrow(),FailureReason.AMBIGUOUS_CONFIRM));
                        assertEquals(PreDispatchCancellationStore.Decision.DENIED,cancelA.cancel(cmd2,second.rootId()));
                    } else {
                        assertEquals(PreDispatchCancellationStore.Decision.CANCELLED,cancelOutcome);
                        assertEquals(PreDispatchCancellationStore.Decision.REPLAYED,cancelA.cancel(cmd2,second.rootId()));
                    }
                    // Force known ownership independently of race outcome: mark sent then worker claims.
                    var cmd3 = command(actor,orgA,workflowA,"claimed");
                    Outcome third = admissionsA.admit(cmd3);
                    assertEquals(Decision.ACCEPTED,third.decision());
                    var intent3 = new Intent(orgA,third.rootId(),0);
                    assertTrue(publisher.markSent(publisher.claim(intent3,"qa-publisher").orElseThrow(),ConfirmEvidence.POSITIVE_ROUTED));
                    assertTrue(workers.claimWithTenantConcurrencySlot(intent3,"qa-worker").isPresent());
                    assertEquals(PreDispatchCancellationStore.Decision.DENIED,cancelA.cancel(cmd3,third.rootId()));
                    assertEquals(1L,guard(db,orgA).getLong("concurrencyInUse"));
                    assertEquals(3L,guard(db,orgA).getLong("admissionSequence"));
                    for (Document bucket : rows(db,USAGE)) assertEquals(3L,bucket.getLong("count"));
                    System.out.println("PASS: real pre-dispatch cancellation, replay, membership/tenant denial, atomic audit delivery rollback, publisher race and claimed-root denial; no refund or slot release");
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
                }
            } finally {
                db.drop();
            }
        }
    }

    private static void seedSource(MongoTemplate template,UserAccount actor,String orgId,String workflow) {
        var org = new Organization();
        org.setId(orgId);
        org.setName("Synthetic QA tenant");
        template.insert(org);
        var member = new OrganizationMembership();
        member.setId(new ObjectId());
        member.setUserId(actor.getId());
        member.setOrganizationId(orgId);
        member.setRole(OrganizationRole.MEMBER);
        template.insert(member);
        var definition = new WorkflowDefinition();
        definition.setId(workflow);
        definition.setOrganizationId(orgId);
        definition.setName("Synthetic QA workflow");
        definition.setTasks(List.of());
        definition.setStatus(WorkflowStatus.PUBLISHED);
        definition.setPublishedVersion(130);
        template.insert(definition);
        var snapshot = new WorkflowVersionSnapshotMapper().toSnapshot(definition,130,
                WorkflowVersionSnapshotType.PUBLISHED,actor.getId().toHexString(),null,null,null);
        snapshot.setId(UUID.randomUUID().toString());
        template.insert(snapshot);
    }

    private static ManualAdmissionStore admissions(MongoClient client,MongoDatabase db,UserAccount actor,String org,byte[] key) {
        var authorization = openVerified(client,db.getName(),new VerifiedActor(actor.getId(),org),Duration.ofSeconds(5))
                .orElseThrow();
        return new ManualAdmissionStore(client,db.getName(),CLOCK,LIMITS,key,authorization);
    }
    private static Command command(UserAccount actor,String org,String workflow,String key) {
        return new Command(org,actor.getId().toHexString(),workflow,null,key);
    }
    private static Document guard(String org,long quotaCap) {
        return new Document("_id",org).append("state","ACTIVE").append("revision",1L).append("zone","UTC")
                .append("daily",quotaCap).append("monthly",quotaCap).append("testDaily",0L).append("testMonthly",0L)
                .append("admissionSequence",0L).append("concurrencyState","READY").append("concurrencyEpoch",1L)
                .append("concurrencyCap",1L).append("concurrencyInUse",0L);
    }
    private static Document guard(MongoDatabase db,String org) {
        return db.getCollection(GUARDS).find(eq("_id",org)).first();
    }
    private static Document root(MongoDatabase db,Intent intent) {
        return db.getCollection(ROOTS).find(eq("_id",intent.executionId())).first();
    }
    private static List<Document> rows(MongoDatabase db,String collection) {
        return db.getCollection(collection).find().sort(new Document("_id",1)).into(new ArrayList<>());
    }
}
