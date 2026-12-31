package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.core.admission.NativeCoreQaBridge;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.ClassifiedPayloadProtection.*;
import com.app.crypto.payload.NativeHashResult;
import com.app.crypto.payload.NativeHashResult.Identity;
import org.bson.BsonType;
import org.bson.types.Binary;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Date;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.mongodb.ConnectionString;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.TransactionOptions;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import com.app.messaging.dispatch.RabbitDispatchPublishPort;
import com.app.common.model.dispatch.DispatchPublishPort;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import java.util.Map;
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
import static com.app.persistence.admission.WorkerLeaseStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.app.persistence.admission.MongoManualAdmissionAuthorization.*;
import static com.mongodb.client.model.Filters.*;
import static org.junit.jupiter.api.Assertions.*;

/** QA ONLY: actual mapped source, genuine Rabbit delivery, core native operation and encrypted atomic checkpoint. */
class ActualNativeManualSettlementRabbitMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30, 3, Duration.ofSeconds(30));
    private static final String KNOWN = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test void manualSettlementOnlyAfterKnownDurableTerminal() throws Exception {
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
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_native_source_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var template = new MongoTemplate(clientA, name);
            String orgA = new ObjectId().toHexString(), orgB = "qa-other-org";
            String workflowA = UUID.randomUUID().toString(), workflowB = UUID.randomUUID().toString();
            var actor = new UserAccount();
            actor.setId(new ObjectId());
            actor.setSignInMethod(SignInMethod.OAUTH);
            actor.setProviderUserId("synthetic-source-native");
            actor.setPlatformAdmin(false);
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 67);
            try {
                template.insert(actor);
                seedSource(template, actor, orgA, workflowA);
                seedSource(template, actor, orgB, workflowB);
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS)
                        .createIndex(memberKeys(), new IndexOptions().name(MEMBER_INDEX).unique(true));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS)
                        .createIndex(versionKeys(), new IndexOptions().name(VERSION_INDEX).unique(true));
                var admissionsA = admissions(clientA, db, actor, orgA, key);
                var admissionsB = admissions(clientA, db, actor, orgB, key);
                admissionsA.createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                db.getCollection(GUARDS).insertMany(List.of(guard(orgA, 3), guard(orgB, 2)));
                var occurrences = new TaskOccurrenceStore(clientA, name, CLOCK, LIMITS, 16);
                occurrences.createSchemaForVerifiedEmptyFixture();
                var graph = MongoDurableGraphResolver.openVerified(clientA, name, template.getConverter(), Duration.ofSeconds(5)).orElseThrow();
                var runner = new AdmissionTransactionRunner(clientA, CLOCK, LIMITS);
                var firstCommand = command(actor, orgA, workflowA, "first");
                var actorScope = ScopedSourceWriteFence.Scope.actor(actor.getId());
                var orgAScope = ScopedSourceWriteFence.Scope.organization(orgA);
                var orgBScope = ScopedSourceWriteFence.Scope.organization(orgB);
                db.createCollection(ScopedSourceWriteFence.COLLECTION);
                var sourceGuards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                // Missing readiness is a fail-closed state, not permission to use old prototype.
                assertEquals(Decision.UNAVAILABLE, admissionsA.admit(firstCommand).decision());
                for (String coll : List.of(ADMISSIONS, ROOTS, JOURNAL, DELIVERY, OUTBOX, USAGE))
                    assertEquals(0L, db.getCollection(coll).countDocuments(), coll);
                assertEquals(0L, sourceGuards.countDocuments());
                sourceGuards.insertMany(List.of(sourceGuard(actorScope), sourceGuard(orgAScope), sourceGuard(orgBScope)));
                var first = admissionsA.admit(firstCommand);
                var secondCommand = command(actor, orgB, workflowB, "second");
                var second = admissionsB.admit(secondCommand);
                assertEquals(Decision.ACCEPTED, first.decision());
                assertEquals(Decision.ACCEPTED, second.decision());
                assertEquals(Decision.DENIED, admissionsA.admit(command(actor, orgA, workflowB, "foreign")).decision());
                assertEquals(Integer.valueOf(130), first.version());
                assertEquals(2L, sourceGuards.find(eq("_id", actorScope.guardId())).first().getLong("serialization"));
                assertEquals(1L, sourceGuards.find(eq("_id", orgAScope.guardId())).first().getLong("serialization"));
                assertEquals(1L, sourceGuards.find(eq("_id", orgBScope.guardId())).first().getLong("serialization"));
                var quota = rows(db, USAGE);
                var firstIntent = new Intent(orgA, first.rootId(), 0);
                var secondIntent = new Intent(orgB, second.rootId(), 0);

                // Actual draft mutation after admission: different task and literal.
                var draft = template.findById(workflowA, WorkflowDefinition.class);
                assertNotNull(draft);
                var changed = task("changed", null);
                ((DataTransformTaskParameters) changed.getParameters()).setInputData("draft-not-original");
                draft.setTasks(List.of(changed));
                // A synthetic coordinated writer publishes changed graph version 131 in its own client and transaction.
                var next = new WorkflowVersionSnapshotMapper().toSnapshot(draft, 131,
                        WorkflowVersionSnapshotType.PUBLISHED, actor.getId().toHexString(), null, null, null);
                next.setId(UUID.randomUUID().toString());
                var mapped = new Document();
                template.getConverter().write(next, mapped);
                var mappedDefinition = new Document();
                draft.setPublishedVersion(131);
                template.getConverter().write(draft, mappedDefinition);
                var writerFence = new ScopedSourceWriteFence(clientB, name);
                try (var writer = clientB.startSession()) {
                    writer.startTransaction(TransactionOptions.builder().readConcern(ReadConcern.SNAPSHOT)
                            .readPreference(ReadPreference.primary()).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                    writerFence.fenceMutation(writer, List.of(orgAScope));
                    var writerDb = clientB.getDatabase(name);
                    writerDb.getCollection(CollectionNames.WORKFLOW_VERSIONS).insertOne(writer, mapped);
                    assertEquals(1L, writerDb.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).replaceOne(writer,
                            and(eq("_id", workflowA), eq("organizationId", orgA), eq("publishedVersion", 130)),
                            mappedDefinition).getModifiedCount());
                    writer.commitTransaction();
                }
                assertEquals(2L, sourceGuards.find(eq("_id", orgAScope.guardId())).first().getLong("authorityRevision"));

                int rp = Integer.parseInt(System.getenv("WAP_QA_RABBIT_PORT"));
                assertTrue(rp > 0 && rp <= 65535);
                ConnectionFactory factory = new ConnectionFactory();
                factory.setHost("127.0.0.1"); factory.setPort(rp);
                factory.setUsername("wap_qa"); factory.setPassword("synthetic_fixture_only");
                factory.setVirtualHost("wap_qa"); factory.setAutomaticRecoveryEnabled(false);
                factory.setTopologyRecoveryEnabled(false); factory.setConnectionTimeout(5000);
                factory.setHandshakeTimeout(5000); factory.setChannelRpcTimeout(5000);
                try (var connection = factory.newConnection("wap-qa-native-settlement"); var channel = connection.createChannel()) {
                    channel.exchangeDeclare("qa.native.settlement", "direct", true);
                    channel.queueDeclare("qa.native.settlement.queue", true, false, false, null);
                    channel.queueBind("qa.native.settlement.queue", "qa.native.settlement", "routed");
                    var dispatch = new DispatchOutboxStore(db, CLOCK,
                            new DispatchOutboxStore.Limits(3, Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                    dispatch.createClaimIndexesForFixture();
                    var portAdapter = new RabbitDispatchPublishPort(connection, "qa.native.settlement", "routed");
                    var publisher = new DispatchLeasePublisher(dispatch, portAdapter, CLOCK);
                    var workersA = new WorkerLeaseStore(clientA, name, CLOCK, LIMITS, Duration.ofSeconds(30));
                    var workersB = new WorkerLeaseStore(clientB, name, CLOCK, LIMITS, Duration.ofSeconds(30));
                    var checkpointA = new NativeMultiResultStore(clientA, name, CLOCK, LIMITS, Duration.ofHours(1));
                    var checkpointB = new NativeMultiResultStore(clientB, name, CLOCK, LIMITS, Duration.ofHours(1));
                    var terminal = new FixtureTerminalStore(clientA, name, CLOCK, LIMITS);
                    var keys = new FixtureKeys();
                    var protection = new ClassifiedPayloadProtection(keys, (action, ctx) -> true, 128);
                    Instant expiry = CLOCK.instant().plusSeconds(600);

                    assertEquals(DispatchLeasePublisher.Outcome.SENT,
                            publisher.publish(dispatch.claim(firstIntent, "publisher").orElseThrow(), Duration.ofSeconds(10)));
                    var deliveryChannel=connection.createChannel();
                    var unknownChannel=connection.createChannel();
                    var settlement=new NativeQaSettlementReadStore(clientA,name,CLOCK,LIMITS,graph);
                    var firstDelivery=deliveryChannel.basicGet("qa.native.settlement.queue",false);
                    assertEquals(firstIntent,strictIntent(db,firstDelivery).orElseThrow());
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(firstIntent));
                    var lease = workersA.claimWithTenantConcurrencySlot(firstIntent, "worker-a").orElseThrow();
                    var source=readSnapshot(runner,graph,db,lease).orElseThrow();
                    Identity id0=identityFrom(source,lease,0),id1=identityFrom(source,lease,1);
                    assertEquals("alpha",id0.taskRef()); assertEquals("beta",id1.taskRef());
                    assertFalse(checkpointA.prepare(lease,id1,graph,List.of()));
                    assertTrue(checkpointA.prepare(lease,id0,graph,List.of()));
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(firstIntent));
                    assertFalse(checkpointA.prepare(lease,id0,graph,List.of()));
                    var e0=new NativeMultiResultStore.Evidence(NativeCoreQaBridge.sealActualMappedTask(protection,id0,source),expiry);
                    assertFalse(checkpointA.prepare(lease,id1,graph,List.of(e0)));
                    // A second seal is created while this exact occurrence remains prepared.
                    var alternate0=new NativeMultiResultStore.Evidence(NativeCoreQaBridge.sealActualMappedTask(protection,id0,source),expiry);
                    int beforeKeyCalls=keys.calls;
                    assertTrue(checkpointA.stage(lease,id0,graph,List.of(),e0));
                    assertEquals(beforeKeyCalls,keys.calls);
                    assertEquals(1L,root(db,firstIntent).getLong("taskOccurrenceCursor"));
                    assertFalse(checkpointA.complete(lease,graph,List.of(e0)));
                    assertFalse(terminal.complete(lease));
                    assertFalse(occurrences.commitResult(lease,new TaskOccurrenceStore.Occurrence(1,"beta")));
                    // A distinct authentic seal for the same identity cannot replace stage-zero evidence.
                    assertFalse(checkpointA.prepare(lease,id1,graph,List.of(alternate0)));
                    assertTrue(checkpointA.prepare(lease,id1,graph,List.of(e0)));
                    var e1=new NativeMultiResultStore.Evidence(NativeCoreQaBridge.sealActualMappedTask(protection,id1,source),expiry);
                    assertFalse(checkpointA.stage(lease,id1,graph,List.of(e0),e0));
                    assertFalse(checkpointA.stage(lease,id1,graph,List.of(alternate0),e1));
                    Document step1before=db.getCollection(OCCURRENCES).find(eq("_id",firstIntent.executionId()+":1")).first();
                    Document step0before=db.getCollection(OCCURRENCES).find(eq("_id",firstIntent.executionId()+":0")).first();
                    assertEquals(1L,step0before.getLong("nativeContinuationFence"));
                    db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document("status",new Document("$ne","PENDING"))));
                    try {
                        assertThrows(NativeMultiResultStore.StoreUnavailable.class,()->checkpointA.stage(lease,id1,graph,List.of(e0),e1));
                        assertEquals(step1before,db.getCollection(OCCURRENCES).find(eq("_id",firstIntent.executionId()+":1")).first());
                        assertEquals(step0before,db.getCollection(OCCURRENCES).find(eq("_id",firstIntent.executionId()+":0")).first());
                        assertEquals(1L,root(db,firstIntent).getLong("taskOccurrenceCursor"));
                    } finally { db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document())); }
                    assertTrue(checkpointA.stage(lease,id1,graph,List.of(e0),e1));
                    assertEquals(2L,db.getCollection(OCCURRENCES).find(eq("_id",firstIntent.executionId()+":0")).first().getLong("nativeContinuationFence"));
                    assertFalse(checkpointA.stage(lease,id1,graph,List.of(e0),e1));
                    assertEquals(2L,root(db,firstIntent).getLong("taskOccurrenceCursor"));
                    assertEquals("RUNNING",root(db,firstIntent).getString("status"));
                    assertEquals(1L,guard(db,orgA).getLong("concurrencyInUse"));
                    assertHash(db,protection,id0,KNOWN);
                    assertHash(db,protection,id1,"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
                    var duplicate=new DispatchPublishPort.Envelope(1,firstIntent.executionId(),0,firstIntent.executionId()+":0");
                    assertEquals(DispatchPublishPort.Result.ROUTED,portAdapter.publish(duplicate,Duration.ofSeconds(10)));
                    var duplicateDelivery=deliveryChannel.basicGet("qa.native.settlement.queue",false);
                    assertEquals(firstIntent,strictIntent(db,duplicateDelivery).orElseThrow());
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(firstIntent));
                    assertTrue(workersB.claimWithTenantConcurrencySlot(firstIntent,"duplicate-worker").isEmpty());
                    var forged=new WorkerLeaseStore.Lease(new Intent(orgB,firstIntent.executionId(),0),lease.owner(),lease.fence(),lease.expiresAt());
                    var stale=new WorkerLeaseStore.Lease(lease.intent(),lease.owner(),lease.fence()+1,lease.expiresAt());
                    assertFalse(checkpointA.complete(forged,graph,List.of(e0,e1)));
                    assertFalse(checkpointA.complete(stale,graph,List.of(e0,e1)));
                    assertFalse(checkpointA.complete(lease,graph,List.of(e1,e0)));
                    assertFalse(checkpointA.complete(lease,graph,List.of(e0,e0)));
                    var occurrence=db.getCollection(OCCURRENCES);
                    String secondId=firstIntent.executionId()+":1";
                    Document secondRow=occurrence.find(eq("_id",secondId)).first();
                    occurrence.deleteOne(eq("_id",secondId));
                    assertFalse(checkpointA.complete(lease,graph,List.of(e0,e1)));
                    occurrence.insertOne(secondRow);
                    occurrence.updateOne(eq("_id",secondId),com.mongodb.client.model.Updates.set("nativeCiphertextExpiresAt",Date.from(expiry.plusSeconds(1))));
                    assertFalse(checkpointA.complete(lease,graph,List.of(e0,e1)));
                    occurrence.updateOne(eq("_id",secondId),com.mongodb.client.model.Updates.set("nativeCiphertextExpiresAt",Date.from(expiry)));
                    occurrence.updateOne(eq("_id",secondId),com.mongodb.client.model.Updates.set("fixtureBooleanResult",true));
                    assertFalse(checkpointA.complete(lease,graph,List.of(e0,e1)));
                    occurrence.updateOne(eq("_id",secondId),com.mongodb.client.model.Updates.unset("fixtureBooleanResult"));
                    // Genuine second tenant delivery; unknown at ordinal one freezes previously staged cursor.
                    var early=dispatch.claim(secondIntent,"publisher").orElseThrow();
                    var secondEnvelope=new DispatchPublishPort.Envelope(1,secondIntent.executionId(),0,secondIntent.executionId()+":0");
                    assertEquals(DispatchPublishPort.Result.ROUTED,portAdapter.publish(secondEnvelope,Duration.ofSeconds(10)));
                    var unresolvedDelivery=unknownChannel.basicGet("qa.native.settlement.queue",false);
                    assertEquals(secondIntent,strictIntent(db,unresolvedDelivery).orElseThrow());
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(secondIntent));
                    var unknownLease=workersB.claimWithTenantConcurrencySlot(secondIntent,"worker-b").orElseThrow();
                    assertTrue(dispatch.markSent(early,ConfirmEvidence.POSITIVE_ROUTED));
                    var graphB=MongoDurableGraphResolver.openVerified(clientB,name,new MongoTemplate(clientB,name).getConverter(),Duration.ofSeconds(5)).orElseThrow();
                    WorkflowVersion secondSource=readSnapshot(runner,graph,db,unknownLease).orElseThrow();
                    Identity u0=identityFrom(secondSource,unknownLease,0),u1=identityFrom(secondSource,unknownLease,1);
                    assertTrue(checkpointB.prepare(unknownLease,u0,graphB,List.of()));
                    var uE0=new NativeMultiResultStore.Evidence(NativeCoreQaBridge.sealActualMappedTask(protection,u0,secondSource),expiry);
                    assertTrue(checkpointB.stage(unknownLease,u0,graphB,List.of(),uE0));
                    assertFalse(checkpointB.prepare(unknownLease,u1,graphB,List.of(e0)));
                    assertTrue(checkpointB.prepare(unknownLease,u1,graphB,List.of(uE0)));
                    var uE1=new NativeMultiResultStore.Evidence(NativeCoreQaBridge.sealActualMappedTask(protection,u1,secondSource),expiry);
                    assertTrue(checkpointB.markUnknown(unknownLease,u1,graphB,List.of(uE0)));
                    assertFalse(checkpointB.stage(unknownLease,u1,graphB,List.of(uE0),uE1));
                    assertFalse(checkpointB.complete(unknownLease,graphB,List.of(uE0,uE1)));
                    assertFalse(checkpointB.prepare(unknownLease,u1,graphB,List.of(uE0)));
                    assertFalse(checkpointA.complete(lease,graphB,List.of(e0,e1)));
                    assertEquals(1L,root(db,secondIntent).getLong("taskOccurrenceCursor"));
                    assertTrue(root(db,secondIntent).getBoolean("taskOccurrenceBlocked"));
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(secondIntent));
                    assertEquals("OUTCOME_UNKNOWN",occurrence.find(eq("_id",secondIntent.executionId()+":1")).first().getString("state"));
                    assertFalse(occurrence.find(eq("_id",secondIntent.executionId()+":1")).first().containsKey("nativeCiphertext"));
                    // Complete with exact both artifacts; journal/delivery server validators rollback both occurrence markers and slot.
                    var beforeRoot=root(db,firstIntent); var beforeGuard=guard(db,orgA);
                    var beforeRows=rows(db,OCCURRENCES);var beforeSlots=rows(db,CONCURRENCY_SLOTS);
                    long beforeJournal=db.getCollection(JOURNAL).countDocuments(),beforeDelivery=db.getCollection(DELIVERY).countDocuments();
                    for(String collection:List.of(JOURNAL,DELIVERY)){
                        db.runCommand(new Document("collMod",collection).append("validator",collection.equals(JOURNAL)?
                                new Document("action",new Document("$ne","NATIVE_MULTI_TERMINAL_RELEASE")):new Document("status",new Document("$ne","PENDING"))));
                        try{
                            assertThrows(NativeMultiResultStore.StoreUnavailable.class,()->checkpointA.complete(lease,graph,List.of(e0,e1)));
                            assertEquals(beforeRoot,root(db,firstIntent));assertEquals(beforeGuard,guard(db,orgA));
                            assertEquals(beforeRows,rows(db,OCCURRENCES));assertEquals(beforeSlots,rows(db,CONCURRENCY_SLOTS));
                            assertEquals(beforeJournal,db.getCollection(JOURNAL).countDocuments());assertEquals(beforeDelivery,db.getCollection(DELIVERY).countDocuments());
                        } finally {db.runCommand(new Document("collMod",collection).append("validator",new Document()));}
                    }
                    var executor=Executors.newFixedThreadPool(2);
                    try{
                        var barrier=new CountDownLatch(2);
                        var one=executor.submit(()->{barrier.countDown();assertTrue(barrier.await(5,TimeUnit.SECONDS));return checkpointA.complete(lease,graph,List.of(e0,e1));});
                        var two=executor.submit(()->{barrier.countDown();assertTrue(barrier.await(5,TimeUnit.SECONDS));return checkpointB.complete(lease,graphB,List.of(e0,e1));});
                        assertNotEquals(one.get(30,TimeUnit.SECONDS),two.get(30,TimeUnit.SECONDS));
                    } finally {executor.shutdownNow();}
                    assertFalse(checkpointA.complete(lease,graph,List.of(e0,e1)));
                    assertEquals(NativeMultiResultStore.TERMINAL,root(db,firstIntent).getString("status"));
                    assertEquals(0L,guard(db,orgA).getLong("concurrencyInUse"));
                    assertEquals(1L,guard(db,orgB).getLong("concurrencyInUse"));
                    assertEquals("RELEASED",db.getCollection(CONCURRENCY_SLOTS).find(eq("_id",firstIntent.executionId())).first().getString("status"));
                    assertEquals("HELD",db.getCollection(CONCURRENCY_SLOTS).find(eq("_id",secondIntent.executionId())).first().getString("status"));
                    assertEquals(2L,occurrence.countDocuments(and(eq("rootExecutionId",firstIntent.executionId()),exists("nativeTerminalAt",true))));
                    assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","NATIVE_MULTI_TERMINAL_RELEASE")));
                    // Neither initial delivery nor duplicate received a successful ACK. Losing that actual
                    // consumer channel after exact terminal commit makes broker redeliver both.
                    assertEquals(NativeQaSettlementReadStore.Decision.KNOWN_TERMINAL,settlement.classify(firstIntent));
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(new Intent(orgB,firstIntent.executionId(),0)));
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(new Intent(orgA,firstIntent.executionId(),1)));
                    var savedRoot=root(db,firstIntent);
                    var slotRows=db.getCollection(CONCURRENCY_SLOTS);
                    var savedSlot=slotRows.find(eq("_id",firstIntent.executionId())).first();
                    slotRows.updateOne(eq("_id",firstIntent.executionId()),com.mongodb.client.model.Updates.set("status","HELD"));
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(firstIntent));
                    slotRows.replaceOne(eq("_id",firstIntent.executionId()),savedSlot);
                    var terminalJournal=db.getCollection(JOURNAL).find(and(eq("organizationId",orgA),eq("action","NATIVE_MULTI_TERMINAL_RELEASE"))).first();
                    db.getCollection(JOURNAL).deleteOne(eq("_id",terminalJournal.get("_id")));
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(firstIntent));
                    db.getCollection(JOURNAL).insertOne(terminalJournal);
                    assertEquals(NativeQaSettlementReadStore.Decision.KNOWN_TERMINAL,settlement.classify(firstIntent));
                    var beforeRedeliveryUsage=rows(db,USAGE);
                    var beforeRedeliveryOccurrences=rows(db,OCCURRENCES);
                    var beforeRedeliveryJournal=rows(db,JOURNAL);
                    var beforeRedeliverySlots=rows(db,CONCURRENCY_SLOTS);
                    deliveryChannel.close(); // real broker channel loss BEFORE any basicAck on this channel
                    try(var settlementChannel=connection.createChannel()){
                        for(int i=0;i<2;i++){
                            com.rabbitmq.client.GetResponse redelivery=null;
                            for(int poll=0;poll<30&&redelivery==null;poll++){
                                redelivery=settlementChannel.basicGet("qa.native.settlement.queue",false);
                                if(redelivery==null)Thread.sleep(20);
                            }
                            assertNotNull(redelivery);
                            assertTrue(redelivery.getEnvelope().isRedeliver());
                            var delivered=strictIntent(db,redelivery).orElseThrow();
                            assertEquals(firstIntent,delivered);
                            // No claim or native result generation is allowed again.
                            assertTrue(workersB.claimWithTenantConcurrencySlot(delivered,"duplicate-after-terminal").isEmpty());
                            assertEquals(NativeQaSettlementReadStore.Decision.KNOWN_TERMINAL,settlement.classify(delivered));
                            settlementChannel.basicAck(redelivery.getEnvelope().getDeliveryTag(),false);
                        }
                        assertNull(settlementChannel.basicGet("qa.native.settlement.queue",false));
                    }
                    assertEquals(savedRoot,root(db,firstIntent));
                    assertEquals(beforeRedeliveryUsage,rows(db,USAGE));
                    assertEquals(beforeRedeliveryOccurrences,rows(db,OCCURRENCES));
                    assertEquals(beforeRedeliveryJournal,rows(db,JOURNAL));
                    assertEquals(beforeRedeliverySlots,rows(db,CONCURRENCY_SLOTS));
                    // Real malformed and unsupported-generation deliveries are read manually and left
                    // unsettled. No successful ACK or blind requeue; test broker cleanup closes channel.
                    var badProps=new com.rabbitmq.client.AMQP.BasicProperties.Builder()
                            .messageId(firstIntent.executionId()+":0").deliveryMode(2).build();
                    channel.basicPublish("qa.native.settlement","routed",badProps,
                            ("{\"schemaVersion\":1,\"schemaVersion\":1,\"executionId\":\""+firstIntent.executionId()+"\",\"wakeGeneration\":0,\"intentId\":\""+firstIntent.executionId()+":0\"}").getBytes(StandardCharsets.UTF_8));
                    var nextProps=new com.rabbitmq.client.AMQP.BasicProperties.Builder()
                            .messageId(firstIntent.executionId()+":1").deliveryMode(2).build();
                    channel.basicPublish("qa.native.settlement","routed",nextProps,
                            ("{\"schemaVersion\":1,\"executionId\":\""+firstIntent.executionId()+"\",\"wakeGeneration\":1,\"intentId\":\""+firstIntent.executionId()+":1\"}").getBytes(StandardCharsets.UTF_8));
                    for(int i=0;i<2;i++){
                        com.rabbitmq.client.GetResponse blocked=null;
                        for(int poll=0;poll<30&&blocked==null;poll++){
                            blocked=unknownChannel.basicGet("qa.native.settlement.queue",false);
                            if(blocked==null)Thread.sleep(20);
                        }
                        assertNotNull(blocked);
                        assertTrue(strictIntent(db,blocked).isEmpty());
                    }
                    assertEquals(NativeQaSettlementReadStore.Decision.BLOCKED,settlement.classify(secondIntent));
                    assertEquals(1L,guard(db,orgB).getLong("concurrencyInUse"));
                    assertEquals(db.getCollection(JOURNAL).countDocuments(),db.getCollection(DELIVERY).countDocuments());
                    for(String coll:List.of(ROOTS,OCCURRENCES,JOURNAL,DELIVERY,OUTBOX)){
                        for(Document row:db.getCollection(coll).find()){
                            assertFalse(row.toJson().contains(KNOWN));
                            assertFalse(row.toJson().contains("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"));
                            if(!OCCURRENCES.equals(coll))assertFalse(row.toJson().contains("nativeCiphertext"));
                        }
                    }
                    assertEquals(Decision.REPLAYED, admissionsA.admit(firstCommand).decision());
                    assertEquals(quota, rows(db, USAGE));
                    assertEquals(3L, sourceGuards.find(eq("_id", actorScope.guardId())).first().getLong("serialization"));
                    assertEquals(3L, sourceGuards.find(eq("_id", orgAScope.guardId())).first().getLong("serialization"));
                    // Revoke only tenant B membership using coordinated synthetic writer; deny replay/new without charge.
                    try (var writer = clientB.startSession()) {
                        writer.startTransaction(TransactionOptions.builder().readConcern(ReadConcern.SNAPSHOT)
                                .readPreference(ReadPreference.primary()).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
                        writerFence.fenceMutation(writer, List.of(orgBScope));
                        assertEquals(1L, clientB.getDatabase(name).getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS)
                                .deleteOne(writer, and(eq("organizationId", orgB), eq("userId", actor.getId()))).getDeletedCount());
                        writer.commitTransaction();
                    }
                    var denied = admissionsB.admit(secondCommand);
                    assertEquals(Decision.DENIED, denied.decision());
                    assertNull(denied.rootId());
                    assertEquals(Decision.DENIED, admissionsB.admit(command(actor, orgB, workflowB, "revoked-new")).decision());
                    assertEquals(quota, rows(db, USAGE));
                    assertEquals(2L, db.getCollection(ROOTS).countDocuments());
                    assertEquals(3L, sourceGuards.find(eq("_id", actorScope.guardId())).first().getLong("serialization"));
                    assertEquals(2L, sourceGuards.find(eq("_id", orgBScope.guardId())).first().getLong("serialization"));
                    assertNull(channel.basicGet("qa.native.settlement.queue", false));
                    System.out.println("PASS: actual guarded multi native terminal, real manual-ACK channel loss and redelivery, exact known terminal duplicate settled only, unresolved and malformed unacked, no repeat effect or charge; no production consumer or recovery");
                }
            } finally { db.drop(); }
        }
    }

    /** Resolve the exact pin from the current held root INSIDE the primary snapshot callback. */
    private static Optional<WorkflowVersion> readSnapshot(AdmissionTransactionRunner runner, MongoDurableGraphResolver graph,
                                                           MongoDatabase db, WorkerLeaseStore.Lease lease) {
        var result = runner.run((session, now) -> {
            Document root = db.getCollection(ROOTS).find(session, and(active(lease, Date.from(now)),
                    scalar("concurrencySlotHeld", BsonType.BOOLEAN), eq("concurrencySlotHeld", true),
                    scalar("concurrencySlotEpoch", BsonType.INT64), gt("concurrencySlotEpoch", 0L),
                    scalar("workflowDefinitionId", BsonType.STRING), scalar("workflowVersion", BsonType.INT32),
                    gt("workflowVersion", 0), scalar("admissionId", BsonType.STRING))).first();
            if (root == null) return Optional.<WorkflowVersion>empty();
            String org = lease.intent().organizationId(), run = lease.intent().executionId();
            if (db.getCollection(CONCURRENCY_SLOTS).find(session, and(eq("_id", run),
                    scalar("organizationId", BsonType.STRING), eq("organizationId", org),
                    scalar("rootExecutionId", BsonType.STRING), eq("rootExecutionId", run),
                    scalar("status", BsonType.STRING), eq("status", "HELD"),
                    scalar("inventoryEpoch", BsonType.INT64), eq("inventoryEpoch", root.getLong("concurrencySlotEpoch")),
                    scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", lease.intent().wakeGeneration()),
                    scalar("workerFence", BsonType.INT64), eq("workerFence", lease.fence()))).first() == null)
                return Optional.<WorkflowVersion>empty();
            var pin = new DurableLinearGraphValidator.Pin(org, root.getString("workflowDefinitionId"), root.getInteger("workflowVersion"));
            return graph.resolveSnapshotForNativeProof(session, pin);
        });
        assertTrue(result instanceof AdmissionTransactionRunner.Committed<Optional<WorkflowVersion>>);
        return ((AdmissionTransactionRunner.Committed<Optional<WorkflowVersion>>) result).value();
    }

    private static Identity identityFrom(WorkflowVersion source, WorkerLeaseStore.Lease lease, int ordinal) {
        var pin = new DurableLinearGraphValidator.Pin(lease.intent().organizationId(),
                source.getWorkflowDefinitionId(), source.getVersion());
        var checked = DurableLinearGraphValidator.validate(pin, source).orElseThrow();
        assertEquals(2, checked.orderedTaskIds().size());
        return new Identity(pin.organizationId(), pin.definitionId(), pin.version(), source.getId(),
                lease.intent().executionId(), checked.orderedTaskIds().get(ordinal), ordinal,
                lease.intent().wakeGeneration(), lease.fence());
    }

    private static void assertHash(MongoDatabase db,ClassifiedPayloadProtection protection,Identity identity,String expected){
        Document encrypted=db.getCollection(OCCURRENCES).find(eq("_id",identity.rootExecutionId()+":"+identity.ordinal())).first().get("nativeCiphertext",Document.class);
        Envelope envelope=new Envelope(encrypted.getInteger("formatVersion"),encrypted.getString("keyVersion"),
                encrypted.get("wrappedDataKey",Binary.class).getData(),encrypted.get("nonce",Binary.class).getData(),encrypted.get("ciphertext",Binary.class).getData());
        byte[] plain=protection.open(identity.context(),envelope);
        try{assertEquals(expected,new String(plain,StandardCharsets.US_ASCII));}
        finally{Arrays.fill(plain,(byte)0);}
    }

    /** Isolated fixture JCA wrapping key only. No real provider or live access grants. */
    private static final class FixtureKeys implements ManagedKeyProvider {
        private final SecretKey key;
        private final SecureRandom random = new SecureRandom();
        private int calls;
        FixtureKeys() throws GeneralSecurityException {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            key = generator.generateKey();
        }
        public String currentKeyVersion(Context ctx) { calls++; return "fixture-key-v1"; }
        public byte[] wrapDataKey(Context ctx, String version, byte[] dek, byte[] aad) throws GeneralSecurityException {
            calls++;
            if (!"fixture-key-v1".equals(version)) throw new GeneralSecurityException();
            byte[] nonce = new byte[12]; random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad);
            byte[] wrapped = cipher.doFinal(dek);
            byte[] out = Arrays.copyOf(nonce, nonce.length + wrapped.length);
            System.arraycopy(wrapped, 0, out, nonce.length, wrapped.length);
            return out;
        }
        public byte[] unwrapDataKey(Context ctx, String version, byte[] wrapped, byte[] aad) throws GeneralSecurityException {
            calls++;
            if (!"fixture-key-v1".equals(version)) throw new GeneralSecurityException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, wrapped, 0, 12));
            cipher.updateAAD(aad);
            return cipher.doFinal(wrapped, 12, wrapped.length - 12);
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
        var beta=task("beta",null);
        ((DataTransformTaskParameters)beta.getParameters()).setInputData("hello");
        definition.setTasks(List.of(task("alpha","beta"),beta));
        definition.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());
        definition.setInputs(List.of()); definition.setVariables(Map.of());
        definition.setStatus(WorkflowStatus.PUBLISHED);
        definition.setPublishedVersion(130);
        template.insert(definition);
        var snapshot = new WorkflowVersionSnapshotMapper().toSnapshot(definition,130,
                WorkflowVersionSnapshotType.PUBLISHED,actor.getId().toHexString(),null,null,null);
        snapshot.setId(UUID.randomUUID().toString());
        template.insert(snapshot);
    }

    private static ManualAdmissionStore admissions(MongoClient client,MongoDatabase db,UserAccount actor,String org,byte[] key) {
        return ManualAdmissionStore.openSourceFenced(client, db.getName(), CLOCK, LIMITS, key,
                new VerifiedActor(actor.getId(), org), Duration.ofSeconds(5)).orElseThrow();
    }
    private static Document sourceGuard(ScopedSourceWriteFence.Scope scope) {
        return new Document("_id", scope.guardId()).append("state", "READY").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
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
    private static WorkflowTask task(String id,String next) {
        var task = new WorkflowTask();
        task.setTaskId(id); task.setType(TaskType.DATA_TRANSFORM); task.setNextTaskId(next);
        var params = new DataTransformTaskParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH); params.setExpression("SHA-256"); params.setInputData("abc");
        task.setParameters(params);
        return task;
    }
    /** Test-scope envelope boundary: bounded object, exact fields, strict duplicate/trailing token rejection. */
    private static Optional<Intent> strictIntent(MongoDatabase db,GetResponse message){
        if(message==null||message.getBody()==null||message.getBody().length<1||message.getBody().length>512
                ||message.getProps()==null||!Integer.valueOf(2).equals(message.getProps().getDeliveryMode()))return Optional.empty();
        try{
            var mapper=new com.fasterxml.jackson.databind.ObjectMapper().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            var body=mapper.readTree(message.getBody());
            if(body==null||!body.isObject()||body.size()!=4||!body.path("schemaVersion").isIntegralNumber()
                    ||!body.path("schemaVersion").canConvertToInt()||body.path("schemaVersion").intValue()!=1
                    ||!body.path("executionId").isTextual()||!body.path("wakeGeneration").isIntegralNumber()
                    ||!body.path("wakeGeneration").canConvertToLong()||body.path("wakeGeneration").longValue()!=0)return Optional.empty();
            String run=body.path("executionId").textValue(),id=run+":0";
            if(!run.matches("[A-Za-z0-9_-]{1,128}")||!body.path("intentId").isTextual()
                    ||!id.equals(body.path("intentId").textValue())||!id.equals(message.getProps().getMessageId()))return Optional.empty();
            Document durable=db.withReadPreference(com.mongodb.ReadPreference.primary()).withReadConcern(com.mongodb.ReadConcern.MAJORITY)
                    .getCollection(OUTBOX).find(eq("_id",id)).first();
            if(durable==null||!id.equals(durable.get("_id"))||!Integer.valueOf(1).equals(durable.get("schemaVersion"))
                    ||!run.equals(durable.get("executionId"))||!Long.valueOf(0).equals(durable.get("wakeGeneration"))
                    ||!(durable.get("organizationId") instanceof String org)||!org.matches("[A-Za-z0-9_-]{1,128}")
                    ||!(durable.get("status") instanceof String state)||!List.of("LEASED","SENT").contains(state))return Optional.empty();
            return Optional.of(new Intent(org,run,0));
        }catch(Exception invalidOrUnavailable){return Optional.empty();}
    }
}
