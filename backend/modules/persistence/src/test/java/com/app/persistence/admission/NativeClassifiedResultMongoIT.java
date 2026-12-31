package com.app.persistence.admission;

import com.app.common.util.DataTransformUtils;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.ClassifiedPayloadProtection.*;
import com.app.crypto.payload.NativeHashResult;
import com.app.crypto.payload.ClassifiedPayloadLifecycle;
import com.app.crypto.payload.NativeHashResult.Identity;
import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.Binary;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeClassifiedResultMongoIT {
    private static final String KNOWN = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test void stageCiphertextCursorAndMetadataOnlyAuditAtomicallyWithoutTerminalAuthority() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_native_" + UUID.randomUUID().toString().replace("-", "");
            var db = clientA.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
            var admissions = admissions(clientA, name, clock, limits);
            var workers = new WorkerLeaseStore(clientA, name, clock, limits, Duration.ofSeconds(5));
            var occurrence = new TaskOccurrenceStore(clientA, name, clock, limits, 8);
            var terminal = new FixtureTerminalStore(clientA, name, clock, limits);
            var a = new NativeClassifiedResultStore(clientA, name, clock, limits, Duration.ofHours(1));
            var b = new NativeClassifiedResultStore(clientB, name, clock, limits, Duration.ofHours(1));
            // Test-only local fixture KEK. No real KMS or source-auth authority implied.
            FixtureKeyProvider keys = new FixtureKeyProvider();
            var protection = new ClassifiedPayloadProtection(keys, (action, ctx) -> true, 128);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                occurrence.createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                insertGuard(db, "org-a"); insertGuard(db, "org-b"); insertGuard(db, "org-c");
                var publisher = new DispatchOutboxStore(db, clock,
                        new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));

                Intent first = admitAndDispatch(admissions, publisher, "org-a", "first");
                var lease = workers.claimWithTenantConcurrencySlot(first, "worker-a").orElseThrow();
                Identity id = identity(first);
                NativeHashResult result = candidate(protection, id);
                Instant expiry = clock.instant().plusSeconds(600);
                assertFalse(a.stage(lease, id, result, expiry));
                assertFalse(a.prepare(lease, new Identity("org-b", "definition", 2, "snapshot", first.executionId(), "task", 0, 0, 1)));
                long baseline = db.getCollection(JOURNAL).countDocuments();
                Document original = root(db, first);
                rejectAudit(db, "NATIVE_PROOF_PREPARED");
                assertThrows(NativeClassifiedResultStore.StoreUnavailable.class, () -> a.prepare(lease, id));
                assertEquals(original, root(db, first));
                assertEquals(0L, db.getCollection(OCCURRENCES).countDocuments());
                assertEquals(baseline, db.getCollection(JOURNAL).countDocuments());
                allowAudit(db);
                assertTrue(a.prepare(lease, id));
                assertFalse(b.prepare(lease, id));
                assertFalse(occurrence.commitResult(lease, new TaskOccurrenceStore.Occurrence(0, "task")));
                assertFalse(occurrence.markOutcomeUnknown(lease, new TaskOccurrenceStore.Occurrence(0, "task")));
                assertFalse(terminal.registerPlan(lease, new FixtureTerminalStore.VettedFixturePlan("workflow", "definition", 2, List.of("task"))));
                assertFalse(terminal.complete(lease));
                assertFalse(a.stage(lease, id, candidate(protection, new Identity("org-b", "definition", 2,
                        "snapshot", first.executionId(), "task", 0, 0, 1)), expiry));
                assertFalse(a.stage(lease, id, candidate(protection, new Identity("org-a", "definition", 2,
                        "other-snapshot", first.executionId(), "task", 0, 0, 1)), expiry));
                assertFalse(a.stage(lease, id, result, clock.instant()));
                assertFalse(a.stage(lease, id, result, clock.instant().plus(Duration.ofHours(2))));

                String attemptId = first.executionId() + ":0";
                Document prepared = db.getCollection(OCCURRENCES).find(eq("_id", attemptId)).first();
                assertEquals("PREPARED", prepared.getString("state"));
                assertFalse(prepared.containsKey("nativeCiphertext"));
                db.getCollection(OCCURRENCES).updateOne(eq("_id", attemptId), set("organizationId", List.of("org-a", "org-b")));
                assertFalse(a.stage(lease, id, result, expiry));
                db.getCollection(OCCURRENCES).updateOne(eq("_id", attemptId), set("organizationId", "org-a"));
                clock.advance(Duration.ofSeconds(1));
                var renewed = workers.heartbeat(lease).orElseThrow();
                assertFalse(a.stage(lease, id, result, expiry)); // stale prior exact-expiry token
                Document before = root(db, first);
                long journalBefore = db.getCollection(JOURNAL).countDocuments(), deliveryBefore = db.getCollection(DELIVERY).countDocuments();
                int keyOperations = keys.calls;
                rejectAudit(db, "NATIVE_PROOF_CIPHERTEXT_STAGED");
                assertThrows(NativeClassifiedResultStore.StoreUnavailable.class, () -> a.stage(renewed, id, result, expiry));
                assertEquals(before, root(db, first));
                assertEquals(prepared, db.getCollection(OCCURRENCES).find(eq("_id", attemptId)).first());
                assertEquals(journalBefore, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveryBefore, db.getCollection(DELIVERY).countDocuments());
                allowAudit(db);
                // Actual delivery validation failure must roll back earlier ciphertext and journal.
                db.runCommand(new Document("collMod", DELIVERY).append("validator", new Document("status", new Document("$ne", "PENDING"))));
                assertThrows(NativeClassifiedResultStore.StoreUnavailable.class, () -> a.stage(renewed, id, result, expiry));
                assertEquals(before, root(db, first));
                assertEquals(prepared, db.getCollection(OCCURRENCES).find(eq("_id", attemptId)).first());
                assertEquals(journalBefore, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveryBefore, db.getCollection(DELIVERY).countDocuments());
                db.runCommand(new Document("collMod", DELIVERY).append("validator", new Document()));

                var pool = Executors.newFixedThreadPool(2);
                try {
                    var barrier = new CountDownLatch(2);
                    var one = pool.submit(() -> { barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return a.stage(renewed, id, result, expiry); });
                    var two = pool.submit(() -> { barrier.countDown(); assertTrue(barrier.await(5, TimeUnit.SECONDS));
                        return b.stage(renewed, id, result, expiry); });
                    assertNotEquals(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
                } finally { pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
                assertEquals(keyOperations, keys.calls); // no crypto/key call in transaction/retry
                assertFalse(a.stage(renewed, id, result, expiry));
                assertFalse(a.prepare(renewed, id));
                assertFalse(b.markUnknown(renewed, id));
                assertFalse(occurrence.prepare(renewed, new TaskOccurrenceStore.Occurrence(1, "task")));
                assertFalse(terminal.complete(renewed));
                Document staged = db.getCollection(OCCURRENCES).find(eq("_id", attemptId)).first();
                assertEquals(NativeClassifiedResultStore.STAGED, staged.getString("state"));
                assertEquals(1L, root(db, first).getLong("taskOccurrenceCursor"));
                assertEquals("RUNNING", root(db, first).getString("status"));
                assertEquals("HELD", db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", first.executionId())).first().getString("status"));
                assertEquals(Date.from(expiry), staged.getDate("nativeCiphertextExpiresAt"));
                assertEquals(journalBefore + 1, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveryBefore + 1, db.getCollection(DELIVERY).countDocuments());
                Document encrypted = staged.get("nativeCiphertext", Document.class);
                assertEquals("CLASSIFIED_WORKFLOW_DATA", encrypted.getString("classification"));
                assertEquals("WORKFLOW_RECOVERY", encrypted.getString("purpose"));
                assertEquals(80, encrypted.get("ciphertext", Binary.class).getData().length);
                Envelope stored = new Envelope(encrypted.getInteger("formatVersion"), encrypted.getString("keyVersion"),
                        encrypted.get("wrappedDataKey", Binary.class).getData(), encrypted.get("nonce", Binary.class).getData(),
                        encrypted.get("ciphertext", Binary.class).getData());
                byte[] actual = protection.open(id.context(), stored);
                try { assertEquals(KNOWN, new String(actual, StandardCharsets.US_ASCII)); }
                finally { Arrays.fill(actual, (byte) 0); }
                for (String coll : List.of(ROOTS, OCCURRENCES, JOURNAL, DELIVERY)) {
                    for (Document row : db.getCollection(coll).find()) {
                        assertFalse(row.toJson().contains(KNOWN));
                        if (!OCCURRENCES.equals(coll)) assertFalse(row.toJson().contains("nativeCiphertext"));
                    }
                }
                Document event = db.getCollection(JOURNAL).find(eq("action", "NATIVE_PROOF_CIPHERTEXT_STAGED")).first();
                assertNotNull(event);
                assertFalse(event.containsKey("keyVersion"));
                assertFalse(event.containsKey("ciphertext"));

                Intent second = admitAndDispatch(admissions, publisher, "org-b", "second");
                var unknownLease = workers.claimWithTenantConcurrencySlot(second, "worker-b").orElseThrow();
                Identity unknown = identity(second);
                assertTrue(a.prepare(unknownLease, unknown));
                assertTrue(b.markUnknown(unknownLease, unknown));
                assertFalse(a.stage(unknownLease, unknown, candidate(protection, unknown), expiry));
                assertFalse(a.prepare(unknownLease, unknown));
                assertFalse(b.markUnknown(unknownLease, unknown));
                assertEquals(Boolean.TRUE, root(db, second).getBoolean("taskOccurrenceBlocked"));
                assertEquals(0L, root(db, second).getLong("taskOccurrenceCursor"));
                assertFalse(db.getCollection(OCCURRENCES).find(eq("_id", second.executionId()+":0")).first().containsKey("nativeCiphertext"));
                Intent third = admitAndDispatch(admissions, publisher, "org-c", "third");
                var expiring = workers.claimWithTenantConcurrencySlot(third, "worker-c").orElseThrow();
                Identity thirdId = identity(third);
                assertTrue(a.prepare(expiring, thirdId));
                clock.advance(Duration.ofSeconds(6));
                assertFalse(a.stage(expiring, thirdId, candidate(protection, thirdId), expiry));
                assertFalse(a.markUnknown(expiring, thirdId));
                assertFalse(a.prepare(expiring, thirdId));
                assertEquals("PREPARED", db.getCollection(OCCURRENCES).find(eq("_id", third.executionId()+":0")).first().getString("state"));
                assertEquals("HELD", db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", third.executionId())).first().getString("status"));
                assertEquals(1L, db.getCollection(JOURNAL).countDocuments(eq("action", "NATIVE_PROOF_CIPHERTEXT_STAGED")));
                assertEquals(1L, db.getCollection(JOURNAL).countDocuments(eq("action", "NATIVE_PROOF_OUTCOME_UNKNOWN")));
                assertEquals(3L, db.getCollection(ADMISSIONS).countDocuments());
                for (Document bucket : db.getCollection(USAGE).find()) assertEquals(1L, bucket.getLong("count"));
                System.out.println("PASS: actual native utility + JCA ciphertext persisted with fenced cursor and metadata-only audit; rollback, replay, foreign/stale/unknown denied; no business terminal or real KMS");
            } finally { db.drop(); }
        }
    }

    @Test void auditedClassifiedOpenRequiresCurrentExactAuthorityAndDurableEvidence() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri); var reader = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_native_access_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name); var readDb = reader.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
            var admissions = admissions(client, name, clock, limits);
            var workers = new WorkerLeaseStore(client, name, clock, limits, Duration.ofSeconds(5));
            var a = new NativeClassifiedResultStore(client, name, clock, limits, Duration.ofHours(1));
            FixtureKeyProvider keys = new FixtureKeyProvider();
            var protection = new ClassifiedPayloadProtection(keys, (action, ctx) -> action == Action.SEAL, 128);
            byte[] stableKey = new byte[32]; Arrays.fill(stableKey, (byte) 91);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                new TaskOccurrenceStore(client, name, clock, limits, 8).createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                insertGuard(db, "org-a");
                var publisher = new DispatchOutboxStore(db, clock,
                        new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                Intent first = admitAndDispatch(admissions, publisher, "org-a", "read");
                var lease = workers.claimWithTenantConcurrencySlot(first, "worker-a").orElseThrow();
                var id = identity(first); var expiry = clock.instant().plusSeconds(600);
                assertTrue(a.prepare(lease, id)); assertTrue(a.stage(lease, id, candidate(protection, id), expiry));
                String attempt = first.executionId() + ":0";
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"), combine(set("classifiedAccessRevision", 1L),
                        set("classifiedAccessSequence", 0L)));
                db.getCollection(OCCURRENCES).updateOne(eq("_id", attempt), combine(set("nativePayloadRevision", 1L),
                        set("nativeAccessSequence", 0L), set("nativeLegalHold", false)));
                db.createCollection("qa_native_view_grants");
                db.getCollection("qa_native_view_grants").insertOne(new Document("_id", "recovery-service")
                        .append("org", "org-a").append("resource", id.context().resourceId())
                        .append("authorityRevision", 1L).append("keyRevision", 1L)
                        .append("keyState", "CURRENT").append("revoked", false));
                NativeClassifiedAccessStore.Authorization auth = (session, actor, requested, key) -> {
                    Document grant = readDb.getCollection("qa_native_view_grants").find(session, eq("_id", actor)).first();
                    if (grant == null || !requested.organizationId().equals(grant.get("org"))
                            || !requested.context().resourceId().equals(grant.get("resource"))
                            || !"fixture-key-v1".equals(key)) return null;
                    return new NativeClassifiedAccessStore.Authority(
                            new ClassifiedPayloadLifecycle.Grant(actor, requested.context(),
                                    ClassifiedPayloadLifecycle.Operation.OPEN, expiry, grant.getLong("authorityRevision"),
                                    grant.getBoolean("revoked")),
                            new ClassifiedPayloadLifecycle.KeyMetadata(requested.organizationId(), Purpose.WORKFLOW_RECOVERY,
                                    key, ClassifiedPayloadLifecycle.KeyState.valueOf(grant.getString("keyState")), grant.getLong("keyRevision")));
                };
                var access = new NativeClassifiedAccessStore(reader, name, clock, limits, stableKey,
                        new ClassifiedPayloadLifecycle.RetentionLimits(Duration.ofHours(1), Duration.ofMinutes(5)), auth, keys);
                long events = db.getCollection(JOURNAL).countDocuments(), deliveries = db.getCollection(DELIVERY).countDocuments();
                int calls = keys.calls;
                assertTrue(access.open("foreign", id, UUID.randomUUID()).isEmpty());
                assertTrue(access.open("recovery-service", new Identity("org-b", "definition", 2, "snapshot",
                        first.executionId(), "task", 0, 0, 1), UUID.randomUUID()).isEmpty());
                for (String coll : List.of(JOURNAL, DELIVERY)) {
                    db.runCommand(new Document("collMod", coll).append("validator", new Document("blocked", true)));
                    assertTrue(access.open("recovery-service", id, UUID.randomUUID()).isEmpty());
                    assertEquals(calls, keys.calls);
                    assertEquals(events, db.getCollection(JOURNAL).countDocuments());
                    assertEquals(deliveries, db.getCollection(DELIVERY).countDocuments());
                    assertEquals(0L, db.getCollection(GUARDS).find(eq("_id", "org-a")).first().getLong("classifiedAccessSequence"));
                    assertEquals(0L, db.getCollection(OCCURRENCES).find(eq("_id", attempt)).first().getLong("nativeAccessSequence"));
                    db.runCommand(new Document("collMod", coll).append("validator", new Document()));
                }
                UUID operation = UUID.randomUUID();
                byte[] result = access.open("recovery-service", id, operation).orElseThrow();
                try { assertEquals(KNOWN, new String(result, StandardCharsets.US_ASCII)); }
                finally { Arrays.fill(result, (byte) 0); }
                assertEquals(calls + 1, keys.calls);
                assertTrue(access.open("recovery-service", id, operation).isEmpty());
                assertEquals(calls + 1, keys.calls);
                var audit = db.getCollection(JOURNAL).find(eq("action", "CLASSIFIED_PAYLOAD_ACCESS_AUTHORIZED")).first();
                assertNotNull(audit); assertEquals("ACCEPTED", audit.getString("outcome"));
                assertFalse(audit.toJson().contains(KNOWN)); assertFalse(audit.toJson().contains("ciphertext"));
                assertFalse(audit.toJson().contains("fixture-key-v1")); assertFalse(audit.toJson().contains(operation.toString()));
                assertNotNull(db.getCollection(DELIVERY).find(eq("_id", audit.get("_id"))).first());
                // Even an authenticated envelope made by general crypto is not sufficient native evidence.
                Document original = db.getCollection(OCCURRENCES).find(eq("_id", attempt)).first().get("nativeCiphertext", Document.class);
                byte[] arbitrary = new byte[64]; Arrays.fill(arbitrary, (byte) 'X');
                Envelope wrong = protection.seal(id.context(), arbitrary);
                Arrays.fill(arbitrary, (byte) 0);
                Document invalid = new Document(original).append("wrappedDataKey", new Binary(wrong.wrappedDataKey()))
                        .append("nonce", new Binary(wrong.nonce())).append("ciphertext", new Binary(wrong.ciphertext()));
                // Synthetic replacement mimics an inconsistent producer; access must deny
                // authenticated plaintext not in the native lowercase SHA-256 hex format.
                db.getCollection(OCCURRENCES).updateOne(eq("_id", attempt), combine(set("nativeCiphertext", invalid),
                        inc("nativePayloadRevision", 1L)));
                assertTrue(access.open("recovery-service", id, UUID.randomUUID()).isEmpty());
                assertEquals(calls + 4, keys.calls);
                db.getCollection(OCCURRENCES).updateOne(eq("_id", attempt), combine(set("nativeCiphertext", original),
                        inc("nativePayloadRevision", 1L)));
                // Actual coordinated authority changes; key and actor grant are distinct fields.
                var writer = new AdmissionTransactionRunner(client, clock, limits);
                var revoke = writer.run((session, now) -> {
                    db.getCollection("qa_native_view_grants").updateOne(session, eq("_id", "recovery-service"),
                            combine(set("revoked", true), set("authorityRevision", 2L)));
                    db.getCollection(GUARDS).updateOne(session, eq("_id", "org-a"), set("classifiedAccessRevision", 2L));
                    return true;
                });
                assertInstanceOf(AdmissionTransactionRunner.Committed.class, revoke);
                assertTrue(access.open("recovery-service", id, UUID.randomUUID()).isEmpty());
                var keyRevoke = writer.run((session, now) -> {
                    db.getCollection("qa_native_view_grants").updateOne(session, eq("_id", "recovery-service"),
                            combine(set("revoked", false), set("authorityRevision", 3L), set("keyRevision", 2L), set("keyState", "REVOKED")));
                    db.getCollection(GUARDS).updateOne(session, eq("_id", "org-a"), set("classifiedAccessRevision", 3L));
                    return true;
                });
                assertInstanceOf(AdmissionTransactionRunner.Committed.class, keyRevoke);
                assertTrue(access.open("recovery-service", id, UUID.randomUUID()).isEmpty());
                // Restore key eligibility only in synthetic fixture, then expire data.
                var restore = writer.run((session, now) -> {
                    db.getCollection("qa_native_view_grants").updateOne(session, eq("_id", "recovery-service"),
                            combine(set("authorityRevision", 4L), set("keyRevision", 3L), set("keyState", "DECRYPT_ONLY")));
                    db.getCollection(GUARDS).updateOne(session, eq("_id", "org-a"), set("classifiedAccessRevision", 4L));
                    return true;
                });
                assertInstanceOf(AdmissionTransactionRunner.Committed.class, restore);
                clock.advance(Duration.ofSeconds(600));
                assertTrue(access.open("recovery-service", id, UUID.randomUUID()).isEmpty());
                assertEquals(calls + 4, keys.calls);
                assertEquals(events + 2, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveries + 2, db.getCollection(DELIVERY).countDocuments());
                System.out.println("PASS: actual classified access authorization, JCA after commit, duplicate and foreign/revoked/key-revoked/expired denial, audit rollback without key call");
            } finally { db.drop(); }
        }
    }

    @Test void exactRetentionPurgeIsAtomicHeldAndReplaySafe() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri); var reader = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_native_purge_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name); var readDb = reader.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
            var admissions = admissions(client, name, clock, limits);
            var workers = new WorkerLeaseStore(client, name, clock, limits, Duration.ofSeconds(5));
            var stagedStore = new NativeClassifiedResultStore(client, name, clock, limits, Duration.ofHours(1));
            FixtureKeyProvider keys = new FixtureKeyProvider();
            var protection = new ClassifiedPayloadProtection(keys, (action, ctx) -> action == Action.SEAL, 128);
            byte[] stableKey = new byte[32]; Arrays.fill(stableKey, (byte) 96);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                new TaskOccurrenceStore(client, name, clock, limits, 8).createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                insertGuard(db, "org-a");
                var publisher = new DispatchOutboxStore(db, clock,
                        new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                Intent first = admitAndDispatch(admissions, publisher, "org-a", "purge");
                var lease = workers.claimWithTenantConcurrencySlot(first, "worker-a").orElseThrow();
                var id = identity(first); var expiry = clock.instant().plusSeconds(600);
                assertTrue(stagedStore.prepare(lease, id));
                assertTrue(stagedStore.stage(lease, id, candidate(protection, id), expiry));
                String attempt = first.executionId() + ":0";
                var guards = db.getCollection(GUARDS); var occurrences = db.getCollection(OCCURRENCES);
                guards.updateOne(eq("_id", "org-a"), combine(set("classifiedAccessRevision", 1L), set("classifiedAccessSequence", 0L)));
                occurrences.updateOne(eq("_id", attempt), combine(set("nativePayloadRevision", 1L),
                        set("nativeAccessSequence", 0L), set("nativeLegalHold", false)));
                db.createCollection("qa_native_purge_grants");
                var grants = db.getCollection("qa_native_purge_grants");
                grants.insertOne(new Document("_id", "retention-service").append("org", "org-a")
                        .append("resource", id.context().resourceId()).append("revision", 1L).append("revoked", false));
                NativeClassifiedPurgeStore.Authorization authorization = (session, actor, requested) -> {
                    Document grant = readDb.getCollection("qa_native_purge_grants").find(session, eq("_id", actor)).first();
                    if (grant == null || !requested.organizationId().equals(grant.get("org"))
                            || !requested.context().resourceId().equals(grant.get("resource"))) return null;
                    return new ClassifiedPayloadLifecycle.Grant(actor, requested.context(),
                            ClassifiedPayloadLifecycle.Operation.PURGE, expiry.plusSeconds(600),
                            grant.getLong("revision"), grant.getBoolean("revoked"));
                };
                var retention = new ClassifiedPayloadLifecycle.RetentionLimits(Duration.ofHours(1), Duration.ofMinutes(5));
                var purge = new NativeClassifiedPurgeStore(reader, name, clock, limits, stableKey, retention, authorization);
                var originalRoot = root(db, first);
                var slot = db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", first.executionId())).first();
                long events = db.getCollection(JOURNAL).countDocuments(), deliveries = db.getCollection(DELIVERY).countDocuments();
                int calls = keys.calls;
                var operation = UUID.randomUUID();
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("retention-service", id, operation));
                clock.advance(Duration.ofSeconds(599));
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("retention-service", id, operation));
                clock.advance(Duration.ofSeconds(1)); // exact exclusive expiry boundary
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("foreign", id, operation));
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("retention-service",
                        new Identity("org-b", "definition", 2, "snapshot", first.executionId(), "task", 0, 0, 1), operation));
                grants.updateOne(eq("_id", "retention-service"), set("revoked", true));
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("retention-service", id, operation));
                grants.updateOne(eq("_id", "retention-service"), set("revoked", false));
                occurrences.updateOne(eq("_id", attempt), set("nativeLegalHold", true));
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("retention-service", id, operation));
                occurrences.updateOne(eq("_id", attempt), set("nativeLegalHold", false));
                Document before = occurrences.find(eq("_id", attempt)).first();
                for (String coll : List.of(JOURNAL, DELIVERY)) {
                    db.runCommand(new Document("collMod", coll).append("validator", new Document("blocked", true)));
                    assertEquals(NativeClassifiedPurgeStore.Result.UNAVAILABLE, purge.purge("retention-service", id, operation));
                    assertEquals(before, occurrences.find(eq("_id", attempt)).first());
                    assertEquals(0L, guards.find(eq("_id", "org-a")).first().getLong("classifiedAccessSequence"));
                    assertEquals(events, db.getCollection(JOURNAL).countDocuments());
                    assertEquals(deliveries, db.getCollection(DELIVERY).countDocuments());
                    db.runCommand(new Document("collMod", coll).append("validator", new Document()));
                }
                // Actual stale snapshot: hold is placed after purge authorization, before writes.
                // Writer updates authority and occurrence revision atomically, forcing retry/deny.
                var entered = new CountDownLatch(1); var changed = new CountDownLatch(1);
                var once = new java.util.concurrent.atomic.AtomicBoolean(true);
                var paused = new NativeClassifiedPurgeStore(reader, name, clock, limits, stableKey, retention,
                        (session, actor, requested) -> {
                            var grant = authorization.resolve(session, actor, requested);
                            if (once.getAndSet(false)) {
                                entered.countDown();
                                try { if (!changed.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("QA timeout"); }
                                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("QA interrupted"); }
                            }
                            return grant;
                        });
                var writer = new AdmissionTransactionRunner(client, clock, limits);
                try (var pool = Executors.newSingleThreadExecutor()) {
                    var pending = pool.submit(() -> paused.purge("retention-service", id, operation));
                    assertTrue(entered.await(10, TimeUnit.SECONDS));
                    try {
                        var result = writer.run((session, now) -> {
                            guards.updateOne(session, eq("_id", "org-a"), set("classifiedAccessRevision", 2L));
                            grants.updateOne(session, eq("_id", "retention-service"), set("revision", 2L));
                            occurrences.updateOne(session, eq("_id", attempt), combine(set("nativeLegalHold", true), inc("nativePayloadRevision", 1L)));
                            return true;
                        });
                        assertInstanceOf(AdmissionTransactionRunner.Committed.class, result);
                    } finally { changed.countDown(); }
                    assertEquals(NativeClassifiedPurgeStore.Result.DENIED, pending.get(20, TimeUnit.SECONDS));
                }
                assertTrue(occurrences.find(eq("_id", attempt)).first().containsKey("nativeCiphertext"));
                assertEquals(events, db.getCollection(JOURNAL).countDocuments());
                var unhold = writer.run((session, now) -> {
                    guards.updateOne(session, eq("_id", "org-a"), set("classifiedAccessRevision", 3L));
                    grants.updateOne(session, eq("_id", "retention-service"), set("revision", 3L));
                    occurrences.updateOne(session, eq("_id", attempt), combine(set("nativeLegalHold", false), inc("nativePayloadRevision", 1L)));
                    return true;
                });
                assertInstanceOf(AdmissionTransactionRunner.Committed.class, unhold);
                assertEquals(NativeClassifiedPurgeStore.Result.PURGED, purge.purge("retention-service", id, operation));
                var tombstone = occurrences.find(eq("_id", attempt)).first();
                assertEquals(NativeClassifiedPurgeStore.PURGED_STATE, tombstone.getString("state"));
                assertFalse(tombstone.containsKey("nativeCiphertext"));
                assertEquals(Date.from(expiry), tombstone.getDate("nativeCiphertextExpiresAt"));
                assertEquals(Date.from(expiry), tombstone.getDate("nativePurgedAt"));
                assertEquals(4L, tombstone.getLong("nativePayloadRevision"));
                assertEquals(originalRoot, root(db, first));
                assertEquals(slot, db.getCollection(CONCURRENCY_SLOTS).find(eq("_id", first.executionId())).first());
                assertEquals(NativeClassifiedPurgeStore.Result.REPLAYED, purge.purge("retention-service", id, operation));
                assertEquals(NativeClassifiedPurgeStore.Result.DENIED, purge.purge("retention-service", id, UUID.randomUUID()));
                assertEquals(events + 1, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveries + 1, db.getCollection(DELIVERY).countDocuments());
                var audit = db.getCollection(JOURNAL).find(eq("action", "CLASSIFIED_PAYLOAD_PURGED")).first();
                assertNotNull(audit); assertFalse(audit.toJson().contains(KNOWN));
                assertFalse(audit.toJson().contains("fixture-key-v1")); assertFalse(audit.toJson().contains(operation.toString()));
                assertEquals(calls, keys.calls); // purge has no provider dependency
                System.out.println("PASS: actual classified retention purge at exclusive expiry, coordinated legal hold race, journal/delivery rollback, scoped replay, no key calls or root/slot removal");
            } finally { db.drop(); }
        }
    }

    @Test void boundedReconciliationQueueIsTenantScopedAuditedAndNeverReleasesHeldSlots() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri); var reader = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_reconciliation_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name); var readDb = reader.getDatabase(name);
            var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
            var limits = new AdmissionTransactionRunner.Limits(10, 3, Duration.ofSeconds(20));
            var admissions = admissions(client, name, clock, limits);
            var workers = new WorkerLeaseStore(client, name, clock, limits, Duration.ofSeconds(5));
            var stage = new NativeClassifiedResultStore(client, name, clock, limits, Duration.ofHours(1));
            var keys = new FixtureKeyProvider();
            var protection = new ClassifiedPayloadProtection(keys, (action, ctx) -> action == Action.SEAL, 128);
            byte[] stableKey = new byte[32]; Arrays.fill(stableKey, (byte) 93);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                new TaskOccurrenceStore(client, name, clock, limits, 8).createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                insertGuard(db, "org-a"); insertGuard(db, "org-b");
                db.getCollection(GUARDS).updateOne(eq("_id", "org-a"), combine(set("concurrencyCap", 6L),
                        set("classifiedAccessRevision", 1L), set("classifiedAccessSequence", 0L), set("reconciliationReadSequence", 0L)));
                var publisher = new DispatchOutboxStore(db, clock,
                        new Limits(3, Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(4)));
                var expiry = clock.instant().plusSeconds(600);
                var expected = new java.util.HashMap<String, NativeReconciliationQueue.Reason>();
                Identity purgeId = null;
                for (var reason : NativeReconciliationQueue.Reason.values()) {
                    var root = admitAndDispatch(admissions, publisher, "org-a", reason.name());
                    var lease = workers.claimWithTenantConcurrencySlot(root, "worker-a").orElseThrow();
                    Identity id = identity(root); assertTrue(stage.prepare(lease, id));
                    switch (reason) {
                        case UNKNOWN_HELD -> assertTrue(stage.markUnknown(lease, id));
                        case PREPARED_LEASE_EXPIRED -> { }
                        case STAGED_RETENTION_EXPIRED -> assertTrue(stage.stage(lease, id, candidate(protection, id), expiry));
                        case PURGED_HELD -> {
                            assertTrue(stage.stage(lease, id, candidate(protection, id), expiry));
                            purgeId = id;
                            db.getCollection(OCCURRENCES).updateOne(eq("_id", root.executionId() + ":0"),
                                    combine(set("nativePayloadRevision", 1L), set("nativeAccessSequence", 0L), set("nativeLegalHold", false)));
                        }
                    }
                    expected.put(root.executionId(), reason);
                }
                var foreign = admitAndDispatch(admissions, publisher, "org-b", "foreign");
                var foreignLease = workers.claimWithTenantConcurrencySlot(foreign, "worker-b").orElseThrow();
                assertTrue(stage.prepare(foreignLease, identity(foreign)));
                assertTrue(stage.markUnknown(foreignLease, identity(foreign)));
                clock.advance(Duration.ofSeconds(600));
                var purge = new NativeClassifiedPurgeStore(client, name, clock, limits, stableKey,
                        new ClassifiedPayloadLifecycle.RetentionLimits(Duration.ofHours(1), Duration.ofMinutes(5)),
                        (session, actor, id) -> new ClassifiedPayloadLifecycle.Grant(actor, id.context(),
                                ClassifiedPayloadLifecycle.Operation.PURGE, expiry.plusSeconds(600), 1L, false));
                assertNotNull(purgeId);
                assertEquals(NativeClassifiedPurgeStore.Result.PURGED, purge.purge("fixture-retention", purgeId, UUID.randomUUID()));
                // A live prepared lease is not an expired or guessed outcome; scan must skip it.
                var healthy = admitAndDispatch(admissions, publisher, "org-a", "healthy");
                var healthyLease = workers.claimWithTenantConcurrencySlot(healthy, "worker-a").orElseThrow();
                assertTrue(stage.prepare(healthyLease, identity(healthy)));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admissions.admit(
                        new ManualAdmissionStore.Command("org-a", "actor", "workflow", null, "queued")).decision());

                var template = new org.springframework.data.mongodb.core.MongoTemplate(client, name);
                var operator = new com.app.common.entity.UserAccount();
                operator.setId(new org.bson.types.ObjectId());
                operator.setSignInMethod(com.app.common.auth.SignInMethod.OAUTH);
                operator.setProviderUserId("synthetic-" + UUID.randomUUID()); operator.setPlatformAdmin(false);
                template.insert(operator);
                var membership = new com.app.common.entity.OrganizationMembership();
                membership.setId(new org.bson.types.ObjectId()); membership.setUserId(operator.getId());
                membership.setOrganizationId("org-a"); membership.setRole(com.app.common.auth.OrganizationRole.ORGANIZATION_ADMIN);
                template.insert(membership);
                db.getCollection(com.app.common.constant.CollectionNames.ORGANIZATION_MEMBERSHIPS)
                        .createIndex(MongoManualAdmissionAuthorization.memberKeys(), new com.mongodb.client.model.IndexOptions()
                                .unique(true).name(MongoManualAdmissionAuthorization.MEMBER_INDEX));
                String actor = operator.getId().toHexString();
                db.createCollection("qa_reconciliation_grants");
                db.getCollection("qa_reconciliation_grants").insertOne(new Document("_id", actor).append("organizationId", "org-a")
                        .append("permission", "RECONCILIATION_VIEW"));
                NativeReconciliationQueue.Authorization auth = (session, requestedActor, requestedOrg) -> {
                    if (!actor.equals(requestedActor) || !"org-a".equals(requestedOrg)) return false;
                    var account = readDb.getCollection(com.app.common.constant.CollectionNames.USER_ACCOUNTS)
                            .find(session, eq("_id", operator.getId())).first();
                    var member = readDb.getCollection(com.app.common.constant.CollectionNames.ORGANIZATION_MEMBERSHIPS)
                            .find(session, com.mongodb.client.model.Filters.and(eq("userId", operator.getId()), eq("organizationId", requestedOrg)))
                            .hintString(MongoManualAdmissionAuthorization.MEMBER_INDEX).limit(2).into(new java.util.ArrayList<>());
                    var grant = readDb.getCollection("qa_reconciliation_grants").find(session, eq("_id", actor)).first();
                    return account != null && operator.getId().equals(account.get("_id")) && "OAUTH".equals(account.get("signInMethod"))
                            && member.size() == 1 && operator.getId().equals(member.getFirst().get("userId"))
                            && requestedOrg.equals(member.getFirst().get("organizationId"))
                            && "ORGANIZATION_ADMIN".equals(member.getFirst().get("role"))
                            && grant != null && requestedOrg.equals(grant.get("organizationId"))
                            && "RECONCILIATION_VIEW".equals(grant.get("permission"));
                };
                var queue = new NativeReconciliationQueue(reader, name, clock, limits, stableKey, auth);
                assertEquals(NativeReconciliationQueue.Decision.UNAVAILABLE, queue.read(actor, "org-a", null, 1, UUID.randomUUID()).decision());
                db.getCollection(ROOTS).createIndex(NativeReconciliationQueue.indexKeys(),
                        new com.mongodb.client.model.IndexOptions().name(NativeReconciliationQueue.INDEX));
                assertEquals(NativeReconciliationQueue.Decision.DENIED, queue.read(actor, "org-b", null, 1, UUID.randomUUID()).decision());
                assertEquals(NativeReconciliationQueue.Decision.DENIED, queue.read("forged", "org-a", null, 1, UUID.randomUUID()).decision());
                long events = db.getCollection(JOURNAL).countDocuments(), deliveries = db.getCollection(DELIVERY).countDocuments();
                var rootsBefore = db.getCollection(ROOTS).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>());
                var slotsBefore = db.getCollection(CONCURRENCY_SLOTS).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>());
                var rowsBefore = db.getCollection(OCCURRENCES).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>());
                var found = new java.util.HashMap<String, NativeReconciliationQueue.Reason>();
                String cursor = null; int pages = 0;
                do {
                    var operation = UUID.randomUUID();
                    var page = queue.read(actor, "org-a", cursor, 1, operation);
                    assertEquals(NativeReconciliationQueue.Decision.AVAILABLE, page.decision());
                    assertTrue(page.items().size() <= 1);
                    for (var item : page.items()) {
                        assertNull(found.put(item.rootId(), item.reason()));
                        assertEquals(2, item.version()); assertEquals("definition", item.definitionId());
                        assertNotEquals(foreign.executionId(), item.rootId());
                        assertFalse(item.toString().contains(KNOWN)); assertFalse(item.toString().contains("fixture-key-v1"));
                    }
                    assertEquals(NativeReconciliationQueue.Decision.UNAVAILABLE, queue.read(actor, "org-a", cursor, 1, operation).decision());
                    cursor = page.nextAfter();
                    assertTrue(++pages <= 6);
                } while (cursor != null);
                assertEquals(5, pages); assertEquals(expected, found);
                assertEquals(events + pages, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveries + pages, db.getCollection(DELIVERY).countDocuments());
                rejectAudit(db, "RECONCILIATION_ACCESS_AUTHORIZED");
                var failed = queue.read(actor, "org-a", null, 1, UUID.randomUUID());
                assertEquals(NativeReconciliationQueue.Decision.UNAVAILABLE, failed.decision()); assertTrue(failed.items().isEmpty());
                allowAudit(db);
                assertEquals((long) pages, db.getCollection(GUARDS).find(eq("_id", "org-a")).first().getLong("reconciliationReadSequence"));
                db.getCollection("qa_reconciliation_grants").deleteOne(eq("_id", actor));
                var denied = queue.read(actor, "org-a", null, 1, UUID.randomUUID());
                assertEquals(NativeReconciliationQueue.Decision.DENIED, denied.decision()); assertTrue(denied.items().isEmpty());
                assertEquals(rootsBefore, db.getCollection(ROOTS).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>()));
                assertEquals(slotsBefore, db.getCollection(CONCURRENCY_SLOTS).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>()));
                assertEquals(rowsBefore, db.getCollection(OCCURRENCES).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>()));
                assertEquals(events + pages, db.getCollection(JOURNAL).countDocuments());
                for (Document event : db.getCollection(JOURNAL).find(eq("action", "RECONCILIATION_ACCESS_AUTHORIZED"))) {
                    assertEquals("org-a", event.get("organizationId")); assertEquals("ACCEPTED", event.get("outcome"));
                    assertFalse(event.containsKey("metadata")); assertFalse(event.toJson().contains(KNOWN));
                }
                System.out.println("PASS: actual tenant held reconciliation keyset with four specific states, mapped scoped operator, denied foreign/revoked/missing index, no execution mutation");
            } finally { db.drop(); }
        }
    }

    private static Identity identity(Intent intent) {
        return new Identity(intent.organizationId(), "definition", 2, "snapshot", intent.executionId(), "task", 0, 0, 1);
    }
    private static NativeHashResult candidate(ClassifiedPayloadProtection protection, Identity identity) {
        byte[] result = ((String) DataTransformUtils.calculateStringHash("abc", "SHA-256")).getBytes(StandardCharsets.US_ASCII);
        try { return NativeHashResult.seal(protection, identity, result); }
        finally { Arrays.fill(result, (byte) 0); }
    }

    private static final class FixtureKeyProvider implements ManagedKeyProvider {
        private final SecretKey key;
        private final SecureRandom random = new SecureRandom();
        private int calls;
        FixtureKeyProvider() throws GeneralSecurityException {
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

    private static ManualAdmissionStore admissions(MongoClient client, String db, Clock clock, AdmissionTransactionRunner.Limits limits) {
        byte[] key = new byte[32]; Arrays.fill(key, (byte) 27);
        return new ManualAdmissionStore(client, db, clock, limits, key, new ManualAdmissionStore.Authorization() {
            public ManualAdmissionStore.Pin resolveNew(ClientSession session, ManualAdmissionStore.Command command) {
                return new ManualAdmissionStore.Pin("definition", 2);
            }
            public boolean canReadExisting(ClientSession session, ManualAdmissionStore.Command command, String rootId,
                                           ManualAdmissionStore.Pin pin) { return true; }
        });
    }
    private static void insertGuard(MongoDatabase db, String org) {
        db.getCollection(GUARDS).insertOne(new Document("_id", org).append("state", "ACTIVE")
                .append("revision", 1L).append("zone", "UTC").append("daily", 10L).append("monthly", 10L)
                .append("testDaily", 0L).append("testMonthly", 0L).append("admissionSequence", 0L)
                .append("concurrencyState", "READY").append("concurrencyEpoch", 1L)
                .append("concurrencyCap", 1L).append("concurrencyInUse", 0L));
    }
    private static Intent admitAndDispatch(ManualAdmissionStore admissions, DispatchOutboxStore publisher, String org, String key) {
        var outcome = admissions.admit(new ManualAdmissionStore.Command(org, "actor", "workflow", null, key));
        assertEquals(ManualAdmissionStore.Decision.ACCEPTED, outcome.decision());
        var intent = new Intent(org, outcome.rootId(), 0L);
        assertTrue(publisher.markSent(publisher.claim(intent, "publisher").orElseThrow(), ConfirmEvidence.POSITIVE_ROUTED));
        return intent;
    }
    private static Document root(MongoDatabase db, Intent intent) { return db.getCollection(ROOTS).find(eq("_id", intent.executionId())).first(); }
    private static void rejectAudit(MongoDatabase db, String action) {
        assertEquals(1.0, ((Number) db.runCommand(new Document("collMod", JOURNAL)
                .append("validator", new Document("action", new Document("$ne", action)))).get("ok")).doubleValue());
    }
    private static void allowAudit(MongoDatabase db) {
        assertEquals(1.0, ((Number) db.runCommand(new Document("collMod", JOURNAL)
                .append("validator", new Document())).get("ok")).doubleValue());
    }
    private static final class MutableClock extends Clock {
        private final AtomicLong millis;
        MutableClock(Instant start) { millis = new AtomicLong(start.toEpochMilli()); }
        void advance(Duration value) { millis.addAndGet(value.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException();
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    }
}
