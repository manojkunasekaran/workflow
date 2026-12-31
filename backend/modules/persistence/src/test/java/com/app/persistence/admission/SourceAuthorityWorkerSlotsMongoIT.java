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
class SourceAuthorityWorkerSlotsMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));

    @Test
    void realMappedSourceAdmissionThroughStrictSlotRaceDoesNotRechargeOrLoseAudit() throws Exception {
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
            String name = "wap_qa_source_slots_" + UUID.randomUUID().toString().replace("-","");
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

                var originals = new ArrayList<Outcome>();
                var commands = new ArrayList<Command>();
                for (int i = 0; i < 3; i++) {
                    Command command = command(actor,orgA,workflowA,"distinct-"+i);
                    commands.add(command);
                    Outcome admitted = admissionsA.admit(command);
                    assertEquals(Decision.ACCEPTED,admitted.decision());
                    assertEquals(Integer.valueOf(130),admitted.version());
                    originals.add(admitted);
                }
                assertEquals(3L,originals.stream().map(Outcome::rootId).distinct().count());
                assertEquals(Decision.DAILY_QUOTA,admissionsA.admit(command(actor,orgA,workflowA,"excess")).decision());
                assertEquals(Decision.DENIED,admissionsA.admit(command(actor,orgA,workflowB,"foreign")).decision());
                var otherCommand = command(actor,orgB,workflowB,"independent");
                Outcome other = admissionsB.admit(otherCommand);
                assertEquals(Decision.ACCEPTED,other.decision());
                assertEquals(Integer.valueOf(130),other.version());
                assertEquals(4L,db.getCollection(ADMISSIONS).countDocuments());
                var quotaBefore = rows(db,USAGE);
                assertEquals(4,quotaBefore.size());
                for (Document bucket : quotaBefore) {
                    long count = orgA.equals(bucket.getString("scopeId")) ? 3L : 1L;
                    assertEquals(count,bucket.getLong("count"));
                }

                // Point outbox ownership and synthetic configured evidence, not a real Rabbit delivery.
                var publisher = new DispatchOutboxStore(db,CLOCK,new DispatchOutboxStore.Limits(
                        3,Duration.ofSeconds(5),Duration.ofSeconds(1),Duration.ofSeconds(4)));
                var intents = new ArrayList<Intent>();
                for (int i = 0; i < originals.size(); i++) {
                    var intent = new Intent(orgA,originals.get(i).rootId(),0);
                    var lease = publisher.claim(intent,"qa-publisher").orElseThrow();
                    if (i != 1) assertTrue(publisher.markSent(lease,ConfirmEvidence.POSITIVE_ROUTED));
                    intents.add(intent);
                }
                var otherIntent = new Intent(orgB,other.rootId(),0);
                assertTrue(publisher.markSent(publisher.claim(otherIntent,"qa-publisher").orElseThrow(),
                        ConfirmEvidence.POSITIVE_ROUTED));
                var workersA = new WorkerLeaseStore(clientA,name,CLOCK,LIMITS,Duration.ofSeconds(10));
                var workersB = new WorkerLeaseStore(clientB,name,CLOCK,LIMITS,Duration.ofSeconds(10));
                assertTrue(workersA.claim(intents.getFirst(),"qa-legacy").isEmpty());
                assertTrue(workersA.claimWithTenantConcurrencySlot(
                        new Intent(orgB,intents.getFirst().executionId(),0),"qa-foreign").isEmpty());

                var barrier = new CountDownLatch(3);
                var pool = Executors.newFixedThreadPool(3);
                var winners = new ArrayList<WorkerLeaseStore.Lease>();
                try {
                    var futures = new ArrayList<java.util.concurrent.Future<Optional<WorkerLeaseStore.Lease>>>();
                    for (int i = 0; i < intents.size(); i++) {
                        int index = i;
                        futures.add(pool.submit(() -> {
                            barrier.countDown();
                            assertTrue(barrier.await(10,TimeUnit.SECONDS));
                            return (index % 2 == 0 ? workersA : workersB)
                                    .claimWithTenantConcurrencySlot(intents.get(index),"qa-worker-"+index);
                        }));
                    }
                    for (var future : futures) future.get(40,TimeUnit.SECONDS).ifPresent(winners::add);
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
                }
                assertEquals(1,winners.size());
                var winner = winners.getFirst();
                assertTrue(workersA.holdsLease(winner));
                assertEquals(1L,guard(db,orgA).getLong("concurrencyInUse"));
                assertEquals(3L,guard(db,orgA).getLong("admissionSequence"));
                assertEquals(1L,db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                for (Intent intent : intents) {
                    Document root = root(db,intent);
                    assertEquals(Integer.valueOf(130),root.get("workflowVersion"));
                    assertEquals(orgA,root.get("organizationId"));
                    assertEquals(workflowA,root.get("workflowDefinitionId"));
                    if (intent.equals(winner.intent())) {
                        assertEquals("RUNNING",root.getString("status"));
                        assertEquals(Boolean.TRUE,root.getBoolean("concurrencySlotHeld"));
                        assertEquals(1L,root.getLong("workerFence"));
                        assertEquals(1L,root.getLong("concurrencySlotEpoch"));
                        var mapped = template.findById(intent.executionId(),WorkflowExecution.class);
                        assertNotNull(mapped);
                        assertEquals("RUNNING",mapped.getStatus().name());
                        assertEquals(Integer.valueOf(130),mapped.getWorkflowVersion());
                    } else {
                        assertEquals("QUEUED",root.getString("status"));
                        assertEquals(0L,root.getLong("workerFence"));
                        assertFalse(root.containsKey("concurrencySlotHeld"));
                        assertFalse(root.containsKey("workerOwner"));
                    }
                    assertTrue(workersB.claimWithTenantConcurrencySlot(intent,"qa-duplicate").isEmpty());
                }
                assertEquals(5L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(5L,db.getCollection(DELIVERY).countDocuments());
                Document held = db.getCollection(CONCURRENCY_SLOTS).find(eq("_id",winner.intent().executionId())).first();
                assertEquals("HELD",held.getString("status"));
                assertEquals(orgA,held.getString("organizationId"));
                assertEquals(1L,held.getLong("inventoryEpoch"));
                assertEquals(1L,held.getLong("workerFence"));
                assertEquals(1L,held.getLong("policyRevision"));
                assertEquals(quotaBefore,rows(db,USAGE));
                for (int i = 0; i < commands.size(); i++) {
                    Outcome replay = admissionsA.admit(commands.get(i));
                    assertEquals(Decision.REPLAYED,replay.decision());
                    assertEquals(originals.get(i).rootId(),replay.rootId());
                    assertEquals(Integer.valueOf(130),replay.version());
                }
                assertEquals(quotaBefore,rows(db,USAGE));
                System.out.println("PASS: actual Spring-mapped OAUTH member current-pin admission creates 3 distinct same-tenant roots; cap1 across two worker clients yields exactly one fenced claim; duplicate/foreign/legacy denied, source replay uncharged");

                // Other tenant capacity is independent; force real audit validator rejection
                // after provisional guard increment, slot insertion and root update.
                Document rootBefore = root(db,otherIntent);
                Document guardBefore = guard(db,orgB);
                var journalsBefore = rows(db,JOURNAL);
                var deliveriesBefore = rows(db,DELIVERY);
                db.runCommand(new Document("collMod",JOURNAL)
                        .append("validator",new Document("action",new Document("$ne","WORKER_CLAIM"))));
                assertThrows(WorkerLeaseStore.StoreUnavailable.class,
                        () -> workersB.claimWithTenantConcurrencySlot(otherIntent,"qa-worker-other"));
                assertEquals(rootBefore,root(db,otherIntent));
                assertEquals(guardBefore,guard(db,orgB));
                assertNull(db.getCollection(CONCURRENCY_SLOTS).find(eq("_id",other.rootId())).first());
                assertEquals(journalsBefore,rows(db,JOURNAL));
                assertEquals(deliveriesBefore,rows(db,DELIVERY));
                assertEquals(quotaBefore,rows(db,USAGE));
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));
                assertTrue(workersB.claimWithTenantConcurrencySlot(otherIntent,"qa-worker-other").isPresent());
                assertEquals(1L,guard(db,orgB).getLong("concurrencyInUse"));
                assertEquals(1L,guard(db,orgB).getLong("admissionSequence"));
                assertEquals(1L,guard(db,orgA).getLong("concurrencyInUse"));
                assertEquals(2L,db.getCollection(CONCURRENCY_SLOTS).countDocuments());
                assertEquals(4L,db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(4L,db.getCollection(ROOTS).countDocuments());
                assertEquals(4L,db.getCollection(OUTBOX).countDocuments());
                assertEquals(6L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(6L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(2L,db.getCollection(JOURNAL).countDocuments(eq("action","WORKER_CLAIM")));
                for (Document event : db.getCollection(JOURNAL).find(eq("action","WORKER_CLAIM"))) {
                    assertEquals(Integer.valueOf(130),event.get("workflowVersion"));
                    assertEquals(1L,event.getLong("workerFence"));
                    assertEquals(1L,event.getLong("policyVersion"));
                    assertEquals(1L,db.getCollection(DELIVERY).countDocuments(and(eq("eventId",event.getString("eventId")),
                            eq("partitionScopeId",event.getString("organizationId")),eq("status","PENDING"))));
                }
                assertEquals(Decision.REPLAYED,admissionsB.admit(otherCommand).decision());
                assertEquals(quotaBefore,rows(db,USAGE));
                System.out.println("PASS: independent tenant cap1 and real server WORKER_CLAIM journal rejection roll root/occupancy/slot/audit delivery back; subsequent claim succeeds with exact canonical pinned audit and unchanged quota");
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
