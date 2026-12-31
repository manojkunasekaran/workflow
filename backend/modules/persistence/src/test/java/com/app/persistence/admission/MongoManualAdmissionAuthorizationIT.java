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

class MongoManualAdmissionAuthorizationIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));
    private static final byte[] KEY = new byte[32];
    static { Arrays.fill(KEY,(byte)53); }

    @Test
    void actualSpringMappedAuthorityAndPublishedPinWithoutAmbientOrLegacyFallback() {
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
        try (var client = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name = "wap_qa_manual_source_" + UUID.randomUUID().toString().replace("-","");
            var db = client.getDatabase(name);
            // Actual Spring Data mapping and product entities, not hand-authored source BSON.
            var template = new MongoTemplate(client,name);
            var mapper = new WorkflowVersionSnapshotMapper();
            String orgA = new ObjectId().toHexString();
            String orgB = "qa-string-org";
            String workflow = UUID.randomUUID().toString();
            String otherWorkflow = UUID.randomUUID().toString();
            String legacyWorkflow = new ObjectId().toHexString();
            UserAccount member = user(SignInMethod.OAUTH,false);
            UserAccount admin = user(SignInMethod.OAUTH,false);
            UserAccount platform = user(SignInMethod.OAUTH,true);
            UserAccount demo = user(SignInMethod.DEMO,false);
            try {
                // Dormant source fixture only: baseline has no verified member compound index.
                for (var org : List.of(organization(orgA),organization(orgB))) template.insert(org);
                for (var user : List.of(member,admin,platform,demo)) template.insert(user);
                OrganizationMembership membership = membership(member,orgA,OrganizationRole.MEMBER);
                template.insert(membership);
                template.insert(membership(member,orgB,OrganizationRole.MEMBER));
                template.insert(membership(admin,orgA,OrganizationRole.ORGANIZATION_ADMIN));
                template.insert(membership(demo,orgA,OrganizationRole.MEMBER));

                var definition = definition(workflow,orgA,130);
                var other = definition(otherWorkflow,orgB,3);
                var legacy = definition(legacyWorkflow,orgA,1);
                template.insert(definition);
                template.insert(other);
                template.insert(legacy);
                var v130 = snapshot(mapper,definition,130,WorkflowVersionSnapshotType.PUBLISHED,member);
                template.insert(snapshot(mapper,definition,129,WorkflowVersionSnapshotType.PUBLISHED,member));
                template.insert(v130);
                template.insert(snapshot(mapper,definition,131,WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP,member));
                template.insert(snapshot(mapper,other,3,WorkflowVersionSnapshotType.PUBLISHED,member));
                template.insert(snapshot(mapper,legacy,1,WorkflowVersionSnapshotType.PUBLISHED,member));

                var orgs = db.getCollection(CollectionNames.ORGANIZATIONS);
                var users = db.getCollection(CollectionNames.USER_ACCOUNTS);
                var members = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                assertNotNull(orgs.find(eq("_id",new ObjectId(orgA))).first());
                assertNull(orgs.find(eq("_id",orgA)).first());
                assertNotNull(orgs.find(eq("_id",orgB)).first());
                assertEquals(member.getId(),users.find(eq("_id",member.getId())).first().get("_id"));
                Document mappedMember = members.find(eq("_id",membership.getId())).first();
                assertEquals(member.getId(),mappedMember.get("userId"));
                assertEquals(orgA,mappedMember.get("organizationId"));
                assertEquals("MEMBER",mappedMember.get("role"));
                assertNotNull(definitions.find(eq("_id",new ObjectId(legacyWorkflow))).first());
                assertNull(definitions.find(eq("_id",legacyWorkflow)).first());
                Document mapped = definitions.find(eq("_id",workflow)).first();
                assertEquals(orgA,mapped.get("organizationId"));
                assertEquals("PUBLISHED",mapped.get("status"));
                assertEquals(Integer.valueOf(130),mapped.get("publishedVersion"));
                Document mappedVersion = versions.find(eq("_id",v130.getId())).first();
                assertEquals(workflow,mappedVersion.get("workflowDefinitionId"));
                assertEquals(orgA,mappedVersion.get("organizationId"));
                assertEquals(Integer.valueOf(130),mappedVersion.get("version"));
                assertEquals("PUBLISHED",mappedVersion.get("snapshotType"));

                versions.createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                assertTrue(open(client,db,member,orgA).isEmpty());
                members.createIndex(memberKeys(),new IndexOptions().name(MEMBER_INDEX));
                assertTrue(open(client,db,member,orgA).isEmpty());
                members.dropIndex(MEMBER_INDEX);
                members.createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));

                var store = store(client,db,member,orgA);
                store.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertMany(List.of(guard(orgA),guard(orgB)));

                var original = store.admit(command(member,orgA,workflow,null,"first"));
                assertEquals(ACCEPTED,original.decision());
                assertEquals(Integer.valueOf(130),original.version());
                assertEquals(ACCEPTED,store.admit(command(member,orgA,workflow,130,"explicit")).decision());
                WorkflowExecution mappedRoot = template.findById(original.rootId(),WorkflowExecution.class);
                assertNotNull(mappedRoot);
                assertEquals(workflow,mappedRoot.getWorkflowId());
                assertEquals(workflow,mappedRoot.getWorkflowDefinitionId());
                assertEquals(orgA,mappedRoot.getOrganizationId());
                assertEquals(Integer.valueOf(130),mappedRoot.getWorkflowVersion());
                assertEquals(member.getId().toHexString(),mappedRoot.getCreatedBy());
                deny(store.admit(command(member,orgA,workflow,129,"old-pin")));
                deny(store.admit(command(member,orgA,workflow,131,"backup-pin")));
                deny(store.admit(command(member,orgA,otherWorkflow,null,"foreign-workflow")));
                deny(store.admit(command(member,orgB,otherWorkflow,null,"forged-org"))); // actual member of both but bound to A
                deny(store.admit(command(admin,orgA,workflow,null,"forged-actor")));
                deny(store(client,db,platform,orgA).admit(command(platform,orgA,workflow,null,"platform-no-membership")));
                deny(store(client,db,demo,orgA).admit(command(demo,orgA,workflow,null,"demo-not-production")));

                var def = eq("_id",workflow);
                var snap = eq("_id",v130.getId());
                var membershipId = eq("_id",membership.getId());
                // Actual source scalar types and scope must match; numeric equality alone is insufficient.
                definitions.updateOne(def,set("publishedVersion",130L));
                deny(store.admit(command(member,orgA,workflow,null,"bad-pointer-type")));
                definitions.updateOne(def,set("publishedVersion",130));
                versions.updateOne(snap,set("version",130L));
                deny(store.admit(command(member,orgA,workflow,null,"bad-version-type")));
                versions.updateOne(snap,set("version",130));
                versions.updateOne(snap,set("snapshotType","PRE_RESTORE_BACKUP"));
                deny(store.admit(command(member,orgA,workflow,null,"bad-snapshot-kind")));
                versions.updateOne(snap,set("snapshotType","PUBLISHED"));
                versions.updateOne(snap,set("organizationId",List.of(orgA,orgB)));
                deny(store.admit(command(member,orgA,workflow,null,"bad-version-tenant")));
                versions.updateOne(snap,set("organizationId",orgA));
                definitions.updateOne(def,set("organizationId",List.of(orgA,orgB)));
                deny(store.admit(command(member,orgA,workflow,null,"bad-definition-tenant")));
                definitions.updateOne(def,set("organizationId",orgA));
                members.updateOne(membershipId,set("role","UNKNOWN"));
                deny(store.admit(command(member,orgA,workflow,null,"bad-role")));
                members.updateOne(membershipId,set("role","MEMBER"));
                users.updateOne(eq("_id",member.getId()),set("signInMethod","UNKNOWN"));
                deny(store.admit(command(member,orgA,workflow,null,"bad-account-kind")));
                users.updateOne(eq("_id",member.getId()),set("signInMethod","OAUTH"));

                orgs.insertOne(new Document("_id",orgA)); // wrong String alias of Spring ObjectId tenant
                deny(store.admit(command(member,orgA,workflow,null,"ambiguous-org")));
                orgs.deleteOne(eq("_id",orgA));
                users.insertOne(new Document("_id",member.getId().toHexString()).append("signInMethod","OAUTH"));
                deny(store.admit(command(member,orgA,workflow,null,"ambiguous-account")));
                users.deleteOne(eq("_id",member.getId().toHexString()));
                assertEquals(ACCEPTED,store.admit(command(member,orgA,legacyWorkflow,null,"legacy-mapped")).decision());
                definitions.insertOne(new Document("_id",legacyWorkflow).append("organizationId",orgA)
                        .append("status","PUBLISHED").append("publishedVersion",1));
                deny(store.admit(command(member,orgA,legacyWorkflow,null,"ambiguous-definition")));
                definitions.deleteOne(eq("_id",legacyWorkflow));
                assertEquals(ACCEPTED,store(client,db,admin,orgA).admit(command(admin,orgA,workflow,null,"org-admin")).decision());
                System.out.println("PASS: actual Spring ObjectId/String id and enum/Int32 mapping; verified OAUTH tenant member/admin current published pin; foreign/forged/platform fallback/demo/malformed/ambiguous denied");

                // New run while unpublished is refused; immutable previously accepted v130 replay is not current pointer resolution.
                definitions.updateOne(def,combine(set("status","DRAFT"),unset("publishedVersion")));
                deny(store.admit(command(member,orgA,workflow,null,"unpublished")));
                replay(store.admit(command(member,orgA,workflow,null,"first")),original);
                definition.setPublishedVersion(132);
                template.insert(snapshot(mapper,definition,132,WorkflowVersionSnapshotType.PUBLISHED,member));
                definitions.updateOne(def,combine(set("status","PUBLISHED"),set("publishedVersion",132)));
                replay(store.admit(command(member,orgA,workflow,null,"first")),original);
                assertEquals(CONFLICT,store.admit(command(member,orgA,workflow,132,"first")).decision());
                var latest = store.admit(command(member,orgA,workflow,null,"latest"));
                assertEquals(ACCEPTED,latest.decision());
                assertEquals(Integer.valueOf(132),latest.version());

                Document accepted = db.getCollection(ADMISSIONS).find(eq("rootExecutionId",original.rootId())).first();
                assertNotNull(accepted);
                var ledgerId = eq("_id",accepted.getString("_id"));
                var rootId = eq("_id",original.rootId());
                db.getCollection(ADMISSIONS).updateOne(ledgerId,set("actorRef",List.of(member.getId().toHexString(),admin.getId().toHexString())));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                db.getCollection(ADMISSIONS).updateOne(ledgerId,set("actorRef",member.getId().toHexString()));
                db.getCollection(ROOTS).updateOne(rootId,set("organizationId",List.of(orgA,orgB)));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                db.getCollection(ROOTS).updateOne(rootId,set("organizationId",orgA));
                db.getCollection(ROOTS).updateOne(rootId,set("admissionId",List.of(accepted.getString("_id"),"foreign")));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                db.getCollection(ROOTS).updateOne(rootId,set("admissionId",accepted.getString("_id")));
                db.getCollection(ROOTS).updateOne(rootId,set("workflowVersion",130L));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                db.getCollection(ROOTS).updateOne(rootId,set("workflowVersion",130));
                db.getCollection(ROOTS).updateOne(rootId,set("createdBy",admin.getId().toHexString()));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                db.getCollection(ROOTS).updateOne(rootId,set("createdBy",member.getId().toHexString()));
                versions.updateOne(snap,set("snapshotType","PRE_RESTORE_BACKUP"));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                versions.updateOne(snap,set("snapshotType","PUBLISHED"));
                definitions.updateOne(def,set("organizationId",orgB));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                definitions.updateOne(def,set("organizationId",orgA));
                definitions.deleteOne(def);
                deny(store.admit(command(member,orgA,workflow,null,"first"))); // no verified resource after delete
                template.insert(definition);
                members.deleteOne(membershipId);
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                deny(store.admit(command(member,orgA,workflow,null,"revoked-new")));
                template.insert(membership);
                users.deleteOne(eq("_id",member.getId()));
                deny(store.admit(command(member,orgA,workflow,null,"first")));
                template.insert(member);
                replay(store.admit(command(member,orgA,workflow,null,"first")),original);
                assertEquals(5L,db.getCollection(ADMISSIONS).countDocuments(eq("organizationId",orgA)));
                assertEquals(0L,db.getCollection(ADMISSIONS).countDocuments(eq("organizationId",orgB)));
                assertEquals(5L,db.getCollection(GUARDS).find(eq("_id",orgA)).first().getLong("admissionSequence"));
                for (String collection : List.of(ROOTS,OUTBOX,JOURNAL))
                    assertEquals(5L,db.getCollection(collection).countDocuments(eq("organizationId",orgA)));
                assertEquals(2L,db.getCollection(USAGE).countDocuments(eq("scopeId",orgA)));
                for (Document bucket : db.getCollection(USAGE).find(eq("scopeId",orgA)))
                    assertEquals(5L,bucket.getLong("count"));
                System.out.println("PASS: historical published replay survives unpublish and newer pin without new charge; malformed ledger/root, missing/deleted/foreign snapshot, revoked member/account deny");

                versions.dropIndex(VERSION_INDEX);
                assertTrue(open(client,db,member,orgA).isEmpty());
                assertEquals(UNAVAILABLE,store.admit(command(member,orgA,workflow,null,"index-dropped")).decision());
                versions.createIndex(versionKeys(),new IndexOptions().unique(true).name(VERSION_INDEX));
                members.dropIndex(MEMBER_INDEX);
                assertTrue(open(client,db,member,orgA).isEmpty());
                members.createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX)
                        .partialFilterExpression(eq("role","MEMBER")));
                assertTrue(open(client,db,member,orgA).isEmpty());
                members.dropIndex(MEMBER_INDEX);
                members.createIndex(memberKeys(),new IndexOptions().unique(true).name(MEMBER_INDEX));
                assertTrue(open(client,db,member,orgA).isPresent());
                assertEquals(5L,db.getCollection(ADMISSIONS).countDocuments());
                System.out.println("PASS: missing/nonunique/partial authority indexes fail readiness; dropped version index fails closed on existing adapter");
            } finally {
                db.drop();
            }
        }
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
    private static Document guard(String org) {
        return new Document("_id",org).append("state","ACTIVE").append("revision",1L).append("zone","UTC")
                .append("daily",100L).append("monthly",100L).append("testDaily",0L).append("testMonthly",0L)
                .append("admissionSequence",0L);
    }
    private static java.util.Optional<MongoManualAdmissionAuthorization> open(
            MongoClient client,MongoDatabase db,UserAccount actor,String org) {
        return openVerified(client,db.getName(),new VerifiedActor(actor.getId(),org),Duration.ofSeconds(5));
    }
    private static ManualAdmissionStore store(MongoClient client,MongoDatabase db,UserAccount actor,String org) {
        return new ManualAdmissionStore(client,db.getName(),CLOCK,LIMITS,KEY,open(client,db,actor,org).orElseThrow());
    }
    private static Command command(UserAccount user,String org,String definition,Integer version,String key) {
        return new Command(org,user.getId().toHexString(),definition,version,key);
    }
    private static void deny(Outcome outcome) {
        assertEquals(DENIED,outcome.decision());
        assertNull(outcome.rootId());
        assertNull(outcome.version());
    }
    private static void replay(Outcome actual,Outcome original) {
        assertEquals(REPLAYED,actual.decision());
        assertEquals(original.rootId(),actual.rootId());
        assertEquals(original.version(),actual.version());
    }
}
