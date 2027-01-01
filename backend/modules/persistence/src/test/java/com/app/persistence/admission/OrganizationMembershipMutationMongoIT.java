package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.OrganizationMembershipMutation.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class OrganizationMembershipMutationMongoIT {
    @Test
    void realMembershipCasRevocationAuditRollbackAndConcurrentLastAdminProtection() throws Exception {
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
            String name = "wap_qa_member_write_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            Instant now = Instant.parse("2027-01-01T11:00:00Z");
            ObjectId orgId = new ObjectId(), foreignOrgId = new ObjectId(), adminA = new ObjectId(),
                    adminB = new ObjectId(), memberC = new ObjectId();
            ObjectId membershipA = new ObjectId(), membershipB = new ObjectId(), membershipC = new ObjectId(),
                    foreignMembership = new ObjectId();
            String org = orgId.toHexString(), foreignOrg = foreignOrgId.toHexString(),
                    hashA = "a".repeat(64), hashB = "b".repeat(64), hashC = "c".repeat(64);
            var contextA = new SourceAuthorityPreparation.BoundContext(adminA, org, hashA);
            var contextB = new SourceAuthorityPreparation.BoundContext(adminB, org, hashB);
            var contextC = new SourceAuthorityPreparation.BoundContext(memberC, org, hashC);
            byte[] key = new byte[32]; // loopback fixture only, never operator key
            var limits = new AdmissionTransactionRunner.Limits(4, 2, Duration.ofSeconds(20));
            var clock = Clock.fixed(now, ZoneOffset.UTC);
            var writer = new OrganizationMembershipMutation(client, name, clock, limits, key);
            var runner = new AdmissionTransactionRunner(client, clock, limits);
            var authority = new SourceAuthorityPreparation(client, name);
            UUID operation = UUID.randomUUID();
            Command promote = new Command(contextA, membershipC, OrganizationRole.MEMBER,
                    Operation.ROLE_CHANGE, OrganizationRole.ORGANIZATION_ADMIN, operation);
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS, CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS, CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        ScopedSourceWriteFence.COLLECTION, AcceptedRootPublication.SCHEMA,
                        AcceptedRootPublication.JOURNAL, AcceptedRootPublication.DELIVERY))
                    db.createCollection(collection);

                var members = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                members.createIndex(new Document("userId", 1).append("organizationId", 1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                Document a = member(membershipA, adminA, org, "ORGANIZATION_ADMIN", now);
                Document b = member(membershipB, adminB, org, "ORGANIZATION_ADMIN", now);
                Document c = member(membershipC, memberC, org, "MEMBER", now);
                Document foreign = member(foreignMembership, memberC, foreignOrg, "MEMBER", now);
                members.insertMany(List.of(a, b, c, foreign));
                var sessions = db.getCollection(CollectionNames.AUTH_SESSIONS);
                sessions.insertMany(List.of(session(hashA, adminA, org, now), session(hashB, adminB, org, now),
                        session(hashC, memberC, org, now)));
                var users = db.getCollection(CollectionNames.USER_ACCOUNTS);
                users.insertMany(List.of(account(adminA), account(adminB), account(memberC)));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertMany(List.of(new Document("_id", orgId),
                        new Document("_id", foreignOrgId)));

                var journal = db.getCollection(AcceptedRootPublication.JOURNAL);
                journal.createIndex(new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1),
                        new IndexOptions().name(AcceptedRootPublication.EVENT_INDEX).unique(true));
                journal.createIndex(new Document("eventId", 1), new IndexOptions().unique(true));
                var delivery = db.getCollection(AcceptedRootPublication.DELIVERY);
                delivery.createIndex(new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1)
                        .append("sinkId", 1), new IndexOptions().name(AcceptedRootPublication.DELIVERY_INDEX).unique(true));
                var schema = db.getCollection(AcceptedRootPublication.SCHEMA);
                schema.insertOne(OrganizationMembershipMutation.schemaMarker());
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertMany(List.of(guard("actor:" + adminA.toHexString()), guard("actor:" + adminB.toHexString()),
                        guard("actor:" + memberC.toHexString()), guard("org:" + org)));

                // No cutover marker or READY source guards: no product mutation.
                assertEquals(Decision.UNAVAILABLE, writer.mutate(promote).decision());
                assertEquals(c, members.find(eq("_id", membershipC)).first());
                assertEquals(0L, journal.countDocuments());
                // Isolated fixture only; implementation has no promotion/provisioning path.
                schema.insertOne(new Document("_id", OrganizationMembershipMutation.CUTOVER_MARKER)
                        .append("state", "READY").append("protocol", 1).append("legacySourceWritesDisabled", true)
                        .append("legacyWritersDrained", true).append("allAffectedWritersCoordinated", true));
                assertEquals(Decision.UNAVAILABLE, writer.mutate(promote).decision());
                guards.updateMany(new Document(), set("state", "READY"));
                guards.updateOne(eq("_id", "actor:" + memberC.toHexString()), set("state", "PREPARED"));
                assertEquals(Decision.UNAVAILABLE, writer.mutate(promote).decision());
                assertEquals(c, members.find(eq("_id", membershipC)).first());
                guards.updateOne(eq("_id", "actor:" + memberC.toHexString()), set("state", "READY"));

                assertEquals(Decision.DENIED, writer.mutate(new Command(contextA, membershipA,
                        OrganizationRole.ORGANIZATION_ADMIN, Operation.REVOKE, null, UUID.randomUUID())).decision());
                assertEquals(Decision.DENIED, writer.mutate(new Command(contextA, foreignMembership,
                        OrganizationRole.MEMBER, Operation.REVOKE, null, UUID.randomUUID())).decision());
                assertEquals(Decision.DENIED, writer.mutate(new Command(contextC, membershipB,
                        OrganizationRole.ORGANIZATION_ADMIN, Operation.REVOKE, null, UUID.randomUUID())).decision());
                assertEquals(Decision.CONFLICT, writer.mutate(new Command(contextA, membershipC,
                        OrganizationRole.ORGANIZATION_ADMIN, Operation.REVOKE, null, UUID.randomUUID())).decision());
                assertEquals(0L, journal.countDocuments());

                var promoted = writer.mutate(promote);
                assertEquals(Decision.ACCEPTED, promoted.decision());
                assertEquals("ORGANIZATION_ADMIN", members.find(eq("_id", membershipC)).first().getString("role"));
                assertEquals(Date.from(now), members.find(eq("_id", membershipC)).first().getDate("createdAt"));
                assertEquals(foreign, members.find(eq("_id", foreignMembership)).first());
                assertEquals(2L, guards.find(eq("_id", "actor:" + adminA.toHexString())).first().getLong("authorityRevision"));
                assertEquals(2L, guards.find(eq("_id", "actor:" + memberC.toHexString())).first().getLong("authorityRevision"));
                assertEquals(2L, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                assertEquals(1L, guards.find(eq("_id", "actor:" + adminB.toHexString())).first().getLong("authorityRevision"));

                Document event = journal.find(eq("_id", promoted.eventId())).first();
                assertEquals("ORGANIZATION_MEMBER_ROLE_CHANGED", event.getString("action"));
                assertEquals("MEMBER", event.getString("previousRole"));
                assertEquals("ORGANIZATION_ADMIN", event.getString("newRole"));
                assertEquals(memberC.toHexString(), event.getString("targetActorRef"));
                assertTrue(event.getString("operationFingerprint").matches("[0-9a-f]{64}"));
                for (String raw : List.of(hashA, hashC, operation.toString(), "private@example.test", "Private Person"))
                    assertFalse(event.toJson().contains(raw));
                assertEquals("PENDING", delivery.find(eq("_id", promoted.eventId())).first().getString("status"));

                var replay = writer.mutate(promote);
                assertEquals(Decision.REPLAYED, replay.decision());
                assertEquals(promoted.eventId(), replay.eventId());
                assertEquals(Decision.CONFLICT, writer.mutate(new Command(contextA, membershipC,
                        OrganizationRole.ORGANIZATION_ADMIN, Operation.REVOKE, null, operation)).decision());
                assertEquals(1L, journal.countDocuments());
                assertEquals(1L, delivery.countDocuments());

                Command revoke = new Command(contextA, membershipC, OrganizationRole.ORGANIZATION_ADMIN,
                        Operation.REVOKE, null, UUID.randomUUID());
                var revoked = writer.mutate(revoke);
                assertEquals(Decision.ACCEPTED, revoked.decision());
                assertNull(members.find(eq("_id", membershipC)).first());
                assertEquals(foreign, members.find(eq("_id", foreignMembership)).first());
                assertNotNull(sessions.find(eq("_id", hashC)).first()); // membership removal is not global session deletion
                assertNotNull(users.find(eq("_id", memberC)).first());
                var authorityResult = runner.run((session, at) -> authority.hasCurrentOrganizationMember(session, contextC, at));
                assertInstanceOf(AdmissionTransactionRunner.Committed.class, authorityResult);
                assertEquals(Boolean.FALSE, ((AdmissionTransactionRunner.Committed<?>) authorityResult).value());
                assertEquals(Decision.DENIED, writer.mutate(new Command(contextC, membershipB,
                        OrganizationRole.ORGANIZATION_ADMIN, Operation.REVOKE, null, UUID.randomUUID())).decision());
                Document removal = journal.find(eq("_id", revoked.eventId())).first();
                assertEquals("ORGANIZATION_MEMBER_REVOKED", removal.getString("action"));
                assertFalse(removal.containsKey("newRole"));
                assertEquals(Decision.REPLAYED, writer.mutate(revoke).decision());
                assertEquals(2L, journal.countDocuments());
                assertEquals(2L, delivery.countDocuments());

                // Force a real late transactional failure after membership
                // change and immutable audit insert; all source/fences must rollback.
                long orgRevision = guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision");
                long bRevision = guards.find(eq("_id", "actor:" + adminB.toHexString())).first().getLong("authorityRevision");
                db.runCommand(new Document("collMod", AcceptedRootPublication.DELIVERY)
                        .append("validator", new Document("sinkId", new Document("$eq", "FIXTURE_REJECT"))));
                var demoteB = new Command(contextA, membershipB, OrganizationRole.ORGANIZATION_ADMIN,
                        Operation.ROLE_CHANGE, OrganizationRole.MEMBER, UUID.randomUUID());
                assertEquals(Decision.UNAVAILABLE, writer.mutate(demoteB).decision());
                assertEquals(b, members.find(eq("_id", membershipB)).first());
                assertEquals(orgRevision, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                assertEquals(bRevision, guards.find(eq("_id", "actor:" + adminB.toHexString())).first().getLong("authorityRevision"));
                assertEquals(2L, journal.countDocuments());
                assertEquals(2L, delivery.countDocuments());
                db.runCommand(new Document("collMod", AcceptedRootPublication.DELIVERY).append("validator", new Document()));

                // Two real current admins race to demote each other. The
                // shared actor+org fence permits at most one accepted operation.
                var demoteA = new Command(contextB, membershipA, OrganizationRole.ORGANIZATION_ADMIN,
                        Operation.ROLE_CHANGE, OrganizationRole.MEMBER, UUID.randomUUID());
                CountDownLatch start = new CountDownLatch(1);
                try (var executor = Executors.newFixedThreadPool(2)) {
                    var left = executor.submit(() -> { start.await(); return writer.mutate(demoteB); });
                    var right = executor.submit(() -> { start.await(); return writer.mutate(demoteA); });
                    start.countDown();
                    var decisions = List.of(left.get(30, TimeUnit.SECONDS).decision(), right.get(30, TimeUnit.SECONDS).decision());
                    assertEquals(1L, decisions.stream().filter(d -> d == Decision.ACCEPTED).count());
                }
                assertEquals(1L, members.countDocuments(and(eq("organizationId", org), eq("role", "ORGANIZATION_ADMIN"))));
                assertEquals(3L, journal.countDocuments());
                assertEquals(3L, delivery.countDocuments());

                // Exercise the public product adapter itself against the same real replica-set.
                // It generates its operation IDs internally; no HTTP/request ID authority is accepted.
                var adapter = new GuardedOrganizationMembershipWriter(client, name, clock, limits, key);
                boolean aSurvives = "ORGANIZATION_ADMIN".equals(members.find(eq("_id", membershipA)).first().getString("role"));
                ObjectId activeAdmin = aSurvives ? adminA : adminB;
                String activeHash = aSurvives ? hashA : hashB;
                ObjectId otherMembership = aSurvives ? membershipB : membershipA;
                assertEquals(GuardedOrganizationMembershipWriter.Status.DENIED,
                        adapter.revoke(activeAdmin, org, activeHash, foreignMembership.toHexString(), OrganizationRole.MEMBER).status());
                var adapterPromotion = adapter.changeRole(activeAdmin, org, activeHash,
                        otherMembership.toHexString(), OrganizationRole.MEMBER, OrganizationRole.ORGANIZATION_ADMIN);
                assertEquals(GuardedOrganizationMembershipWriter.Status.ACCEPTED, adapterPromotion.status());
                assertEquals("ORGANIZATION_MEMBER_ROLE_CHANGED", journal.find(eq("_id", adapterPromotion.eventId())).first().getString("action"));
                var adapterRevocation = adapter.revoke(activeAdmin, org, activeHash,
                        otherMembership.toHexString(), OrganizationRole.ORGANIZATION_ADMIN);
                assertEquals(GuardedOrganizationMembershipWriter.Status.ACCEPTED, adapterRevocation.status());
                assertNull(members.find(eq("_id", otherMembership)).first());
                assertEquals(1L, members.countDocuments(and(eq("organizationId", org), eq("role", "ORGANIZATION_ADMIN"))));
                assertEquals(5L, journal.countDocuments());
                assertEquals(5L, delivery.countDocuments());

                // Revoked requester sessions are not authority even for replay.
                sessions.deleteOne(eq("_id", hashA));
                assertEquals(Decision.DENIED, writer.mutate(promote).decision());
            } finally { db.drop(); }
        }
    }

    private static Document member(ObjectId id, ObjectId user, String org, String role, Instant now) {
        return new Document("_id", id).append("userId", user).append("organizationId", org)
                .append("role", role).append("createdAt", Date.from(now));
    }

    private static Document session(String hash, ObjectId actor, String org, Instant now) {
        return new Document("_id", hash).append("userId", actor).append("activeOrganizationId", org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                .append("expiresAt", Date.from(now.plusSeconds(120)));
    }

    private static Document account(ObjectId id) {
        return new Document("_id", id).append("signInMethod", "OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin", false)
                .append("email", "private@example.test").append("displayName", "Private Person");
    }

    private static Document guard(String scope) {
        return new Document("_id", scope).append("state", "PREPARED").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }
}
