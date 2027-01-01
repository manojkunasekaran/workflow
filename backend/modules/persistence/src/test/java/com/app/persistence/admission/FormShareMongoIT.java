package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.TestFormShareStore.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class FormShareMongoIT {
    @Test
    void actualSourceAndTenantGuardsScopeHashedSharesAndCommitCanonicalAuditWithRevocation() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_test_share_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            Instant now = Instant.parse("2027-01-01T12:00:00Z");
            ObjectId actor = new ObjectId(), admin = new ObjectId(), other = new ObjectId();
            ObjectId orgId = new ObjectId(), workflowId = new ObjectId(), foreignOrg = new ObjectId();
            String org = orgId.toHexString(), workflow = workflowId.toHexString();
            String reg = UUID.randomUUID().toString();
            String actorSession = "a".repeat(64), adminSession = "b".repeat(64), foreignSession = "c".repeat(64);
            var issuer = new SourceAuthorityPreparation.BoundContext(actor, org, actorSession);
            var orgAdmin = new SourceAuthorityPreparation.BoundContext(admin, org, adminSession);
            var foreign = new SourceAuthorityPreparation.BoundContext(other, foreignOrg.toHexString(), foreignSession);
            var defaultExpiry = new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.DEFAULT, null);
            var never = new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.NEVER, null);
            byte[] key = new byte[32];
            var hmac = new AdmissionHmac(key);
            var store = new TestFormShareStore(client, name, Clock.fixed(now, ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(20)), key);
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS, CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS, CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS, CollectionNames.WORKFLOW_VERSIONS, SNAPSHOTS,
                        CollectionNames.FORM_REGISTRATIONS, ScopedSourceWriteFence.COLLECTION, GRANTS, PINS,
                        AcceptedRootPublication.JOURNAL, AcceptedRootPublication.DELIVERY, AcceptedRootPublication.SCHEMA))
                    db.createCollection(collection);
                var memberships = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                memberships.createIndex(new Document("userId", 1).append("organizationId", 1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                var grants = db.getCollection(GRANTS);
                grants.createIndex(new Document("tokenHash", 1), new IndexOptions().name(TOKEN_INDEX).unique(true));
                grants.createIndex(new Document("organizationId", 1).append("workflowId", 1).append("_id", 1),
                        new IndexOptions().name(LIST_INDEX));
                grants.createIndex(new Document("organizationId", 1).append("workflowId", 1)
                        .append("issuedBy", 1).append("_id", 1), new IndexOptions().name(OWNER_LIST_INDEX));
                var journal = db.getCollection(AcceptedRootPublication.JOURNAL);
                var delivery = db.getCollection(AcceptedRootPublication.DELIVERY);
                journal.createIndex(new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1),
                        new IndexOptions().name(AcceptedRootPublication.EVENT_INDEX).unique(true));
                journal.createIndex(new Document("eventId", 1), new IndexOptions().unique(true));
                delivery.createIndex(new Document("partitionType", 1).append("partitionScopeId", 1)
                        .append("eventId", 1).append("sinkId", 1),
                        new IndexOptions().name(AcceptedRootPublication.DELIVERY_INDEX).unique(true));
                db.getCollection(AcceptedRootPublication.SCHEMA).insertOne(TestFormShareStore.preparationMarker());
                for (var context : List.of(issuer, orgAdmin, foreign)) {
                    db.getCollection(CollectionNames.AUTH_SESSIONS).insertOne(new Document("_id", context.sessionHash())
                            .append("userId", context.actor()).append("activeOrganizationId", context.organization()).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                            .append("expiresAt", Date.from(now.plusSeconds(3600))));
                    db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id", context.actor())
                            .append("signInMethod", "OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin", false));
                    memberships.insertOne(new Document("_id", new ObjectId()).append("userId", context.actor())
                            .append("organizationId", context.organization())
                            .append("role", context.equals(orgAdmin) ? "ORGANIZATION_ADMIN" : "MEMBER"));
                }
                Document policy = new Document("enabled", true).append("revision", 1L).append("maximumLifetimeSeconds", null);
                var organizations = db.getCollection(CollectionNames.ORGANIZATIONS);
                organizations.insertOne(new Document("_id", orgId)
                        .append("settingsRevision", 7L)
                        .append("settings", new Document("testFormExternalShare", policy)
                                .append("otherNamespace", new Document("private", "fixture-policy-sibling-secret"))));
                organizations.insertOne(new Document("_id", foreignOrg));
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertMany(List.of(guard("actor:" + actor.toHexString()), guard("actor:" + admin.toHexString()),
                        guard("actor:" + other.toHexString()), guard("org:" + org), guard("org:" + foreignOrg.toHexString())));
                Document trigger = TestFormLandingProjectionTest.form(List.of(
                        TestFormLandingProjectionTest.field("email", "EMAIL", "Email address").append("required", true),
                        TestFormLandingProjectionTest.field("choice", "SELECT", "Choose one").append("options", List.of("One", "Two"))))
                        .get("trigger", Document.class);
                var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                definitions.insertOne(new Document("_id", workflowId).append("organizationId", org)
                        .append("status", "DRAFT").append("draftVersion", 3).append("name", "Original draft")
                        .append("tasks", List.of(new Document("taskId", "t1").append("credentials", "fixture-graph-secret")))
                        .append("variables", new Document("private", "fixture-variable-secret")).append("trigger", trigger));
                var registrations = db.getCollection(CollectionNames.FORM_REGISTRATIONS);
                registrations.createIndex(new Document("workflowDefinitionId", 1).append("environment", 1),
                        new IndexOptions().name(FORM_WORKFLOW_ENV_INDEX).unique(true));
                registrations.insertOne(new Document("_id", reg).append("organizationId", org)
                        .append("workflowDefinitionId", workflow).append("environment", "TEST")
                        .append("active", true).append("slug", "example-test").append("sourceDraftVersion", 3)
                        .append("updatedAt", Date.from(now)));
                var snapshots = db.getCollection(SNAPSHOTS);
                var pins = db.getCollection(PINS);
                snapshots.insertOne(new Document("_id", TestFormDraftSnapshotWriter.SCHEMA_ID)
                        .append("protocol", 1).append("state", "SNAPSHOT_SCHEMA"));
                // No dedicated source-cutover certification: absolutely no capture, bearer or policy write.
                assertEquals(Decision.UNAVAILABLE, store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry).decision());
                assertEquals(Decision.UNAVAILABLE, store.readPolicy(orgAdmin).decision());
                assertEquals(Decision.UNAVAILABLE, store.updatePolicy(orgAdmin, 1L, true, 3600L).decision());
                db.getCollection(AcceptedRootPublication.SCHEMA).insertOne(TestFormShareStore.sourceCutoverContract());
                // Even with explicit test cutover marker, PREPARED guards cannot issue or modify policy.
                assertEquals(Decision.UNAVAILABLE, store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry).decision());
                assertEquals(Decision.UNAVAILABLE, store.updatePolicy(orgAdmin, 1L, true, 3600L).decision());
                assertEquals(0, grants.countDocuments());
                assertEquals(0, journal.countDocuments());
                assertEquals(0, pins.countDocuments());
                assertEquals(1, snapshots.countDocuments()); // schema marker only
                // Synthetic isolated positive fixture only; no runtime provisioning exists.
                guards.updateMany(new Document(), set("state", "READY"));
                assertEquals(Decision.DENIED, store.issueCurrentDraft(issuer, workflow, reg, defaultExpiry).decision());

                // Unsupported configured form: deny issuance before snapshot/pointer/grant/audit.
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.authMode", "ORG_MEMBER"));
                var restricted = store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry);
                assertEquals(Decision.DENIED, restricted.decision());
                assertNull(restricted.bearer());
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.authMode", "PUBLIC"));
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.captchaEnabled", true));
                assertEquals(Decision.DENIED, store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry).decision());
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.captchaEnabled", false));
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.landingPage.pages.0.fields.0.defaultValue", "fixture-hidden-default"));
                assertEquals(Decision.DENIED, store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry).decision());
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.landingPage.pages.0.fields.0.defaultValue", null));
                assertEquals(1, snapshots.countDocuments());
                assertEquals(0, pins.countDocuments());
                assertEquals(0, grants.countDocuments());
                assertEquals(0, journal.countDocuments());

                // Force the final grant-audit insert to fail, after capture, staged pointer
                // and capture-event inserts. Verify the single transaction rolls all back.
                String captureConflict = UUID.randomUUID().toString();
                journal.insertOne(new Document("_id", captureConflict).append("eventId", captureConflict)
                        .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                        .append("operationEventKey", "fixture-grant-conflict").append("action", "TEST_FORM_SHARE_ISSUED"));
                journal.createIndex(new Document("action", 1), new IndexOptions().name("qa_capture_conflict").unique(true));
                long initialSerial = guards.find(eq("_id", "org:" + org)).first().getLong("serialization");
                var failedCapture = store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry);
                assertEquals(Decision.UNAVAILABLE, failedCapture.decision());
                assertNull(failedCapture.bearer());
                assertNull(failedCapture.metadata());
                assertEquals(1, snapshots.countDocuments());
                assertEquals(0, pins.countDocuments());
                assertEquals(0, grants.countDocuments());
                assertEquals(1, journal.countDocuments());
                assertEquals(0, delivery.countDocuments());
                assertEquals(initialSerial, guards.find(eq("_id", "org:" + org)).first().getLong("serialization"));
                journal.dropIndex("qa_capture_conflict");
                journal.deleteOne(eq("_id", captureConflict));

                // First issuance requires explicit org admin. A creator demoted to current
                // member retains own-list/revoke only, never further issue authority.
                memberships.updateOne(eq("userId", actor), set("role", "ORGANIZATION_ADMIN"));
                var invalidIssue = store.issueCurrentDraft(issuer, workflow, reg,
                        new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.FINITE, Duration.ofSeconds(Long.MAX_VALUE)));
                assertEquals(Decision.DENIED, invalidIssue.decision());
                assertEquals(1, snapshots.countDocuments());
                assertEquals(0, pins.countDocuments());
                // A caller assertion cannot choose a different registration; actual issuance
                // derives the exact active TEST registration from workflow and tenant.
                assertEquals(Decision.DENIED, store.issueCurrentDraft(issuer, workflow,
                        UUID.randomUUID().toString(), defaultExpiry).decision());
                var first = store.issueCurrentDraft(issuer, workflow, defaultExpiry);
                assertEquals(Decision.ISSUED, first.decision());
                assertNull(first.metadata().expiresAt());
                String share = first.metadata().shareId(), bearer = first.bearer(), snapshot = first.metadata().revisionId();
                assertEquals(snapshot, pins.find(eq("_id", reg)).first().getString("snapshotId"));
                assertEquals("Original draft", snapshots.find(eq("_id", snapshot)).first().getString("name"));
                assertEquals(1, journal.countDocuments(eq("action", "TEST_DRAFT_SNAPSHOT_CAPTURED")));
                memberships.updateOne(eq("userId", actor), set("role", "MEMBER"));
                assertEquals(Decision.DENIED, store.issueCurrentDraft(issuer, workflow, reg, defaultExpiry).decision());
                var persisted = grants.find(eq("_id", share)).first();
                assertNotNull(persisted);
                assertEquals(TestFormSharePolicy.lookupHash(bearer), persisted.getString("tokenHash"));
                assertFalse(persisted.toJson().contains(bearer));
                assertEquals(2, journal.countDocuments());
                assertEquals(2, delivery.countDocuments());
                var issueEvent = journal.find(eq("action", "TEST_FORM_SHARE_ISSUED")).first();
                assertNotNull(issueEvent);
                assertFalse(issueEvent.toJson().contains(bearer));
                assertFalse(issueEvent.toJson().contains(persisted.getString("tokenHash")));
                assertFalse(issueEvent.containsKey("workflowVersion"));
                assertThrows(MongoWriteException.class, () -> grants.insertOne(new Document(persisted)
                        .append("_id", UUID.randomUUID().toString())));
                assertEquals(Decision.DENIED, store.issueCurrentDraft(foreign, workflow, reg, never).decision());
                assertEquals(Decision.DENIED, store.readLanding("other-form", bearer, newLandingOperation()).decision());
                var operation = newLandingOperation();
                var authorized = store.readLanding("example", bearer, operation);
                assertEquals(Decision.ACCESS_AUTHORIZED, authorized.decision());
                assertEquals("Original draft", authorized.landing().workflowName());
                assertEquals(2, authorized.landing().page().fields().size());
                assertEquals("email", authorized.landing().page().fields().getFirst().key());
                String json = new ObjectMapper().writeValueAsString(authorized.landing());
                assertFalse(json.contains("fixture-graph-secret"));
                assertFalse(json.contains("fixture-variable-secret"));
                assertFalse(json.contains("fixture-hidden-default"));
                assertFalse(json.contains("tokenHash"));
                assertFalse(json.contains(bearer));
                assertFalse(json.contains(snapshot));
                assertFalse(json.contains(share));
                assertFalse(json.contains("tasks"));
                assertFalse(json.contains("variables"));
                assertFalse(json.contains("redirectUrl"));
                assertFalse(json.contains("sessionToken"));
                var replayLanding = store.readLanding("example", bearer, operation);
                assertEquals(Decision.DENIED, replayLanding.decision());
                assertNull(replayLanding.landing());
                var access = journal.find(eq("action", "TEST_FORM_SHARE_ACCESS_AUTHORIZED")).first();
                assertNotNull(access);
                assertEquals("EXTERNAL_SHARE", access.getString("actorKind"));
                assertEquals(share, access.getString("actorRef"));
                assertFalse(access.containsKey("workflowVersion"));
                assertEquals(operation.id(), access.getString("operationId"));
                assertFalse(access.toJson().contains("Email address"));
                assertFalse(access.toJson().contains(bearer));
                assertFalse(access.toJson().contains(persisted.getString("tokenHash")));
                // Audit conflict after projection: no page can cross a failed commit.
                var duplicateLanding = newLandingOperation();
                String landingConflict = UUID.randomUUID().toString();
                journal.insertOne(new Document("_id", landingConflict).append("eventId", landingConflict)
                        .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                        .append("operationEventKey", hmac.digest("test-form-share-audit-v1", org,
                                "TEST_FORM_SHARE_ACCESS_AUTHORIZED", duplicateLanding.id())));
                long beforeLandingSerial = guards.find(eq("_id", "org:" + org)).first().getLong("serialization");
                long beforeLandingDelivery = delivery.countDocuments();
                var failedLanding = store.readLanding("example", bearer, duplicateLanding);
                assertEquals(Decision.UNAVAILABLE, failedLanding.decision());
                assertNull(failedLanding.landing());
                assertEquals(beforeLandingSerial, guards.find(eq("_id", "org:" + org)).first().getLong("serialization"));
                assertEquals(beforeLandingDelivery, delivery.countDocuments());
                journal.deleteOne(eq("_id", landingConflict));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, duplicateLanding).decision());
                var uncertainLanding = TestFormShareStore.committedLanding(new AdmissionTransactionRunner.Uncertain<>());
                assertEquals(Decision.RECONCILIATION_REQUIRED, uncertainLanding.decision());
                assertNull(uncertainLanding.landing());

                // Test-only tampering proves an unsupported stored landing cannot leak default data.
                long beforeUnsupported = journal.countDocuments();
                snapshots.updateOne(eq("_id", snapshot), set("trigger.form.landingPage.pages.0.fields.0.defaultValue", "fixture-secret"));
                var unsupportedLanding = store.readLanding("example", bearer, newLandingOperation());
                assertEquals(Decision.DENIED, unsupportedLanding.decision());
                assertNull(unsupportedLanding.landing());
                assertEquals(beforeUnsupported, journal.countDocuments());
                snapshots.updateOne(eq("_id", snapshot), set("trigger.form.landingPage.pages.0.fields.0.defaultValue", null));
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.authMode", "ORG_MEMBER"));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.authMode", "PUBLIC"));
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.captchaEnabled", true));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                definitions.updateOne(eq("_id", workflowId), set("trigger.form.captchaEnabled", false));
                db.getCollection(AcceptedRootPublication.SCHEMA).deleteOne(eq("_id", SOURCE_CUTOVER));
                assertEquals(Decision.UNAVAILABLE, store.readLanding("example", bearer, newLandingOperation()).decision());
                assertEquals(Decision.UNAVAILABLE, store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry).decision());
                db.getCollection(AcceptedRootPublication.SCHEMA).insertOne(TestFormShareStore.sourceCutoverContract());
                // Direct fixture mutations simulate current source changes, not a certified writer.
                definitions.updateOne(eq("_id", workflowId), set("draftVersion", 4));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                definitions.updateOne(eq("_id", workflowId), set("draftVersion", 3));
                registrations.updateOne(eq("_id", reg), set("active", false));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                registrations.updateOne(eq("_id", reg), set("active", true));
                registrations.updateOne(eq("_id", reg), set("sourceDraftVersion", null));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                registrations.updateOne(eq("_id", reg), set("sourceDraftVersion", 3));
                registrations.updateOne(eq("_id", reg), set("slug", "other-test"));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                registrations.updateOne(eq("_id", reg), set("slug", "example-test"));
                db.getCollection(SNAPSHOTS).updateOne(eq("_id", snapshot), set("registrationId", UUID.randomUUID().toString()));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                db.getCollection(SNAPSHOTS).updateOne(eq("_id", snapshot), set("registrationId", reg));
                // Even a same-ID old-schema row cannot authorize a missing dedicated snapshot.
                Document dedicated = db.getCollection(SNAPSHOTS).find(eq("_id", snapshot)).first();
                assertNotNull(dedicated);
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).insertOne(new Document(dedicated).append("version", 7));
                db.getCollection(SNAPSHOTS).deleteOne(eq("_id", snapshot));
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                db.getCollection(SNAPSHOTS).insertOne(dedicated);
                // Use the actual audited policy administration operation, not direct fixture
                // mutation, to tighten existing capabilities and the default expiry.
                var read = store.readPolicy(orgAdmin);
                assertEquals(Decision.POLICY_READ, read.decision());
                assertEquals(new PolicyMetadata(true, null, 1L), read.policy());
                assertEquals(Decision.DENIED, store.readPolicy(issuer).decision());
                assertEquals(Decision.DENIED, store.updatePolicy(issuer, 1L, true, 3600L).decision());
                var foreignForgedOrg = new SourceAuthorityPreparation.BoundContext(other, org, foreignSession);
                assertEquals(Decision.DENIED, store.updatePolicy(foreignForgedOrg, 1L, true, 3600L).decision());
                assertEquals(Decision.DENIED, store.updatePolicy(orgAdmin, 1L, true, Long.MAX_VALUE).decision());
                assertEquals(Decision.CONFLICT, store.updatePolicy(orgAdmin, 0L, true, 3600L).decision());
                assertEquals(Decision.POLICY_UNCHANGED, store.updatePolicy(orgAdmin, 1L, true, null).decision());

                // Force a canonical revision journal conflict after the policy write.
                String policyConflict = UUID.randomUUID().toString();
                journal.insertOne(new Document("_id", policyConflict).append("eventId", policyConflict)
                        .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                        .append("operationEventKey", hmac.digest("test-form-share-policy-change-v1", org, "2")));
                long policySerial = guards.find(eq("_id", "org:" + org)).first().getLong("serialization");
                long policyAuthority = guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision");
                long policyDeliveries = delivery.countDocuments();
                var failedPolicy = store.updatePolicy(orgAdmin, 1L, true, 3600L);
                assertEquals(Decision.UNAVAILABLE, failedPolicy.decision());
                assertNull(failedPolicy.policy());
                assertEquals(7L, organizations.find(eq("_id", orgId)).first().getLong("settingsRevision"));
                assertEquals(policy, organizations.find(eq("_id", orgId)).first()
                        .get("settings", Document.class).get("testFormExternalShare", Document.class));
                assertEquals(policySerial, guards.find(eq("_id", "org:" + org)).first().getLong("serialization"));
                assertEquals(policyAuthority, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                assertEquals(policyDeliveries, delivery.countDocuments());
                journal.deleteOne(eq("_id", policyConflict));

                var tightened = store.updatePolicy(orgAdmin, 1L, true, 3600L);
                assertEquals(Decision.POLICY_UPDATED, tightened.decision());
                assertEquals(new PolicyMetadata(true, 3600L, 2L), tightened.policy());
                assertEquals(policyAuthority + 1, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                assertEquals(Decision.CONFLICT, store.updatePolicy(orgAdmin, 1L, true, null).decision());
                var storedPolicy = organizations.find(eq("_id", orgId)).first();
                assertEquals(8L, storedPolicy.getLong("settingsRevision"));
                assertEquals("fixture-policy-sibling-secret", storedPolicy.get("settings", Document.class)
                        .get("otherNamespace", Document.class).getString("private"));
                Document changeEvent = journal.find(eq("action", "TEST_FORM_SHARE_POLICY_CHANGED")).first();
                assertNotNull(changeEvent);
                assertEquals("POLICY", changeEvent.getString("domain"));
                assertEquals("ORGANIZATION_TEST_FORM_SHARE_POLICY", changeEvent.getString("resourceType"));
                assertEquals(org, changeEvent.getString("resourceId"));
                assertEquals(admin.toHexString(), changeEvent.getString("actorRef"));
                assertEquals(2L, changeEvent.getLong("policyVersion"));
                assertFalse(changeEvent.containsKey("workflowId"));
                assertFalse(changeEvent.toJson().contains("fixture-policy-sibling-secret"));
                assertFalse(changeEvent.toJson().contains(bearer));
                assertFalse(changeEvent.toJson().contains(persisted.getString("tokenHash")));
                assertEquals(policy, changeEvent.get("policyChange", Document.class).get("before", Document.class));
                assertEquals(new Document("enabled", true).append("revision", 2L)
                        .append("maximumLifetimeSeconds", 3600L),
                        changeEvent.get("policyChange", Document.class).get("after", Document.class));
                assertEquals(1, delivery.countDocuments(eq("eventId", changeEvent.getString("eventId"))));
                assertNull(TestFormShareStore.committedPolicy(new AdmissionTransactionRunner.Uncertain<>()).policy());
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                assertEquals(Decision.DENIED, store.issueCurrentDraft(orgAdmin, workflow, reg, never).decision());
                var second = store.issueCurrentDraft(orgAdmin, workflow, defaultExpiry);
                assertEquals(Decision.ISSUED, second.decision());
                assertEquals(now.plusSeconds(3600), second.metadata().expiresAt());
                assertEquals(snapshot, second.metadata().revisionId());
                assertEquals(2, snapshots.countDocuments()); // schema + reused graph, not one per link
                assertEquals(1, journal.countDocuments(eq("action", "TEST_DRAFT_SNAPSHOT_CAPTURED")));
                assertEquals(Decision.ACCESS_AUTHORIZED, store.readLanding("example", second.bearer(), newLandingOperation()).decision());
                assertEquals(Decision.DENIED, store.revoke(issuer, workflow, second.metadata().shareId()));
                assertEquals(Decision.DENIED, store.revoke(foreign, workflow, share));
                assertEquals(1, store.list(issuer, workflow, null, 100, newListOperation()).rows().size());
                var pageOperation = newListOperation();
                long beforeList = journal.countDocuments();
                var page = store.list(orgAdmin, workflow, null, 1, pageOperation);
                assertEquals(beforeList + 1, journal.countDocuments());
                var listAudit = journal.find(eq("operationId", pageOperation.id())).first();
                assertNotNull(listAudit);
                assertEquals("TEST_FORM_SHARE_LIST_AUTHORIZED", listAudit.getString("action"));
                assertEquals("WORKFLOW", listAudit.getString("resourceType"));
                assertEquals(workflow, listAudit.getString("resourceId"));
                assertEquals(admin.toHexString(), listAudit.getString("actorRef"));
                assertEquals(1, delivery.countDocuments(eq("eventId", listAudit.getString("eventId"))));
                var replay = store.list(orgAdmin, workflow, null, 1, pageOperation);
                assertEquals(Decision.DENIED, replay.decision());
                assertTrue(replay.rows().isEmpty());
                assertNull(replay.nextCursor());
                assertEquals(beforeList + 1, journal.countDocuments());
                assertEquals(Decision.LISTED, page.decision());
                assertNotNull(page.nextCursor());
                var next = store.list(orgAdmin, workflow, page.nextCursor(), 1, newListOperation());
                assertEquals(1, next.rows().size());
                assertNotEquals(page.rows().getFirst().shareId(), next.rows().getFirst().shareId());
                assertNull(next.nextCursor());
                // Page cursor/share ID and raw/digested bearer must not enter the audit event.
                var nextEvent = journal.find(and(eq("action", "TEST_FORM_SHARE_LIST_AUTHORIZED"),
                        ne("operationId", pageOperation.id()), eq("actorRef", admin.toHexString()))).first();
                assertNotNull(nextEvent);
                assertFalse(nextEvent.toJson().contains(page.nextCursor()));
                assertFalse(nextEvent.toJson().contains(bearer));
                assertFalse(nextEvent.toJson().contains(persisted.getString("tokenHash")));
                // Simulate a durable duplicate event identity, e.g. a previous uncertain commit.
                // Even if a row exists, this operation must not disclose the page or replay data.
                var duplicateOperation = newListOperation();
                String listConflict = UUID.randomUUID().toString();
                journal.insertOne(new Document("_id", listConflict).append("eventId", listConflict)
                        .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                        .append("operationEventKey", hmac.digest("test-form-share-list-audit-v1", org,
                                admin.toHexString(), workflow, "TEST_FORM_SHARE_LIST_AUTHORIZED", duplicateOperation.id())));
                long priorListSerial = guards.find(eq("_id", "org:" + org)).first().getLong("serialization");
                long priorListDeliveries = delivery.countDocuments();
                var auditFailed = store.list(orgAdmin, workflow, page.nextCursor(), 1, duplicateOperation);
                assertEquals(Decision.UNAVAILABLE, auditFailed.decision());
                assertTrue(auditFailed.rows().isEmpty());
                assertNull(auditFailed.nextCursor());
                assertEquals(priorListSerial, guards.find(eq("_id", "org:" + org)).first().getLong("serialization"));
                assertEquals(priorListDeliveries, delivery.countDocuments());
                journal.deleteOne(eq("_id", listConflict));
                var failedReplay = store.list(orgAdmin, workflow, page.nextCursor(), 1, duplicateOperation);
                assertEquals(Decision.DENIED, failedReplay.decision());
                assertTrue(failedReplay.rows().isEmpty());
                assertNull(failedReplay.nextCursor());
                // The result boundary also denies an unknown commit without using a callback value.
                var uncertain = TestFormShareStore.committedList(new AdmissionTransactionRunner.Uncertain<>());
                assertEquals(Decision.RECONCILIATION_REQUIRED, uncertain.decision());
                assertTrue(uncertain.rows().isEmpty());
                assertNull(uncertain.nextCursor());
                var foreignPage = store.list(foreign, workflow, null, 100, newListOperation());
                assertEquals(Decision.DENIED, foreignPage.decision());
                assertTrue(foreignPage.rows().isEmpty());
                // Force duplicate canonical identity during revoke. Grant and guard must roll back.
                String conflict = UUID.randomUUID().toString();
                journal.insertOne(new Document("_id", conflict).append("eventId", conflict)
                        .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                        .append("operationEventKey", hmac.digest("test-form-share-audit-v1", org,
                                "TEST_FORM_SHARE_REVOKED", share)));
                long serial = guards.find(eq("_id", "org:" + org)).first().getLong("serialization");
                long deliveries = delivery.countDocuments();
                assertEquals(Decision.UNAVAILABLE, store.revoke(orgAdmin, workflow, share));
                assertNull(grants.find(eq("_id", share)).first().get("revokedAt"));
                assertEquals(serial, guards.find(eq("_id", "org:" + org)).first().getLong("serialization"));
                assertEquals(deliveries, delivery.countDocuments());
                journal.deleteOne(eq("_id", conflict));
                assertEquals(Decision.REVOKED, store.revoke(issuer, workflow, share));
                assertEquals(Decision.ALREADY_REVOKED, store.revoke(orgAdmin, workflow, share));
                assertEquals(1, journal.countDocuments(eq("action", "TEST_FORM_SHARE_REVOKED")));
                assertFalse(journal.find(eq("action", "TEST_FORM_SHARE_REVOKED")).first().containsKey("workflowVersion"));
                // Loosening policy cannot restore an individually revoked link.
                var relaxed = store.updatePolicy(orgAdmin, 2L, true, null);
                assertEquals(Decision.POLICY_UPDATED, relaxed.decision());
                assertEquals(new PolicyMetadata(true, null, 3L), relaxed.policy());
                assertEquals(Decision.DENIED, store.readLanding("example", bearer, newLandingOperation()).decision());
                assertEquals(Decision.ACCESS_AUTHORIZED, store.readLanding("example", second.bearer(), newLandingOperation()).decision());
                assertEquals(journal.countDocuments(), delivery.countDocuments());
                assertFalse(store.list(orgAdmin, workflow, null, 100, newListOperation()).toString().contains(second.bearer()));

                // An actual new saved draft must invalidate old links before replacement.
                definitions.updateOne(eq("_id", workflowId), new Document("$set",
                        new Document("draftVersion", 4).append("name", "Edited draft")));
                assertEquals(Decision.DENIED, store.readLanding("example", second.bearer(), newLandingOperation()).decision());
                assertEquals(Decision.DENIED, store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry).decision());
                registrations.updateOne(eq("_id", reg), set("sourceDraftVersion", 4));
                // An ambiguous existing snapshot cannot be overwritten even if current source advanced.
                Document previousSnapshot = snapshots.find(eq("_id", snapshot)).first();
                assertNotNull(previousSnapshot);
                snapshots.deleteOne(eq("_id", snapshot));
                var ambiguous = store.issueCurrentDraft(orgAdmin, workflow, reg, defaultExpiry);
                assertEquals(Decision.UNAVAILABLE, ambiguous.decision());
                assertNull(ambiguous.bearer());
                assertEquals(snapshot, pins.find(eq("_id", reg)).first().getString("snapshotId"));
                snapshots.insertOne(previousSnapshot);
                var edited = store.issueCurrentDraft(orgAdmin, workflow, defaultExpiry);
                assertEquals(Decision.ISSUED, edited.decision());
                String editedSnapshot = edited.metadata().revisionId();
                assertNotEquals(snapshot, editedSnapshot);
                assertEquals(editedSnapshot, pins.find(eq("_id", reg)).first().getString("snapshotId"));
                assertEquals("Original draft", snapshots.find(eq("_id", snapshot)).first().getString("name"));
                assertEquals("Edited draft", snapshots.find(eq("_id", editedSnapshot)).first().getString("name"));
                assertEquals(3, snapshots.countDocuments());
                assertEquals(2, journal.countDocuments(eq("action", "TEST_DRAFT_SNAPSHOT_CAPTURED")));
                assertEquals(Decision.DENIED, store.readLanding("example", second.bearer(), newLandingOperation()).decision());
                var editedLanding = store.readLanding("example", edited.bearer(), newLandingOperation());
                assertEquals(Decision.ACCESS_AUTHORIZED, editedLanding.decision());
                assertEquals("Edited draft", editedLanding.landing().workflowName());
                // Exercise the public server adapter against the same real Mongo store,
                // not a mocked DTO or a post-commit read of the graph.
                var externalReader = new ExternalTestFormLandingReader(client, name, key,
                        Clock.fixed(now, ZoneOffset.UTC));
                long facadeEvents = journal.countDocuments(), facadeDelivery = delivery.countDocuments();
                var external = externalReader.read("example", edited.bearer());
                assertEquals(ExternalTestFormLandingReader.Status.AVAILABLE, external.status());
                assertEquals("Edited draft", external.view().workflowName());
                String publicJson = new ObjectMapper().writeValueAsString(external.view());
                assertFalse(publicJson.contains(editedSnapshot));
                assertFalse(publicJson.contains(edited.metadata().shareId()));
                assertFalse(publicJson.contains(edited.bearer()));
                assertFalse(publicJson.contains("fixture-graph-secret"));
                assertFalse(publicJson.contains("fixture-variable-secret"));
                assertFalse(publicJson.contains("tokenHash"));
                assertEquals(facadeEvents + 1, journal.countDocuments());
                assertEquals(facadeDelivery + 1, delivery.countDocuments());
                var wrongSlug = externalReader.read("other", edited.bearer());
                assertEquals(ExternalTestFormLandingReader.Status.DENIED, wrongSlug.status());
                assertNull(wrongSlug.view());
                assertEquals(Decision.DENIED, store.readLanding("example", second.bearer(), newLandingOperation()).decision());
                // A disabled current policy denies issuance and every external read immediately.
                assertEquals(Decision.POLICY_UPDATED, store.updatePolicy(orgAdmin, 3L, false, null).decision());
                assertEquals(Decision.DENIED, store.readLanding("example", edited.bearer(), newLandingOperation()).decision());
                assertEquals(Decision.DENIED, store.issueCurrentDraft(orgAdmin, workflow, defaultExpiry).decision());
                assertEquals(Decision.REVOKED, store.revoke(orgAdmin, workflow, edited.metadata().shareId()));
                assertEquals(Decision.POLICY_UPDATED, store.updatePolicy(orgAdmin, 4L, true, null).decision());
                assertEquals(Decision.DENIED, store.readLanding("example", edited.bearer(), newLandingOperation()).decision());

                // The product command must not scan or provision a missing lookup index.
                registrations.dropIndex(FORM_WORKFLOW_ENV_INDEX);
                long grantsBeforeUnavailable = grants.countDocuments();
                assertEquals(Decision.UNAVAILABLE, store.issueCurrentDraft(orgAdmin, workflow, defaultExpiry).decision());
                assertEquals(grantsBeforeUnavailable, grants.countDocuments());

                // Tenant-specific first policy initialization must not affect the original tenant.
                // Promote a synthetic foreign member only to test the exact current tenant role.
                memberships.updateOne(eq("userId", other), set("role", "ORGANIZATION_ADMIN"));
                assertEquals(new PolicyMetadata(false, null, 0L), store.readPolicy(foreign).policy());
                assertEquals(Decision.POLICY_UPDATED, store.updatePolicy(foreign, 0L, true, 7200L).decision());
                var initialized = organizations.find(eq("_id", foreignOrg)).first();
                assertEquals(1L, initialized.getLong("settingsRevision"));
                assertEquals(new Document("enabled", true).append("revision", 1L).append("maximumLifetimeSeconds", 7200L),
                        initialized.get("settings", Document.class).get("testFormExternalShare", Document.class));
                assertEquals(5L, store.readPolicy(orgAdmin).policy().revision());
                // Competing administrative changes at the same expected revision must not
                // overwrite each other, even when Mongo aborts/retries a transaction.
                try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                    var start = new java.util.concurrent.CountDownLatch(1);
                    var left = pool.submit(() -> {
                        start.await();
                        return store.updatePolicy(foreign, 1L, true, 1800L);
                    });
                    var right = pool.submit(() -> {
                        start.await();
                        return store.updatePolicy(foreign, 1L, false, null);
                    });
                    start.countDown();
                    var outcomes = List.of(left.get(30, java.util.concurrent.TimeUnit.SECONDS),
                            right.get(30, java.util.concurrent.TimeUnit.SECONDS));
                    assertEquals(1L, outcomes.stream().filter(outcome -> outcome.decision() == Decision.POLICY_UPDATED).count());
                    var loser = outcomes.stream().filter(outcome -> outcome.decision() != Decision.POLICY_UPDATED)
                            .findFirst().orElseThrow();
                    assertTrue(List.of(Decision.CONFLICT, Decision.UNAVAILABLE).contains(loser.decision()));
                    assertNull(loser.policy());
                }
                assertEquals(2L, store.readPolicy(foreign).policy().revision());
                // Direct fixture corruption is not implicitly repaired or projected as disabled.
                organizations.updateOne(eq("_id", foreignOrg),
                        set("settings.testFormExternalShare", List.of(new Document("enabled", true))));
                assertEquals(Decision.UNAVAILABLE, store.readPolicy(foreign).decision());
                assertEquals(Decision.UNAVAILABLE, store.updatePolicy(foreign, 2L, true, null).decision());
                assertEquals(5L, store.readPolicy(orgAdmin).policy().revision());
                assertEquals(journal.countDocuments(), delivery.countDocuments());
            } finally {
                assertTrue(name.startsWith("wap_qa_test_share_"));
                db.drop();
            }
        }
    }

    private static Document guard(String id) {
        return new Document("_id", id).append("state", "PREPARED").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }
}
