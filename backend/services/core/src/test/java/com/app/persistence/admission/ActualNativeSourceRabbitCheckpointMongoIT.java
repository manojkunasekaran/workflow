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
class ActualNativeSourceRabbitCheckpointMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30, 3, Duration.ofSeconds(30));
    private static final String KNOWN = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test void actualNativeCoreResultFromImmutableMongoGraphThroughRabbitToCiphertextCheckpoint() throws Exception {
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
                try (var connection = factory.newConnection("wap-qa-native-chain"); var channel = connection.createChannel()) {
                    channel.exchangeDeclare("qa.native.chain", "direct", true);
                    channel.queueDeclare("qa.native.chain.queue", true, false, false, null);
                    channel.queueBind("qa.native.chain.queue", "qa.native.chain", "routed");
                    var dispatch = new DispatchOutboxStore(db, CLOCK,
                            new DispatchOutboxStore.Limits(3, Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                    dispatch.createClaimIndexesForFixture();
                    var portAdapter = new RabbitDispatchPublishPort(connection, "qa.native.chain", "routed");
                    var publisher = new DispatchLeasePublisher(dispatch, portAdapter, CLOCK);
                    var workersA = new WorkerLeaseStore(clientA, name, CLOCK, LIMITS, Duration.ofSeconds(30));
                    var workersB = new WorkerLeaseStore(clientB, name, CLOCK, LIMITS, Duration.ofSeconds(30));
                    var checkpointA = new NativeClassifiedResultStore(clientA, name, CLOCK, LIMITS, Duration.ofHours(1));
                    var checkpointB = new NativeClassifiedResultStore(clientB, name, CLOCK, LIMITS, Duration.ofHours(1));
                    var terminal = new FixtureTerminalStore(clientA, name, CLOCK, LIMITS);
                    var keys = new FixtureKeys();
                    var protection = new ClassifiedPayloadProtection(keys, (action, ctx) -> true, 128);
                    Instant expiry = CLOCK.instant().plusSeconds(600);

                    assertEquals(DispatchLeasePublisher.Outcome.SENT,
                            publisher.publish(dispatch.claim(firstIntent, "publisher").orElseThrow(), Duration.ofSeconds(10)));
                    assertEquals(firstIntent, resolveDeliveredIntent(db, channel.basicGet("qa.native.chain.queue", true)));
                    var lease = workersA.claimWithTenantConcurrencySlot(firstIntent, "worker-a").orElseThrow();
                    var source = readSnapshot(runner, graph, db, lease).orElseThrow();
                    Identity identity = identityFrom(source, lease);
                    assertEquals("alpha", identity.taskRef());
                    assertEquals(130, identity.version());
                    assertTrue(checkpointA.prepare(lease, identity));
                    assertFalse(checkpointB.prepare(lease, identity));
                    // Actual immutable mapper output, not arbitrary passed-in result bytes.
                    NativeHashResult result = NativeCoreQaBridge.sealActualMappedTask(protection, identity, source);
                    assertEquals(identity, result.identity());
                    int beforeKeyCalls = keys.calls;
                    assertTrue(checkpointA.stage(lease, identity, result, expiry));
                    assertEquals(beforeKeyCalls, keys.calls);
                    assertFalse(checkpointB.stage(lease, identity, result, expiry));
                    assertFalse(terminal.complete(lease));
                    assertFalse(occurrences.commitResult(lease, new TaskOccurrenceStore.Occurrence(0, "alpha")));
                    assertEquals(1L, root(db, firstIntent).getLong("taskOccurrenceCursor"));
                    assertEquals("RUNNING", root(db, firstIntent).getString("status"));
                    assertEquals(1L, guard(db, orgA).getLong("concurrencyInUse"));
                    assertEquals("HELD", db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", firstIntent.executionId())).first().getString("status"));

                    String firstOccurrence = firstIntent.executionId() + ":0";
                    Document staged = db.getCollection(OCCURRENCES).find(eq("_id", firstOccurrence)).first();
                    assertEquals(NativeClassifiedResultStore.STAGED, staged.getString("state"));
                    assertEquals(identity.snapshotId(), staged.getString("snapshotId"));
                    assertEquals(Date.from(expiry), staged.getDate("nativeCiphertextExpiresAt"));
                    Document encrypted = staged.get("nativeCiphertext", Document.class);
                    assertEquals("CLASSIFIED_WORKFLOW_DATA", encrypted.getString("classification"));
                    assertEquals(80, encrypted.get("ciphertext", Binary.class).getData().length);
                    Envelope stored = new Envelope(encrypted.getInteger("formatVersion"), encrypted.getString("keyVersion"),
                            encrypted.get("wrappedDataKey", Binary.class).getData(), encrypted.get("nonce", Binary.class).getData(),
                            encrypted.get("ciphertext", Binary.class).getData());
                    // Fixture-only recovery check; expected context independently reconstructed from held root/snapshot.
                    Identity reconstructed = identityFrom(readSnapshot(runner, graph, db, lease).orElseThrow(), lease);
                    assertEquals(identity, reconstructed);
                    byte[] plaintext = protection.open(reconstructed.context(), stored);
                    try { assertEquals(KNOWN, new String(plaintext, StandardCharsets.US_ASCII)); }
                    finally { Arrays.fill(plaintext, (byte) 0); }

                    var duplicate = new DispatchPublishPort.Envelope(1, firstIntent.executionId(), 0, firstIntent.executionId() + ":0");
                    assertEquals(DispatchPublishPort.Result.ROUTED, portAdapter.publish(duplicate, Duration.ofSeconds(10)));
                    assertEquals(firstIntent, resolveDeliveredIntent(db, channel.basicGet("qa.native.chain.queue", true)));
                    assertTrue(workersB.claimWithTenantConcurrencySlot(firstIntent, "duplicate-worker").isEmpty());
                    var forged = new WorkerLeaseStore.Lease(new Intent(orgB, firstIntent.executionId(), 0),
                            lease.owner(), lease.fence(), lease.expiresAt());
                    assertTrue(readSnapshot(runner, graph, db, forged).isEmpty());
                    assertFalse(checkpointB.stage(forged, identity, result, expiry));

                    // Genuine routed LEASED delivery before durable publisher confirmation.
                    var early = dispatch.claim(secondIntent, "publisher").orElseThrow();
                    var secondEnvelope = new DispatchPublishPort.Envelope(1, secondIntent.executionId(), 0, secondIntent.executionId() + ":0");
                    assertEquals(DispatchPublishPort.Result.ROUTED, portAdapter.publish(secondEnvelope, Duration.ofSeconds(10)));
                    assertEquals(secondIntent, resolveDeliveredIntent(db, channel.basicGet("qa.native.chain.queue", true)));
                    var unknownLease = workersB.claimWithTenantConcurrencySlot(secondIntent, "worker-b").orElseThrow();
                    assertTrue(dispatch.markSent(early, ConfirmEvidence.POSITIVE_ROUTED));
                    // Use clientA's resolver and callback session only for actual source reading after the durable claim.
                    WorkflowVersion secondSource = readSnapshot(runner, graph, db, unknownLease).orElseThrow();
                    Identity secondIdentity = identityFrom(secondSource, unknownLease);
                    assertTrue(checkpointA.prepare(unknownLease, secondIdentity));
                    assertFalse(checkpointB.stage(unknownLease, secondIdentity, result, expiry)); // cross-root/tenant candidate
                    assertThrows(ProtectionException.class, () -> protection.open(secondIdentity.context(), stored));
                    var secondResult = NativeCoreQaBridge.sealActualMappedTask(protection, secondIdentity, secondSource);
                    assertTrue(checkpointB.markUnknown(unknownLease, secondIdentity));
                    assertFalse(checkpointA.stage(unknownLease, secondIdentity, secondResult, expiry));
                    assertFalse(checkpointB.prepare(unknownLease, secondIdentity));
                    assertFalse(terminal.complete(unknownLease));
                    assertFalse(checkpointA.complete(unknownLease, secondIdentity, secondResult, expiry, graph));
                    assertEquals(Boolean.TRUE, root(db, secondIntent).getBoolean("taskOccurrenceBlocked"));
                    assertEquals(0L, root(db, secondIntent).getLong("taskOccurrenceCursor"));
                    Document unknown = db.getCollection(OCCURRENCES).find(eq("_id", secondIntent.executionId() + ":0")).first();
                    assertEquals("OUTCOME_UNKNOWN", unknown.getString("state"));
                    assertFalse(unknown.containsKey("nativeCiphertext"));
                    assertEquals(1L, guard(db, orgB).getLong("concurrencyInUse"));
                    // Exact candidate and immutable plan are required; a different seal for the same identity is not proof.
                    var differentSeal = NativeCoreQaBridge.sealActualMappedTask(protection, identity, source);
                    assertFalse(checkpointA.complete(lease, identity, differentSeal, expiry, graph));
                    assertFalse(checkpointA.complete(forged, identity, result, expiry, graph));
                    var stale = new WorkerLeaseStore.Lease(lease.intent(), lease.owner(), lease.fence() + 1, lease.expiresAt());
                    assertFalse(checkpointA.complete(stale, identity, result, expiry, graph));
                    var occurrence = db.getCollection(OCCURRENCES);
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.set("fixtureBooleanResult", true));
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.unset("fixtureBooleanResult"));
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.set("nativeCiphertextExpiresAt", Date.from(CLOCK.instant())));
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.set("nativeCiphertextExpiresAt", Date.from(expiry.plusSeconds(1))));
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.set("nativeCiphertextExpiresAt", Date.from(expiry)));
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.set("nativeCiphertext.ciphertext", new Binary(new byte[80])));
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    occurrence.updateOne(eq("_id", firstOccurrence), com.mongodb.client.model.Updates.set("nativeCiphertext", encrypted));
                    Document exactRow = occurrence.find(eq("_id", firstOccurrence)).first();
                    assertEquals(1, occurrence.deleteOne(eq("_id", firstOccurrence)).getDeletedCount());
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    occurrence.insertOne(exactRow);
                    var roots = db.getCollection(ROOTS);
                    Document exactPlan = root(db, firstIntent).get(NativeClassifiedResultStore.PLAN, Document.class);
                    roots.updateOne(eq("_id", firstIntent.executionId()),
                            com.mongodb.client.model.Updates.set(NativeClassifiedResultStore.PLAN + ".taskRef", "foreign-step"));
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    roots.updateOne(eq("_id", firstIntent.executionId()),
                            com.mongodb.client.model.Updates.set(NativeClassifiedResultStore.PLAN, exactPlan));
                    // Real validator failures roll back occurrence/root, slot, guard and audit in full.
                    Document beforeRoot = root(db, firstIntent), beforeGuard = guard(db, orgA);
                    Document beforeOccurrence = occurrence.find(eq("_id", firstOccurrence)).first();
                    Document beforeSlot = db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", firstIntent.executionId())).first();
                    long beforeJournal = db.getCollection(JOURNAL).countDocuments(), beforeDelivery = db.getCollection(DELIVERY).countDocuments();
                    for (String collection : List.of(JOURNAL, DELIVERY)) {
                        db.runCommand(new Document("collMod", collection).append("validator",
                                collection.equals(JOURNAL) ? new Document("action", new Document("$ne", "NATIVE_PROOF_TERMINAL_RELEASE"))
                                        : new Document("status", new Document("$ne", "PENDING"))));
                        try {
                            assertThrows(NativeClassifiedResultStore.StoreUnavailable.class,
                                    () -> checkpointA.complete(lease, identity, result, expiry, graph));
                            assertEquals(beforeRoot, root(db, firstIntent));
                            assertEquals(beforeGuard, guard(db, orgA));
                            assertEquals(beforeOccurrence, occurrence.find(eq("_id", firstOccurrence)).first());
                            assertEquals(beforeSlot, db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", firstIntent.executionId())).first());
                            assertEquals(beforeJournal, db.getCollection(JOURNAL).countDocuments());
                            assertEquals(beforeDelivery, db.getCollection(DELIVERY).countDocuments());
                        } finally { db.runCommand(new Document("collMod", collection).append("validator", new Document())); }
                    }
                    var graphB = MongoDurableGraphResolver.openVerified(clientB, name,
                            new MongoTemplate(clientB, name).getConverter(), Duration.ofSeconds(5)).orElseThrow();
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graphB)); // wrong client resolver
                    var executor = Executors.newFixedThreadPool(2);
                    try {
                        var barrier = new CountDownLatch(2);
                        var one = executor.submit(() -> { barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS)); return checkpointA.complete(lease, identity, result, expiry, graph); });
                        var two = executor.submit(() -> { barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS)); return checkpointB.complete(lease, identity, result, expiry, graphB); });
                        assertNotEquals(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
                    } finally { executor.shutdownNow(); }
                    assertFalse(checkpointA.complete(lease, identity, result, expiry, graph));
                    assertEquals(NativeClassifiedResultStore.TERMINAL, root(db, firstIntent).getString("status"));
                    assertEquals(0L, guard(db, orgA).getLong("concurrencyInUse"));
                    assertEquals("RELEASED", db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", firstIntent.executionId())).first().getString("status"));
                    assertNotNull(occurrence.find(eq("_id", firstOccurrence)).first().getDate("nativeTerminalAt"));
                    assertEquals(1L, db.getCollection(JOURNAL).countDocuments(eq("action", "NATIVE_PROOF_TERMINAL_RELEASE")));
                    assertEquals(1L, guard(db, orgB).getLong("concurrencyInUse"));
                    assertEquals(1L, db.getCollection(JOURNAL).countDocuments(eq("action", "NATIVE_PROOF_CIPHERTEXT_STAGED")));
                    assertEquals(1L, db.getCollection(JOURNAL).countDocuments(eq("action", "NATIVE_PROOF_OUTCOME_UNKNOWN")));
                    assertEquals(0L, db.getCollection(JOURNAL).countDocuments(eq("action", "FIXTURE_TERMINAL_RELEASE")));
                    assertEquals(db.getCollection(JOURNAL).countDocuments(), db.getCollection(DELIVERY).countDocuments());
                    for (String coll : List.of(ROOTS, OCCURRENCES, JOURNAL, DELIVERY, OUTBOX)) {
                        for (Document row : db.getCollection(coll).find()) {
                            assertFalse(row.toJson().contains(KNOWN));
                            assertFalse(row.toJson().contains("draft-not-original"));
                            if (!OCCURRENCES.equals(coll)) assertFalse(row.toJson().contains("nativeCiphertext"));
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
                    assertNull(channel.basicGet("qa.native.chain.queue", true));
                    exerciseAnalytics(clientA,clientB,db,template,actor,admissionsA,orgA,orgB,workflowA);
                    System.out.println("PASS: actual source-fenced admission, missing guard denied, coordinated republish and revoke, held root immutable mapped snapshot, genuine Rabbit SENT and LEASED delivery, actual core native hash, JCA encrypted Mongo checkpoint, duplicate/foreign/unknown denied, exact native QA terminal releases one slot; unknown retains slot; no business terminal or KMS");
                }
            } finally { db.drop(); }
        }
    }

    private static void exerciseAnalytics(MongoClient clientA,MongoClient clientB,MongoDatabase db,MongoTemplate template,
            UserAccount original,ManualAdmissionStore admitA,String orgA,String orgB,String workflowA) {
        var adminA=new UserAccount();adminA.setId(new ObjectId());adminA.setSignInMethod(SignInMethod.OAUTH);template.insert(adminA);
        var adminB=new UserAccount();adminB.setId(new ObjectId());adminB.setSignInMethod(SignInMethod.OAUTH);template.insert(adminB);
        for(var tuple:List.of(Map.entry(adminA,orgA),Map.entry(adminB,orgB))) {
            var member=new OrganizationMembership();member.setId(new ObjectId());member.setUserId(tuple.getKey().getId());
            member.setOrganizationId(tuple.getValue());member.setRole(OrganizationRole.ORGANIZATION_ADMIN);template.insert(member);
            db.getCollection("qa_analytics_grants").insertOne(new Document("_id",tuple.getValue()+":"+tuple.getKey().getId().toHexString()+":ANALYTICS_VIEW")
                    .append("organizationId",tuple.getValue()).append("actorRef",tuple.getKey().getId().toHexString()).append("grant","ANALYTICS_VIEW"));
        }
        db.getCollection("qa_analytics_grants").insertOne(new Document("_id",orgA+":"+adminA.getId().toHexString()+":TIGHTEN")
                .append("organizationId",orgA).append("actorRef",adminA.getId().toHexString()).append("grant","TIGHTEN"));
        String name=db.getName(),actorA=adminA.getId().toHexString(),actorB=adminB.getId().toHexString();
        var readDb=clientB.getDatabase(name);
        var analyticsClock=Clock.fixed(CLOCK.instant().plusSeconds(1),ZoneOffset.UTC);
        var limits=new TenantExecutionAnalytics.Limits(100,1,100); // page 1 forces exact keyset ties on acceptedAt
        var storeA=new TenantExecutionAnalytics(clientB,name,analyticsClock,LIMITS,limits,
                (s,o,a)->analyticsCapability(readDb,s,adminA,orgA,o,a,"ANALYTICS_VIEW"));
        var storeB=new TenantExecutionAnalytics(clientB,name,analyticsClock,LIMITS,limits,
                (s,o,a)->analyticsCapability(readDb,s,adminB,orgB,o,a,"ANALYTICS_VIEW"));
        var qA=new TenantExecutionAnalytics.Query(orgA,actorA,CLOCK.instant(),analyticsClock.instant());
        var qB=new TenantExecutionAnalytics.Query(orgB,actorB,CLOCK.instant(),analyticsClock.instant());
        assertTrue(storeA.read(qA).isEmpty()); // index not implicitly provisioned
        db.getCollection(ADMISSIONS).createIndex(TenantExecutionAnalytics.windowKeys(),new IndexOptions().name(TenantExecutionAnalytics.WINDOW_INDEX));
        var first=storeA.read(qA).orElseThrow();var second=storeB.read(qB).orElseThrow();
        assertEquals(1,first.acceptedProductionRoots());assertEquals(1,first.nativeQaTerminalRoots());
        assertEquals(1,first.occurrenceRecords());assertEquals(1,first.nativeCiphertextOccurrences()); assertEquals(0,first.unknownOccurrences());
        assertEquals(1,second.acceptedProductionRoots());assertEquals(0,second.nativeQaTerminalRoots());
        assertEquals(1,second.runningRoots());assertEquals(1,second.unknownOccurrences());assertEquals(0,second.nativeCiphertextOccurrences());
        assertTrue(storeA.read(qB).isEmpty());
        assertTrue(storeA.read(new TenantExecutionAnalytics.Query(orgA,original.getId().toHexString(),
                CLOCK.instant(),analyticsClock.instant())).isEmpty());
        assertEquals(0,storeA.read(new TenantExecutionAnalytics.Query(orgA,actorA,CLOCK.instant().minusSeconds(1),
                CLOCK.instant())).orElseThrow().acceptedProductionRoots()); // exact exclusive end

        // Third genuine accepted root, same millisecond; uncharged replay, then tighten actual quota.
        var extra=command(original,orgA,workflowA,"analytics-extra");
        assertEquals(Decision.ACCEPTED,admitA.admit(extra).decision());
        assertEquals(Decision.REPLAYED,admitA.admit(extra).decision());
        var caps=new OrganizationQuotaPolicyStore(clientA,name,CLOCK,LIMITS,
                (s,o,a)->analyticsCapability(db,s,adminA,orgA,o,a,"TIGHTEN"));
        long revision=guard(db,orgA).getLong("revision");
        var tightened=caps.tighten(new OrganizationQuotaPolicyStore.Command(orgA,actorA,revision,
                new com.app.common.model.quota.ExecutionQuotaPolicy.Limits(1,1),
                new com.app.common.model.quota.ExecutionQuotaPolicy.Limits(0,0)));
        assertEquals(OrganizationQuotaPolicyStore.Decision.UPDATED,tightened.decision());
        assertEquals(Decision.DAILY_QUOTA,admitA.admit(command(original,orgA,workflowA,"analytics-no-charge")).decision());
        var exact=storeA.read(qA).orElseThrow();
        assertEquals(2,exact.acceptedProductionRoots());assertEquals(1,exact.queuedRoots());assertEquals(1,exact.nativeQaTerminalRoots());
        assertEquals(1,exact.occurrenceRecords());assertEquals(second,storeB.read(qB).orElseThrow());

        // Duplicate projection/fanout is deliberately irrelevant to canonical cohort counts.
        var journal=db.getCollection(JOURNAL);var delivery=db.getCollection(DELIVERY);
        var originalDelivery=delivery.find(eq("partitionScopeId",orgA)).first();assertNotNull(originalDelivery);
        var fanout=new Document(originalDelivery);fanout.put("_id",UUID.randomUUID().toString());fanout.put("sinkId","QA_DUPLICATE_PROJECTION");
        delivery.insertOne(fanout);
        assertEquals(exact,storeA.read(qA).orElseThrow());
        delivery.deleteOne(eq("_id",fanout.get("_id")));
        var beforeLedger=rows(db,ADMISSIONS);var beforeUsage=rows(db,USAGE);long beforeEvents=journal.countDocuments();
        assertEquals(exact,storeA.read(qA).orElseThrow());assertEquals(beforeLedger,rows(db,ADMISSIONS));
        assertEquals(beforeUsage,rows(db,USAGE));assertEquals(beforeEvents,journal.countDocuments());

        var tooSmall=new TenantExecutionAnalytics(clientB,name,analyticsClock,LIMITS,new TenantExecutionAnalytics.Limits(1,1,1),
                (s,o,a)->analyticsCapability(readDb,s,adminA,orgA,o,a,"ANALYTICS_VIEW"));
        assertTrue(tooSmall.read(qA).isEmpty()); // no truncated or partial totals
        var admissions=db.getCollection(ADMISSIONS);var existing=admissions.find(eq("organizationId",orgA)).first();
        admissions.updateOne(eq("_id",existing.get("_id")),com.mongodb.client.model.Updates.set("organizationId",List.of(orgA,orgB)));
        assertTrue(storeA.read(qA).isEmpty()); // array equality is not exact scope
        admissions.updateOne(eq("_id",existing.get("_id")),com.mongodb.client.model.Updates.set("organizationId",orgA));
        var roles=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
        roles.deleteOne(and(eq("organizationId",orgA),eq("userId",adminA.getId())));
        assertTrue(storeA.read(qA).isEmpty());assertTrue(storeB.read(qB).isPresent());
        db.getCollection(ADMISSIONS).dropIndex(TenantExecutionAnalytics.WINDOW_INDEX);
        assertTrue(storeB.read(qB).isEmpty());
        System.out.println("PASS: actual guarded native cohort analytics indexed keyset, exact UTC, QA terminal distinct, unknown occurrence, uncharged replay/cap tightening, duplicate delivery ignored, scope/overflow denied");
    }

    private static boolean analyticsCapability(MongoDatabase db,com.mongodb.client.ClientSession s,UserAccount verified,
                                               String expectedOrg,String org,String actor,String grant) {
        if(!expectedOrg.equals(org)||!verified.getId().toHexString().equals(actor)) return false;
        var account=db.getCollection(CollectionNames.USER_ACCOUNTS).find(s,eq("_id",verified.getId()))
                .projection(new Document("signInMethod",1)).hintString("_id_").first();
        if(account==null||!verified.getId().equals(account.get("_id"))||!"OAUTH".equals(account.get("signInMethod"))) return false;
        Object organizationId=ObjectId.isValid(org)?new ObjectId(org):org;
        if(db.getCollection(CollectionNames.ORGANIZATIONS).find(s,eq("_id",organizationId)).projection(new Document("_id",1)).first()==null)return false;
        var memberships=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).find(s,and(eq("organizationId",org),eq("userId",verified.getId())))
                .projection(new Document("organizationId",1).append("userId",1).append("role",1))
                .hintString(MEMBER_INDEX).limit(2).into(new ArrayList<>());
        if(memberships.size()!=1)return false;
        var member=memberships.getFirst();
        if(!org.equals(member.get("organizationId"))||!verified.getId().equals(member.get("userId"))
                ||!"ORGANIZATION_ADMIN".equals(member.get("role")))return false;
        String id=org+":"+actor+":"+grant;
        var row=db.getCollection("qa_analytics_grants").find(s,eq("_id",id)).projection(new Document("organizationId",1).append("actorRef",1).append("grant",1)).first();
        return row!=null&&id.equals(row.get("_id"))&&org.equals(row.get("organizationId"))&&actor.equals(row.get("actorRef"))&&grant.equals(row.get("grant"));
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

    private static Identity identityFrom(WorkflowVersion source, WorkerLeaseStore.Lease lease) {
        var pin = new DurableLinearGraphValidator.Pin(lease.intent().organizationId(),
                source.getWorkflowDefinitionId(), source.getVersion());
        var checked = DurableLinearGraphValidator.validate(pin, source).orElseThrow();
        assertEquals(1, checked.orderedTaskIds().size()); // single-occurrence staged store
        return new Identity(pin.organizationId(), pin.definitionId(), pin.version(), source.getId(),
                lease.intent().executionId(), checked.orderedTaskIds().getFirst(), 0L,
                lease.intent().wakeGeneration(), lease.fence());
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
        definition.setTasks(List.of(task("alpha",null)));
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
    private static Intent resolveDeliveredIntent(com.mongodb.client.MongoDatabase db, com.rabbitmq.client.GetResponse message) throws Exception {
        assertNotNull(message);
        var body=new com.fasterxml.jackson.databind.ObjectMapper().readTree(message.getBody());
        assertTrue(body.isObject());
        assertEquals(4,body.size());
        assertTrue(body.path("schemaVersion").isIntegralNumber());
        assertEquals(1,body.path("schemaVersion").intValue());
        assertTrue(body.path("executionId").isTextual());
        String executionId=body.path("executionId").textValue();
        assertTrue(executionId.matches("[A-Za-z0-9_-]{1,128}"));
        assertTrue(body.path("wakeGeneration").isIntegralNumber() && body.path("wakeGeneration").canConvertToLong());
        long generation=body.path("wakeGeneration").longValue();
        assertEquals(0L,generation); // this dormant vertical only handles initial generation
        String intentId=executionId+":"+generation;
        assertTrue(body.path("intentId").isTextual());
        assertEquals(intentId,body.path("intentId").textValue());
        assertEquals(intentId,message.getProps().getMessageId());
        assertEquals(2,message.getProps().getDeliveryMode());
        var durable=db.withReadPreference(com.mongodb.ReadPreference.primary())
                .withReadConcern(com.mongodb.ReadConcern.MAJORITY).getCollection(OUTBOX)
                .find(eq("_id",intentId)).first();
        assertNotNull(durable);
        assertEquals(1,durable.getInteger("schemaVersion"));
        assertEquals(executionId,durable.getString("executionId"));
        assertEquals(generation,durable.getLong("wakeGeneration"));
        assertTrue(List.of("LEASED","SENT").contains(durable.getString("status")));
        return new Intent(durable.getString("organizationId"),executionId,generation);
    }
}
