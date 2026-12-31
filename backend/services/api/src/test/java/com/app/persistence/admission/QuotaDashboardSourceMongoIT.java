package com.app.persistence.admission;

import com.app.api.dto.QuotaDashboardProjection;
import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.MongoManualAdmissionAuthorization.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * QA-only cross-module test: same package only to reuse the existing persistence
 * fixture schema. API projection is the actual product class; no production route.
 */
class QuotaDashboardSourceMongoIT {
    private static final Instant NOW = Instant.parse("2026-03-08T07:00:00.123456789Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30, 3, Duration.ofSeconds(30));
    private static final byte[] KEY = new byte[32];
    static { Arrays.fill(KEY, (byte) 73); }
    private static final String GRANTS = "qa_explicit_quota_grants";

    @Test
    void realMappedAdminAndAdmittedCountsReachExactDashboardWireWithoutForeignDisclosure() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri); var reader = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_quota_wire_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            var readDb = reader.getDatabase(name);
            var template = new MongoTemplate(client, name);
            String orgA = new ObjectId().toHexString();
            String orgB = new ObjectId().toHexString();
            var adminA = user(SignInMethod.OAUTH, false);
            var adminB = user(SignInMethod.OAUTH, false);
            var member = user(SignInMethod.OAUTH, false);
            var platform = user(SignInMethod.OAUTH, true);
            var demo = user(SignInMethod.DEMO, false);
            try {
                for (String id : List.of(orgA, orgB)) {
                    var org = new Organization(); org.setId(id); org.setName("Synthetic QA org"); template.insert(org);
                }
                for (var account : List.of(adminA, adminB, member, platform, demo)) template.insert(account);
                var membershipA = membership(adminA, orgA, OrganizationRole.ORGANIZATION_ADMIN);
                template.insert(membershipA);
                template.insert(membership(adminB, orgB, OrganizationRole.ORGANIZATION_ADMIN));
                template.insert(membership(member, orgA, OrganizationRole.MEMBER));
                template.insert(membership(demo, orgA, OrganizationRole.ORGANIZATION_ADMIN));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(memberKeys(),
                        new IndexOptions().unique(true).name(MEMBER_INDEX));
                var workflowA = published(template, orgA, member);
                var workflowB = published(template, orgB, adminB);
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(versionKeys(),
                        new IndexOptions().unique(true).name(VERSION_INDEX));
                var admitA = admissions(client, db, member, orgA);
                var admitB = admissions(client, db, adminB, orgB);
                admitA.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertMany(List.of(guard(orgA, "America/New_York"), guard(orgB, "UTC")));
                db.createCollection(GRANTS);
                // Separate, explicit QA-only capability grants. Actual production QUOTA_VIEW
                // policy is not modeled yet; global/platform/membership alone cannot view.
                grant(db, adminA, orgA, "VIEW");
                grant(db, adminA, orgA, "TIGHTEN");
                grant(db, adminB, orgB, "VIEW");
                grant(db, member, orgA, "VIEW");
                grant(db, platform, orgA, "VIEW");
                grant(db, demo, orgA, "VIEW");
                var readA = usage(reader, readDb, adminA, orgA, CLOCK);
                var readB = usage(reader, readDb, adminB, orgB, CLOCK);
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admitA.admit(command(member, orgA, workflowA, "first")).decision());
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admitB.admit(command(adminB, orgB, workflowB, "first")).decision());
                var initial = project(readA, adminA, orgA);
                assertEquals("available", initial.status());
                assertEquals("1", initial.snapshot().production().daily().accepted());
                assertEquals("9223372036854775807", initial.snapshot().production().daily().cap());
                assertEquals("9223372036854775806", initial.snapshot().production().daily().remaining());
                assertEquals("2026-03-08T07:00:00.123456789Z", initial.snapshot().evaluatedAtUtc());
                assertEquals("2026-03-09T04:00:00Z", initial.snapshot().production().daily().nextResetUtc());
                assertEquals("2026-03-08T05:00:00Z", initial.snapshot().production().daily().windowStartUtc());
                assertEquals("0", initial.snapshot().test().daily().accepted());

                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admitA.admit(command(member, orgA, workflowA, "second")).decision());
                assertEquals(ManualAdmissionStore.Decision.REPLAYED, admitA.admit(command(member, orgA, workflowA, "second")).decision());
                var tighten = new OrganizationQuotaPolicyStore(client, name, CLOCK, LIMITS,
                        (session, org, actor) -> hasAllowedCapability(db, session, adminA, orgA, org, actor, "TIGHTEN"));
                var changed = tighten.tighten(new OrganizationQuotaPolicyStore.Command(orgA, adminA.getId().toHexString(),
                        1, new ExecutionQuotaPolicy.Limits(1, 2), new ExecutionQuotaPolicy.Limits(0, 0)));
                assertEquals(OrganizationQuotaPolicyStore.Decision.UPDATED, changed.decision());
                assertEquals(ManualAdmissionStore.Decision.DAILY_QUOTA, admitA.admit(command(member, orgA, workflowA, "blocked")).decision());
                var journalBefore = db.getCollection(JOURNAL).countDocuments();
                var rootsBefore = db.getCollection(ROOTS).countDocuments();
                var deliveriesBefore = db.getCollection(DELIVERY).countDocuments();
                var countRowsBefore = db.getCollection(USAGE).find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>());
                var current = project(readA, adminA, orgA);
                assertEquals("available", current.status());
                assertEquals("2", current.snapshot().revision());
                assertEquals("1", current.snapshot().production().daily().cap());
                assertEquals("2", current.snapshot().production().daily().accepted());
                assertEquals("2", current.snapshot().production().monthly().accepted());
                assertEquals("0", current.snapshot().production().daily().remaining());
                assertEquals("0", current.snapshot().test().daily().cap());
                assertEquals("0", current.snapshot().test().daily().accepted());
                var other = project(readB, adminB, orgB);
                assertEquals("1", other.snapshot().production().daily().accepted());
                assertEquals("UTC", other.snapshot().zone());

                var foreign = project(readA, adminA, orgB);
                verifyDenied(foreign);
                verifyDenied(project(readA, adminB, orgA)); // forged actor
                verifyDenied(project(usage(reader, readDb, member, orgA, CLOCK), member, orgA));
                verifyDenied(project(usage(reader, readDb, platform, orgA, CLOCK), platform, orgA));
                verifyDenied(project(usage(reader, readDb, demo, orgA, CLOCK), demo, orgA));
                db.getCollection(GRANTS).deleteOne(eq("_id", grantKey(adminA, orgA, "VIEW")));
                verifyDenied(project(readA, adminA, orgA)); // admin role without distinct grant
                grant(db, adminA, orgA, "VIEW");
                var members = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                members.updateOne(eq("_id", membershipA.getId()), set("role", "MEMBER"));
                verifyDenied(project(readA, adminA, orgA));
                members.deleteOne(eq("_id", membershipA.getId()));
                var revoked = project(readA, adminA, orgA);
                verifyDenied(revoked);
                template.insert(membershipA);
                var nextDay = project(usage(reader, readDb, adminA, orgA,
                        Clock.fixed(Instant.parse("2026-03-09T04:00:00Z"), ZoneOffset.UTC)), adminA, orgA);
                assertEquals("0", nextDay.snapshot().production().daily().accepted());
                assertEquals("2", nextDay.snapshot().production().monthly().accepted());
                assertEquals("2026-03-09T04:00:00Z", nextDay.snapshot().production().daily().windowStartUtc());
                db.getCollection(USAGE).dropIndex(UsageBucketIdentity.indexKeys());
                var unavailable = project(readA, adminA, orgA);
                assertEquals("unavailable", unavailable.status());
                assertNull(unavailable.snapshot());
                assertEquals(journalBefore, db.getCollection(JOURNAL).countDocuments());
                assertEquals(rootsBefore, db.getCollection(ROOTS).countDocuments());
                assertEquals(deliveriesBefore, db.getCollection(DELIVERY).countDocuments());
                assertEquals(countRowsBefore, db.getCollection(USAGE).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(3, rootsBefore);
                assertEquals(4, journalBefore); // three admissions, one policy change; no read audit yet
                var mapper = new ObjectMapper();
                assertEquals(mapper.readTree("{\"status\":\"denied\"}"), mapper.valueToTree(foreign));
                assertEquals(mapper.readTree("{\"status\":\"denied\"}"), mapper.valueToTree(revoked));
                assertEquals(mapper.readTree("{\"status\":\"unavailable\"}"), mapper.valueToTree(unavailable));
                Path file = Path.of("target", "quota-dashboard-real-source-wire.json");
                Files.createDirectories(file.getParent());
                mapper.writeValue(file.toFile(), List.of(initial, current, other, foreign, revoked, nextDay, unavailable));
                System.out.println("PASS: actual mapped org/admin and explicit QA scope, genuine admissions/replay and tightened guard, independent Mongo read, no foreign/revoked values, exact UTC/DST, actual Java-to-browser wire fixture");
            } finally { db.drop(); }
        }
    }

    @Test
    void auditedDisclosureIsScopedAtomicAndSingleUse() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}") && Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri); var reader = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_quota_audit_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            var readDb = reader.getDatabase(name);
            var template = new MongoTemplate(client, name);
            String org = new ObjectId().toHexString(), foreign = new ObjectId().toHexString();
            var admin = user(SignInMethod.OAUTH, false);
            try {
                var organization = new Organization(); organization.setId(org); organization.setName("Synthetic QA org");
                template.insert(organization); template.insert(admin);
                template.insert(membership(admin, org, OrganizationRole.ORGANIZATION_ADMIN));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(memberKeys(),
                        new IndexOptions().unique(true).name(MEMBER_INDEX));
                String workflow = published(template, org, admin);
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(versionKeys(),
                        new IndexOptions().unique(true).name(VERSION_INDEX));
                var admit = admissions(client, db, admin, org);
                admit.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(guard(org, "UTC"));
                db.createCollection(GRANTS); grant(db, admin, org, "VIEW");
                var read = usage(reader, readDb, admin, org, CLOCK);
                var query = new OrganizationQuotaUsageStore.Query(org, admin.getId().toHexString());
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admit.admit(command(admin, org, workflow, "first")).decision());
                long before = db.getCollection(JOURNAL).countDocuments();
                long deliveryBefore = db.getCollection(DELIVERY).countDocuments();
                assertEquals(OrganizationQuotaUsageStore.Decision.UNAVAILABLE, read.readAudited(query, UUID.randomUUID()).decision());
                db.getCollection(GUARDS).updateOne(eq("_id", org), set("quotaReadSequence", 0L));
                var operation = UUID.randomUUID();
                var first = read.readAudited(query, operation);
                assertEquals(OrganizationQuotaUsageStore.Decision.AVAILABLE, first.decision());
                assertEquals(1L, first.usage().production().daily().accepted());
                var projection = QuotaDashboardProjection.fromOutcome(first);
                assertEquals("1", projection.snapshot().production().daily().accepted());
                var event = db.getCollection(JOURNAL).find(eq("action", "QUOTA_USAGE_ACCESS_AUTHORIZED")).first();
                assertNotNull(event);
                assertEquals("ACCEPTED", event.get("outcome"));
                assertEquals(org, event.get("organizationId"));
                assertEquals(admin.getId().toHexString(), event.get("actorRef"));
                assertFalse(event.containsKey("metadata"));
                assertFalse(event.toJson().contains(operation.toString()));
                assertFalse(event.toJson().contains("accepted"));
                assertNotNull(db.getCollection(DELIVERY).find(eq("_id", event.get("_id"))).first());
                assertEquals(OrganizationQuotaUsageStore.Decision.UNAVAILABLE, read.readAudited(query, operation).decision());
                assertEquals(OrganizationQuotaUsageStore.Decision.DENIED,
                        read.readAudited(new OrganizationQuotaUsageStore.Query(foreign, query.actorRef()), UUID.randomUUID()).decision());

                // Both real clients race for one disclosure operation. No historical values are replayed.
                var secondReader = usage(client, db, admin, org, CLOCK);
                var race = UUID.randomUUID();
                try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                    var ready = new java.util.concurrent.CountDownLatch(2);
                    var start = new java.util.concurrent.CountDownLatch(1);
                    var a = pool.submit(() -> { ready.countDown(); assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS)); return read.readAudited(query, race); });
                    var b = pool.submit(() -> { ready.countDown(); assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS)); return secondReader.readAudited(query, race); });
                    assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)); start.countDown();
                    var outcomes = List.of(a.get(20, java.util.concurrent.TimeUnit.SECONDS), b.get(20, java.util.concurrent.TimeUnit.SECONDS));
                    assertEquals(1, outcomes.stream().filter(o -> o.decision() == OrganizationQuotaUsageStore.Decision.AVAILABLE).count());
                    assertEquals(1, outcomes.stream().filter(o -> o.decision() == OrganizationQuotaUsageStore.Decision.UNAVAILABLE && o.usage() == null).count());
                }
                assertEquals(before + 2, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveryBefore + 2, db.getCollection(DELIVERY).countDocuments());

                for (String collection : List.of(JOURNAL, DELIVERY)) {
                    db.runCommand(new Document("collMod", collection).append("validator", new Document("blocked", true)));
                    var failed = read.readAudited(query, UUID.randomUUID());
                    assertEquals(OrganizationQuotaUsageStore.Decision.UNAVAILABLE, failed.decision());
                    assertNull(failed.usage());
                    assertEquals(before + 2, db.getCollection(JOURNAL).countDocuments());
                    assertEquals(deliveryBefore + 2, db.getCollection(DELIVERY).countDocuments());
                    assertEquals(2L, db.getCollection(GUARDS).find(eq("_id", org)).first().getLong("quotaReadSequence"));
                    db.runCommand(new Document("collMod", collection).append("validator", new Document()));
                }
                // Force a read snapshot after authorization, then revoke grant and touch
                // the identical guard atomically. Whole transaction retries must deny.
                var readAuthorized = new java.util.concurrent.CountDownLatch(1);
                var revoked = new java.util.concurrent.CountDownLatch(1);
                var firstCall = new java.util.concurrent.atomic.AtomicBoolean(true);
                var paused = new OrganizationQuotaUsageStore(reader, name, CLOCK, LIMITS, KEY,
                        (session, requestedOrg, actor) -> {
                            boolean allowed = hasAllowedCapability(readDb, session, admin, org, requestedOrg, actor, "VIEW");
                            if (firstCall.getAndSet(false)) {
                                readAuthorized.countDown();
                                try { if (!revoked.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("QA timeout"); }
                                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("QA interrupted"); }
                            }
                            return allowed;
                        });
                try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                    var pending = pool.submit(() -> paused.readAudited(query, UUID.randomUUID()));
                    assertTrue(readAuthorized.await(10, java.util.concurrent.TimeUnit.SECONDS));
                    var writer = new AdmissionTransactionRunner(client, CLOCK, LIMITS);
                    try {
                        var result = writer.run((session, now) -> {
                            assertEquals(1, db.getCollection(GRANTS).deleteOne(session, eq("_id", grantKey(admin, org, "VIEW"))).getDeletedCount());
                            assertEquals(1, db.getCollection(GUARDS).updateOne(session, eq("_id", org),
                                    com.mongodb.client.model.Updates.inc("quotaReadSequence", 1L)).getModifiedCount());
                            return true;
                        });
                        assertInstanceOf(AdmissionTransactionRunner.Committed.class, result);
                    } finally { revoked.countDown(); }
                    var denied = pending.get(20, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(OrganizationQuotaUsageStore.Decision.DENIED, denied.decision());
                    assertNull(denied.usage());
                }
                assertEquals(before + 2, db.getCollection(JOURNAL).countDocuments());
                assertEquals(deliveryBefore + 2, db.getCollection(DELIVERY).countDocuments());
                assertEquals(3L, db.getCollection(GUARDS).find(eq("_id", org)).first().getLong("quotaReadSequence"));
                System.out.println("PASS: scoped audited quota disclosure, exact duplicate race, journal/delivery rollback, coordinated grant revoke denies stale snapshot");
            } finally { db.drop(); }
        }
    }

    private static UserAccount user(SignInMethod method, boolean platform) {
        var user = new UserAccount();
        user.setId(new ObjectId()); user.setSignInMethod(method); user.setPlatformAdmin(platform);
        user.setProviderUserId("synthetic-" + UUID.randomUUID()); return user;
    }
    private static OrganizationMembership membership(UserAccount actor, String org, OrganizationRole role) {
        var member = new OrganizationMembership(); member.setId(new ObjectId()); member.setUserId(actor.getId());
        member.setOrganizationId(org); member.setRole(role); return member;
    }
    private static String published(MongoTemplate template, String org, UserAccount actor) {
        var definition = new WorkflowDefinition(); definition.setId(UUID.randomUUID().toString());
        definition.setOrganizationId(org); definition.setName("Synthetic QA workflow");
        definition.setTasks(List.of()); definition.setStatus(WorkflowStatus.PUBLISHED); definition.setPublishedVersion(1);
        template.insert(definition);
        var snapshot = new WorkflowVersionSnapshotMapper().toSnapshot(definition, 1, WorkflowVersionSnapshotType.PUBLISHED,
                actor.getId().toHexString(), null, null, null);
        snapshot.setId(UUID.randomUUID().toString()); template.insert(snapshot); return definition.getId();
    }
    private static Document guard(String org, String zone) {
        return new Document("_id", org).append("state", "ACTIVE").append("revision", 1L).append("zone", zone)
                .append("daily", Long.MAX_VALUE).append("monthly", Long.MAX_VALUE)
                .append("testDaily", 3L).append("testMonthly", 5L).append("admissionSequence", 0L);
    }
    private static ManualAdmissionStore admissions(MongoClient client, MongoDatabase db, UserAccount actor, String org) {
        var source = openVerified(client, db.getName(), new VerifiedActor(actor.getId(), org), Duration.ofSeconds(5)).orElseThrow();
        return new ManualAdmissionStore(client, db.getName(), CLOCK, LIMITS, KEY, source);
    }
    private static Command command(UserAccount actor, String org, String workflow, String key) {
        return new Command(org, actor.getId().toHexString(), workflow, null, key);
    }
    private static OrganizationQuotaUsageStore usage(MongoClient client, MongoDatabase db, UserAccount actor, String org, Clock clock) {
        return new OrganizationQuotaUsageStore(client, db.getName(), clock, LIMITS, KEY,
                (session, requestedOrg, requestedActor) -> hasAllowedCapability(db, session, actor, org, requestedOrg, requestedActor, "VIEW"));
    }
    private static QuotaDashboardProjection.Response project(OrganizationQuotaUsageStore store, UserAccount actor, String org) {
        return QuotaDashboardProjection.fromOutcome(store.read(new OrganizationQuotaUsageStore.Query(org, actor.getId().toHexString())));
    }
    private static void verifyDenied(QuotaDashboardProjection.Response response) {
        assertEquals("denied", response.status()); assertNull(response.snapshot());
    }
    private static String grantKey(UserAccount actor, String org, String permission) {
        return actor.getId().toHexString() + ":" + org + ":" + permission;
    }
    private static void grant(MongoDatabase db, UserAccount actor, String org, String permission) {
        db.getCollection(GRANTS).insertOne(new Document("_id", grantKey(actor, org, permission))
                .append("userId", actor.getId()).append("org", org).append("permission", permission));
    }
    // QA policy only: exact mapped account/admin membership plus separately scoped synthetic
    // capability in the same Mongo primary snapshot. Never a production QUOTA_VIEW implementation.
    private static boolean hasAllowedCapability(MongoDatabase db, ClientSession session, UserAccount actor,
                                                String boundOrg, String org, String actorRef, String permission) {
        if (!actor.getId().toHexString().equals(actorRef) || !boundOrg.equals(org)) return false;
        var accounts = db.getCollection(CollectionNames.USER_ACCOUNTS).find(session,
                or(eq("_id", actor.getId()), eq("_id", actorRef))).hintString("_id_").limit(2).into(new java.util.ArrayList<>());
        if (accounts.size() != 1 || !actor.getId().equals(accounts.getFirst().get("_id"))
                || !"OAUTH".equals(accounts.getFirst().get("signInMethod"))) return false;
        var orgs = db.getCollection(CollectionNames.ORGANIZATIONS).find(session,
                or(eq("_id", new ObjectId(org)), eq("_id", org))).hintString("_id_").limit(2).into(new java.util.ArrayList<>());
        if (orgs.size() != 1 || !new ObjectId(org).equals(orgs.getFirst().get("_id"))) return false;
        var rows = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).find(session,
                        and(eq("userId", actor.getId()), eq("organizationId", org)))
                .hintString(MEMBER_INDEX).limit(2).into(new java.util.ArrayList<>());
        if (rows.size() != 1) return false;
        var membership = rows.getFirst();
        if (!(membership.get("_id") instanceof ObjectId) || !actor.getId().equals(membership.get("userId"))
                || !org.equals(membership.get("organizationId")) || !"ORGANIZATION_ADMIN".equals(membership.get("role"))) return false;
        var grant = db.getCollection(GRANTS).find(session, eq("_id", grantKey(actor, org, permission))).hintString("_id_").first();
        return grant != null && actor.getId().equals(grant.get("userId")) && org.equals(grant.get("org"))
                && permission.equals(grant.get("permission"));
    }
}
