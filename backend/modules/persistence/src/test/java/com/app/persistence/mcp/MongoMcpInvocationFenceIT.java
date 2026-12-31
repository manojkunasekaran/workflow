package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.entity.Organization;
import com.app.common.entity.UserAccount;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.app.common.model.mcp.McpTenantInvocation;
import com.app.common.model.trigger.*;
import com.app.common.model.variable.VariableType;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.event.CommandFailedEvent;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.event.CommandSucceededEvent;
import com.mongodb.event.CommandListener;
import org.bson.Document;
import org.bson.types.ObjectId;
import com.app.persistence.admission.AdmissionTransactionRunner;
import com.app.persistence.admission.ManualAdmissionStore;
import com.app.persistence.admission.McpAdmissionStore;
import com.app.persistence.admission.MongoManualAdmissionAuthorization;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;


import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.app.persistence.mcp.MongoMcpTenantCatalog.*;
import static com.app.persistence.mcp.MongoMcpCredentialStore.*;
import static com.app.persistence.mcp.MongoMcpInvocationFence.FENCE_READY;
import static com.app.persistence.mcp.MongoMcpInvocationFence.SNAPSHOT;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class MongoMcpInvocationFenceIT {
    private static final Instant NOW = Instant.parse("2026-12-31T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW,ZoneOffset.UTC);

    private static final String INV_FENCE = MongoMcpInvocationFence.FENCE;
    @Test void freshTransactionFenceConflictRollbackAndTenantIsolation() {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port); assertTrue(number > 0 && number <= 65535);
        // Assert actual server write conflicts, not merely a generic denial from a stale read.
        // Count only the numeric code for synthetic UPDATE commands; never retain command/body.
        AtomicInteger conflicts = new AtomicInteger();
        var settings = MongoClientSettings.builder().applyConnectionString(new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000"))
                .addCommandListener(new CommandListener() {
                    @Override public void commandFailed(CommandFailedEvent event) {
                        if ("update".equals(event.getCommandName())
                                && event.getThrowable() instanceof MongoException failure && failure.getCode() == 112)
                            conflicts.incrementAndGet();
                    }
                }).build();
        try (MongoClient client = MongoClients.create(settings)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            MongoDatabase db = client.getDatabase("wap_qa_mcp_fence_" + UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String c : List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY,ACTIVE,READY,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS))
                    db.createCollection(c);
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("workflowDefinitionId",1),unique(WORKFLOW_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(
                        new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));
                for (String org : List.of("org-a","org-b")) {
                    seedAuthority(db,org);
                    db.getCollection(READY).insertOne(new Document("_id",org).append("schemaVersion",1)
                            .append("ready",true).append(FENCE_READY,true).append(INV_FENCE,0L));
                }
                MongoTemplate template = new MongoTemplate(client,db.getName());
                String wfA=seedTool(db,template,"org-a","shared",2);
                String wfB=seedTool(db,template,"org-b","shared",7);
                var issuer = new MongoMcpCredentialStore(client,db,CLOCK,Duration.ofDays(1));
                Admin adminA = new Admin("org-a","admin",5), adminB = new Admin("org-b","admin",5);
                Result a=issuer.issue(new Issue(adminA,"op-a","cred-a","subject",Set.of(Scope.INVOKE),Duration.ofHours(1)));
                Result b=issuer.issue(new Issue(adminB,"op-b","cred-b","subject",Set.of(Scope.INVOKE),Duration.ofHours(1)));
                Result discover=issuer.issue(new Issue(adminA,"op-discover","cred-discover","subject",Set.of(Scope.DISCOVER),Duration.ofHours(1)));
                assertEquals(Decision.ISSUED,a.decision()); assertEquals(Decision.ISSUED,b.decision());
                assertEquals(Decision.ISSUED,discover.decision());
                String digestA=McpServicePrincipalVerifier.digestForLookup(a.token()).orElseThrow();
                String digestB=McpServicePrincipalVerifier.digestForLookup(b.token()).orElseThrow();

                // Test-only explicit migration provisioning. The real dormant issuer and
                // authoritative catalog do not yet provision invocation fence metadata.
                for (String name : List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,ACTIVE,CollectionNames.WORKFLOW_DEFINITIONS))
                    db.getCollection(name).updateMany(new Document(),set(INV_FENCE,0L));
                MongoMcpInvocationFence fence = new MongoMcpInvocationFence(client,db,CLOCK);

                try (ClientSession s = client.startSession()) {
                    assertThrows(IllegalStateException.class,()->fence.verifyAndFence(s,a.token(),"shared"));
                }
                try (ClientSession s = client.startSession()) {
                    s.startTransaction(TransactionOptions.builder().readConcern(ReadConcern.LOCAL)
                            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).readPreference(ReadPreference.primary()).build());
                    deny(fence,s,a.token(),"shared");
                }
                try (ClientSession s = tx(client)) {
                    var proof = fence.verifyAndFence(s,a.token(),"shared");
                    assertEquals("org-a",proof.principal().organizationId());
                    assertEquals("cred-a",proof.principal().credentialId());
                    assertEquals(wfA,proof.workflow()); assertEquals(2,proof.pin());
                    assertFalse(proof.toString().contains("cred-a"));
                    // Roll back a successful proof in the caller's transaction.
                    s.abortTransaction();
                }
                assertCounters(db,"org-a","cred-a",digestA,wfA,0L);
                assertCounters(db,"org-b","cred-b",digestB,wfB,0L);

                // Commit proof-only counters in this isolated fixture, never production.
                try (ClientSession s = tx(client)) {
                    fence.verifyAndFence(s,a.token(),"shared");
                    s.commitTransaction();
                }
                assertCounters(db,"org-a","cred-a",digestA,wfA,1L);
                assertCounters(db,"org-b","cred-b",digestB,wfB,0L);

                for (String name : List.of("Shared","unknown","../invalid")) {
                    try (ClientSession s = tx(client)) { deny(fence,s,a.token(),name); }
                }
                try (ClientSession s = tx(client)) { deny(fence,s,discover.token(),"shared"); }
                assertCounters(db,"org-a","cred-a",digestA,wfA,1L);

                // A missing late counter aborts every earlier authority counter update.
                var defs = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                defs.updateOne(eq("_id",wfA),com.mongodb.client.model.Updates.unset(INV_FENCE));
                try (ClientSession s = tx(client)) { deny(fence,s,a.token(),"shared"); }
                defs.updateOne(eq("_id",wfA),set(INV_FENCE,1L));
                assertCounters(db,"org-a","cred-a",digestA,wfA,1L);
                db.getCollection(READY).updateOne(eq("_id","org-a"),set(FENCE_READY,false));
                try (ClientSession s = tx(client)) { deny(fence,s,a.token(),"shared"); }
                db.getCollection(READY).updateOne(eq("_id","org-a"),set(FENCE_READY,true));
                assertCounters(db,"org-a","cred-a",digestA,wfA,1L);

                // Snapshot sees initially valid authority, then a REAL issuer revoke commits
                // in another transaction BEFORE our fence attempts to write stale rows.
                try (ClientSession s = tx(client)) {
                    assertEquals(false,db.getCollection(TOKENS).find(s,eq("_id",digestA)).first().getBoolean("revoked"));
                    assertEquals(Decision.REVOKED,issuer.revoke(new Revoke(adminA,"revoke-a","cred-a",1)).decision());
                    assertEquals(Boolean.FALSE,db.getCollection(TOKENS).find(s,eq("_id",digestA)).first().getBoolean("revoked"));
                    int before = conflicts.get();
                    deny(fence,s,a.token(),"shared");
                    assertEquals(before+1,conflicts.get(),"server WriteConflict on stale authority CAS");
                }
                assertTrue(db.getCollection(TOKENS).find(eq("_id",digestA)).first().getBoolean("revoked"));
                assertCounters(db,"org-a","cred-a",digestA,wfA,1L);
                try (ClientSession s = tx(client)) { deny(fence,s,a.token(),"shared"); }

                // Staged coherent republish: insert new immutable snapshot, change active
                // registration and current definition pointer in another transaction.
                try (ClientSession s = tx(client)) {
                    assertEquals(7,defs.find(s,eq("_id",wfB)).first().getInteger("publishedVersion"));
                    var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                    Document old=versions.find(eq("workflowDefinitionId",wfB)).first();
                    Document next=new Document(old);
                    next.put("_id",UUID.randomUUID().toString());
                    next.put("version",8);
                    try (ClientSession publish = tx(client)) {
                        versions.insertOne(publish,next);
                        defs.updateOne(publish,eq("_id",wfB),set("publishedVersion",8));
                        db.getCollection(ACTIVE).updateOne(publish,eq("workflowDefinitionId",wfB),set("pinnedVersion",8));
                        publish.commitTransaction();
                    }
                    assertEquals(7,defs.find(s,eq("_id",wfB)).first().getInteger("publishedVersion"));
                    int before = conflicts.get();
                    deny(fence,s,b.token(),"shared"); // stale pin snapshot cannot commit
                    assertEquals(before+1,conflicts.get(),"server WriteConflict on stale publication CAS");
                }
                assertCounters(db,"org-b","cred-b",digestB,wfB,0L);
                assertEquals(8,defs.find(eq("_id",wfB)).first().getInteger("publishedVersion"));
                try (ClientSession s = tx(client)) {
                    var proof=fence.verifyAndFence(s,b.token(),"shared");
                    assertEquals(wfB,proof.workflow()); assertEquals(8,proof.pin());
                    s.commitTransaction();
                }
                assertCounters(db,"org-b","cred-b",digestB,wfB,1L);
                assertCounters(db,"org-a","cred-a",digestA,wfA,1L);
                // No immutable version is modified by proof; only republish inserted a new version.
                var versionRows=db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                assertEquals(3,versionRows.countDocuments());
                assertEquals(0,versionRows.countDocuments(com.mongodb.client.model.Filters.exists(INV_FENCE)));
                // Only three issuance and one revocation audit event. No root/charge/dispatch.
                assertEquals(4,db.getCollection(JOURNAL).countDocuments());
                assertEquals(4,db.getCollection(DELIVERY).countDocuments());
                System.out.println("PASS: same-snapshot issued INVOKE fence, caller rollback, two actual server WriteConflict codes on stale revoke/republish CAS, fresh exact pin, tenant isolation");
            } finally { db.drop(); }
        }
    }

    @Test void servicePrincipalCannotBecomeManualUserEvenWithObjectIdShapedSubject() {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port); assertTrue(number > 0 && number <= 65535);
        try (MongoClient client = MongoClients.create("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000")) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            MongoDatabase db = client.getDatabase("wap_qa_mcp_manual_" + UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String c : List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY,ACTIVE,READY,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,
                        CollectionNames.USER_ACCOUNTS,CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.ORGANIZATIONS,CollectionNames.WORKFLOW_EXECUTIONS,
                        "execution_admissions","execution_usage_buckets","execution_dispatch_outbox","execution_policy_guards"))
                    db.createCollection(c);
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("workflowDefinitionId",1),unique(WORKFLOW_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(
                        new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(
                        new Document("userId",1).append("organizationId",1),unique("manual_admission_member_org_unique"));
                String org="org-service";
                ObjectId attemptedUserId=new ObjectId();
                String subject=attemptedUserId.toHexString();
                seedAuthority(db,org);
                db.getCollection(SUBJECTS).insertOne(new Document("_id",org+":"+subject).append("schemaVersion",1)
                        .append("organizationId",org).append("subjectId",subject).append("revision",3L)
                        .append("enabled",true).append(FENCE,0L).append(INV_FENCE,0L).append("scopes",List.of("INVOKE")));
                db.getCollection(READY).insertOne(new Document("_id",org).append("schemaVersion",1)
                        .append("ready",true).append(FENCE_READY,true).append(INV_FENCE,0L));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id",org));
                String workflow=seedTool(db,new MongoTemplate(client,db.getName()),org,"shared",2);
                var issuer=new MongoMcpCredentialStore(client,db,CLOCK,Duration.ofDays(1));
                Result issued=issuer.issue(new Issue(new Admin(org,"admin",5),"issue-service","cred-service",subject,
                        Set.of(Scope.INVOKE),Duration.ofHours(1)));
                assertEquals(Decision.ISSUED,issued.decision());
                for (String name : List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,ACTIVE,CollectionNames.WORKFLOW_DEFINITIONS))
                    db.getCollection(name).updateMany(new Document(),set(INV_FENCE,0L));
                db.getCollection("execution_policy_guards").insertOne(new Document("_id",org).append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",1L).append("monthly",1L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                var fence=new MongoMcpInvocationFence(client,db,CLOCK);
                String digest=McpServicePrincipalVerifier.digestForLookup(issued.token()).orElseThrow();
                try (ClientSession s=tx(client)) {
                    var proof=fence.verifyAndFence(s,issued.token(),"shared");
                    assertEquals(org,proof.principal().organizationId());
                    assertEquals(subject,proof.principal().subjectId());
                    assertEquals("cred-service",proof.principal().credentialId());
                    assertEquals(workflow,proof.workflow()); assertEquals(2,proof.pin());
                    // Proof-only transaction MUST be aborted; it cannot confer manual identity.
                    s.abortTransaction();
                }
                // Deliberately adversarial fixture: constructing a syntactically valid manual actor
                // from a service subject is not legitimate ingress. True mapped account/membership
                // authorization must still deny, despite a recent valid scoped MCP proof and cap.
                var auth=MongoManualAdmissionAuthorization.openVerified(client,db.getName(),
                        new MongoManualAdmissionAuthorization.VerifiedActor(attemptedUserId,org),Duration.ofSeconds(2)).orElseThrow();
                byte[] fixtureKey=new byte[32]; Arrays.fill(fixtureKey,(byte)53);
                var store=new ManualAdmissionStore(client,db.getName(),CLOCK,
                        new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(5)),fixtureKey,auth);
                var cmd=new ManualAdmissionStore.Command(org,subject,workflow,2,"synthetic-key");
                for (int i=0;i<2;i++) {
                    var result=store.admit(cmd);
                    assertEquals(ManualAdmissionStore.Decision.DENIED,result.decision());
                    assertNull(result.rootId()); assertNull(result.version());
                }
                assertEquals(0L,db.getCollection(CollectionNames.USER_ACCOUNTS).countDocuments());
                assertEquals(0L,db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).countDocuments());
                assertEquals(0L,db.getCollection("execution_policy_guards").find(eq("_id",org)).first().getLong("admissionSequence"));
                for (String name : List.of(CollectionNames.WORKFLOW_EXECUTIONS,"execution_admissions","execution_usage_buckets",
                        "execution_dispatch_outbox")) assertEquals(0L,db.getCollection(name).countDocuments());
                for (String name : List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,READY,ACTIVE,CollectionNames.WORKFLOW_DEFINITIONS))
                    assertEquals(0L,db.getCollection(name).countDocuments(com.mongodb.client.model.Filters.ne(INV_FENCE,0L)));
                assertNotNull(db.getCollection(TOKENS).find(eq("_id",digest)).first());
                assertEquals(1L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(1L,db.getCollection(DELIVERY).countDocuments());
                System.out.println("PASS: valid scoped service proof is not a manual user; no root, quota, dispatch or admission audit on two denials");

                // Fixture-only explicit unique indexes; no production provisioning.
                db.getCollection("execution_admissions").createIndex(new Document("rootExecutionId",1),unique("qa_root_unique"));
                db.getCollection("execution_usage_buckets").createIndex(new Document("scopeType",1).append("scopeId",1)
                        .append("pool",1).append("metric",1).append("zone",1).append("windowStartUtc",1).append("windowEndUtc",1),unique("qa_usage_unique"));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("operationEventKey",1),unique("qa_event_operation_unique"));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),unique("qa_event_id_unique"));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),unique("qa_delivery_unique"));
                db.getCollection("execution_dispatch_outbox").createIndex(new Document("executionId",1).append("wakeGeneration",1),unique("qa_dispatch_unique"));
                var mcp=new McpAdmissionStore(client,db.getName(),CLOCK,
                        new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(5)),fixtureKey);
                var request=new McpAdmissionStore.Request(issued.token(),"shared","synthetic-key");
                assertFalse(request.toString().contains(issued.token()));
                var accepted=mcp.admit(request);
                assertEquals(McpAdmissionStore.Status.ACCEPTED,accepted.status());
                assertEquals(2,accepted.version()); assertNotNull(accepted.rootId());
                var root=db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).find(eq("_id",accepted.rootId())).first();
                assertEquals("MCP",root.get("triggeredBy")); assertEquals("mcp:cred-service",root.get("createdBy"));
                assertEquals(subject,root.get("mcpSubjectId")); assertEquals("QUEUED",root.get("status"));
                var ledger=db.getCollection("execution_admissions").find(eq("rootExecutionId",accepted.rootId())).first();
                assertEquals("MCP_EMPTY_V1",ledger.get("originNamespace")); assertEquals("cred-service",ledger.get("actorRef"));
                assertEquals("shared",ledger.get("mcpToolName")); assertEquals(root.get("admissionId"),ledger.get("_id"));
                assertFalse(ledger.toJson().contains(issued.token())); assertFalse(root.toJson().contains(issued.token()));
                Document audit=db.getCollection(JOURNAL).find(eq("action","ROOT_ADMISSION")).first();
                assertEquals("SERVICE_PRINCIPAL",audit.get("actorKind")); assertEquals("MCP",audit.get("source"));
                assertEquals("cred-service",audit.get("actorRef")); assertEquals(subject,audit.get("mcpSubjectId"));
                assertEquals(accepted.rootId(),audit.get("resourceId"));
                assertEquals(1L,db.getCollection(DELIVERY).countDocuments(eq("eventId",audit.get("eventId"))));
                assertEquals(1L,db.getCollection("execution_dispatch_outbox").countDocuments(eq("executionId",accepted.rootId())));
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);
                // Replay is freshly fenced but rolls back those counters and performs no new charge.
                var replay=mcp.admit(request);
                assertEquals(McpAdmissionStore.Status.REPLAYED,replay.status());
                assertEquals(accepted.rootId(),replay.rootId()); assertEquals(accepted.version(),replay.version());
                assertEquals(McpAdmissionStore.Status.DAILY_QUOTA,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"shared","second")).status());
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"unknown","second")).status());
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);

                // Real late journal validator aborts root, ledger, both quota buckets, fence writes and outbox.
                db.getCollection("execution_policy_guards").updateOne(eq("_id",org),
                        com.mongodb.client.model.Updates.combine(set("daily",2L),set("monthly",2L),set("revision",2L)));
                db.runCommand(new Document("collMod",JOURNAL).append("validator",
                        new Document("action",new Document("$ne","ROOT_ADMISSION"))).append("validationLevel","strict")
                        .append("validationAction","error"));
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"shared","second")).status());
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));

                // Newly published actual mapped required-input snapshot is a valid catalog tool,
                // but cannot be invoked by this empty-input coordinator. No raw parameter is loaded.
                var required=new WorkflowDefinition.WorkflowInput();
                required.setName("syntheticRequired"); required.setType(VariableType.STRING); required.setRequired(true);
                MongoTemplate template=new MongoTemplate(client,db.getName());
                var newVersion=WorkflowVersion.builder().id(UUID.randomUUID().toString()).organizationId(org)
                        .workflowDefinitionId(workflow).version(3).snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                        .inputs(List.of(required)).trigger(TriggerConfig.builder().type(TriggerType.MCP)
                                .mcp(McpTriggerConfig.builder().toolName("shared").active(true).build()).build()).build();
                Document requiredBson=new Document();
                template.getConverter().write(newVersion,requiredBson);
                republish(client,db,workflow,3,requiredBson);
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"shared","second")).status());
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);
                // No empty contract may be inferred from missing inputs or a task-output response.
                Document missing=new Document(requiredBson); missing.put("_id",UUID.randomUUID().toString());
                missing.put("version",4); missing.remove("inputs");
                republish(client,db,workflow,4,missing);
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"shared","second")).status());
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);
                newVersion.setId(UUID.randomUUID().toString()); newVersion.setVersion(5);
                newVersion.setInputs(List.of());
                newVersion.getTrigger().getMcp().setResponseMode(McpResponseMode.TASK_OUTPUT);
                Document taskOutput=new Document(); template.getConverter().write(newVersion,taskOutput);
                republish(client,db,workflow,5,taskOutput);
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"shared","second")).status());
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);
                // Coherent fixture republish returns to exact empty EXECUTION_ID contract. Old key
                // conflicts instead of running new pin; fresh key can accept only the new pin.
                newVersion.setId(UUID.randomUUID().toString()); newVersion.setVersion(6);
                newVersion.getTrigger().getMcp().setResponseMode(McpResponseMode.EXECUTION_ID);
                Document next=new Document(); template.getConverter().write(newVersion,next);
                republish(client,db,workflow,6,next);
                var conflict=mcp.admit(request);
                assertEquals(McpAdmissionStore.Status.CONFLICT,conflict.status()); assertNull(conflict.rootId());
                assertMcpAdmissionState(db,org,subject,digest,workflow,1L,2L);
                var second=mcp.admit(new McpAdmissionStore.Request(issued.token(),"shared","second"));
                assertEquals(McpAdmissionStore.Status.ACCEPTED,second.status()); assertEquals(6,second.version());
                assertNotEquals(accepted.rootId(),second.rootId());
                assertMcpAdmissionState(db,org,subject,digest,workflow,2L,3L);
                assertEquals(Decision.REVOKED,issuer.revoke(new Revoke(new Admin(org,"admin",5),"revoke-service","cred-service",1)).decision());
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(request).status());
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,mcp.admit(
                        new McpAdmissionStore.Request(issued.token(),"shared","second")).status());
                assertMcpAdmissionState(db,org,subject,digest,workflow,2L,4L);
                System.out.println("PASS: same-session scoped MCP new roots, exact once quota/journal/dispatch, rollback on replay/cap/required or absent inputs/TASK_OUTPUT/republish conflict/late validator, revoked replay denied");
            } finally { db.drop(); }
        }
    }

    @Test void forcedConcurrentScopedAdmissionAndStaleFullStoreTransactions() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int number=Integer.parseInt(port); assertTrue(number>0 && number<=65535);
        String uri="mongodb://127.0.0.1:"+number
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000";
        try (MongoClient fixture=MongoClients.create(uri)) {
            Document hello=fixture.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            MongoDatabase db=fixture.getDatabase("wap_qa_mcp_races_"+UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String c : List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY,ACTIVE,READY,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,
                        CollectionNames.USER_ACCOUNTS,CollectionNames.ORGANIZATION_MEMBERSHIPS,CollectionNames.ORGANIZATIONS,
                        CollectionNames.WORKFLOW_EXECUTIONS,"execution_admissions","execution_usage_buckets",
                        "execution_dispatch_outbox","execution_policy_guards")) db.createCollection(c);
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("workflowDefinitionId",1),unique(WORKFLOW_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(new Document("organizationId",1)
                        .append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).createIndex(
                        new Document("userId",1).append("organizationId",1),unique("manual_admission_member_org_unique"));
                db.getCollection("execution_admissions").createIndex(new Document("rootExecutionId",1),unique("qa_root_unique"));
                db.getCollection("execution_usage_buckets").createIndex(new Document("scopeType",1).append("scopeId",1)
                        .append("pool",1).append("metric",1).append("zone",1).append("windowStartUtc",1).append("windowEndUtc",1),unique("qa_usage_unique"));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("operationEventKey",1),unique("qa_event_operation_unique"));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),unique("qa_event_id_unique"));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),unique("qa_delivery_unique"));
                db.getCollection("execution_dispatch_outbox").createIndex(new Document("executionId",1).append("wakeGeneration",1),unique("qa_dispatch_unique"));

                String org="org-race";
                seedAuthority(db,org);
                db.getCollection(READY).insertOne(new Document("_id",org).append("schemaVersion",1).append("ready",true)
                        .append(FENCE_READY,true).append(INV_FENCE,0L));
                MongoTemplate template=new MongoTemplate(fixture,db.getName());
                String workflow=seedTool(db,template,org,"shared",2);
                var issuer=new MongoMcpCredentialStore(fixture,db,CLOCK,Duration.ofDays(1));
                Admin admin=new Admin(org,"admin",5);
                Result a=issuer.issue(new Issue(admin,"issue-a","race-cred-a","subject",Set.of(Scope.INVOKE),Duration.ofHours(1)));
                Result b=issuer.issue(new Issue(admin,"issue-b","race-cred-b","subject",Set.of(Scope.INVOKE),Duration.ofHours(1)));
                assertEquals(Decision.ISSUED,a.decision()); assertEquals(Decision.ISSUED,b.decision());
                for (String name : List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,ACTIVE,CollectionNames.WORKFLOW_DEFINITIONS))
                    db.getCollection(name).updateMany(new Document(),set(INV_FENCE,0L));

                // Genuine mapped OAuth actor and organization, not promoted MCP service identity.
                Organization organization=new Organization(); organization.setId(org); organization.setName("Synthetic race");
                organization.setSettings(Map.of()); template.insert(organization);
                UserAccount user=new UserAccount(); user.setId(new ObjectId()); user.setSignInMethod(SignInMethod.OAUTH);
                user.setPlatformAdmin(false); user.setProviderUserId("synthetic-"+UUID.randomUUID()); template.insert(user);
                OrganizationMembership membership=new OrganizationMembership(); membership.setId(new ObjectId());
                membership.setUserId(user.getId()); membership.setOrganizationId(org); membership.setRole(OrganizationRole.MEMBER);
                template.insert(membership);
                String manualWorkflow=UUID.randomUUID().toString();
                template.insert(WorkflowDefinition.builder().id(manualWorkflow).organizationId(org).status(WorkflowStatus.PUBLISHED)
                        .publishedVersion(1).trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build()).build());
                template.insert(WorkflowVersion.builder().id(UUID.randomUUID().toString()).organizationId(org)
                        .workflowDefinitionId(manualWorkflow).version(1).snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                        .inputs(List.of()).trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build()).build());
                db.getCollection("execution_policy_guards").insertOne(new Document("_id",org).append("state","ACTIVE")
                        .append("revision",1L).append("zone","UTC").append("daily",2L).append("monthly",2L)
                        .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                byte[] key=new byte[32]; Arrays.fill(key,(byte)53);
                var baseManual=manualStore(fixture,db,org,user,key);
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,baseManual.admit(new ManualAdmissionStore.Command(
                        org,user.getId().toHexString(),manualWorkflow,1,"first-manual")).decision());
                assertRaceState(db,org,workflow,1L,0L,3L);

                // Start both genuine MCP requests: first transaction find on each independent
                // client has returned from Mongo before release, guaranteeing two old snapshots.
                var rqA=new McpAdmissionStore.Request(a.token(),"shared","same-client-key");
                var rqB=new McpAdmissionStore.Request(b.token(),"shared","same-client-key");
                var two=forcedRace(uri,c->raceMcp(c,db,key).admit(rqA),c->raceMcp(c,db,key).admit(rqB));
                boolean aWon=two.left().status()==McpAdmissionStore.Status.ACCEPTED;
                var winner=aWon?two.left():two.right();
                var loser=aWon?two.right():two.left();
                assertEquals(McpAdmissionStore.Status.ACCEPTED,winner.status());
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,loser.status());
                assertEquals(1,two.conflicts(),"two full admissions must observe real stale write conflict");
                assertRaceState(db,org,workflow,2L,1L,4L);
                var direct=raceMcp(fixture,db,key);
                var replay=direct.admit(aWon?rqA:rqB);
                assertEquals(McpAdmissionStore.Status.REPLAYED,replay.status()); assertEquals(winner.rootId(),replay.rootId());
                assertEquals(McpAdmissionStore.Status.DAILY_QUOTA,direct.admit(aWon?rqB:rqA).status());
                assertRaceState(db,org,workflow,2L,1L,4L);
                System.out.println("PASS: independently connected scoped service grants hold concurrent snapshots at one remaining shared-org slot; one root, one charge, one server write conflict, replay uncharged");

                // Cross-source competition on the same guard and accounting buckets.
                db.getCollection("execution_policy_guards").updateOne(eq("_id",org),
                        com.mongodb.client.model.Updates.combine(set("daily",3L),set("monthly",3L),set("revision",2L)));
                var manualRequest=new ManualAdmissionStore.Command(org,user.getId().toHexString(),manualWorkflow,1,"race-manual");
                var mcpRequest=new McpAdmissionStore.Request(b.token(),"shared","race-mcp");
                var cross=forcedRace(uri,c->manualStore(c,db,org,user,key).admit(manualRequest),
                        c->raceMcp(c,db,key).admit(mcpRequest));
                boolean manualWon=cross.left().decision()==ManualAdmissionStore.Decision.ACCEPTED;
                if (manualWon) {
                    assertEquals(McpAdmissionStore.Status.UNAVAILABLE,cross.right().status());
                    assertEquals(ManualAdmissionStore.Decision.REPLAYED,baseManual.admit(manualRequest).decision());
                    assertEquals(McpAdmissionStore.Status.DAILY_QUOTA,direct.admit(mcpRequest).status());
                } else {
                    assertEquals(ManualAdmissionStore.Decision.UNAVAILABLE,cross.left().decision());
                    assertEquals(McpAdmissionStore.Status.ACCEPTED,cross.right().status());
                    assertEquals(McpAdmissionStore.Status.REPLAYED,direct.admit(mcpRequest).status());
                    assertEquals(ManualAdmissionStore.Decision.DAILY_QUOTA,baseManual.admit(manualRequest).decision());
                }
                assertEquals(1,cross.conflicts(),"manual and MCP must contend on the same guard");
                long mcpRoots=manualWon?1L:2L;
                assertRaceState(db,org,workflow,3L,mcpRoots,5L);
                System.out.println("PASS: mapped OAuth manual and scoped MCP compete for one remaining common quota slot; one server conflict and no replay charge");

                // Remove quota as a confounder; capture an old transaction snapshot, revoke via
                // genuine staged issuer on another client, release the full-store call. Exact
                // server code112 and root counts demonstrate aborted stale admission.
                db.getCollection("execution_policy_guards").updateOne(eq("_id",org),
                        com.mongodb.client.model.Updates.combine(set("daily",6L),set("monthly",6L),set("revision",3L)));
                var revokeRace=forcedStale(uri,c->raceMcp(c,db,key).admit(
                        new McpAdmissionStore.Request(a.token(),"shared","revoked-snapshot")),
                        ()->assertEquals(Decision.REVOKED,issuer.revoke(new Revoke(admin,"revoke-race-a","race-cred-a",1)).decision()));
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,revokeRace.status());
                assertRaceState(db,org,workflow,3L,mcpRoots,6L);
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,direct.admit(
                        new McpAdmissionStore.Request(a.token(),"shared","revoked-snapshot")).status());
                // Coherent staged publication (not live publisher) commits while full-store
                // client holds old snapshot. No pin2 admission; fresh retry exact same key pin3.
                var version=db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(eq("workflowDefinitionId",workflow)).first();
                Document next=new Document(version); next.put("_id",UUID.randomUUID().toString()); next.put("version",3);
                var publishRequest=new McpAdmissionStore.Request(b.token(),"shared","publish-snapshot");
                var publishRace=forcedStale(uri,c->raceMcp(c,db,key).admit(publishRequest),
                        ()->republish(fixture,db,workflow,3,next));
                assertEquals(McpAdmissionStore.Status.UNAVAILABLE,publishRace.status());
                assertRaceState(db,org,workflow,3L,mcpRoots,6L);
                var fresh=direct.admit(publishRequest);
                assertEquals(McpAdmissionStore.Status.ACCEPTED,fresh.status()); assertEquals(3,fresh.version());
                assertRaceState(db,org,workflow,4L,mcpRoots+1,7L);
                assertEquals(McpAdmissionStore.Status.REPLAYED,direct.admit(publishRequest).status());
                assertRaceState(db,org,workflow,4L,mcpRoots+1,7L);
                System.out.println("PASS: full store stale snapshots held before real issuer revoke and fixture coherent republish; two actual server WriteConflicts, no stale effects, fresh same-key pin3 once");
            } finally { db.drop(); }
        }
    }

    private static AdmissionTransactionRunner.Limits raceLimits() {
        return new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(30));
    }
    private static McpAdmissionStore raceMcp(MongoClient c,MongoDatabase db,byte[] key) {
        return new McpAdmissionStore(c,db.getName(),CLOCK,raceLimits(),key);
    }
    private static ManualAdmissionStore manualStore(MongoClient c,MongoDatabase db,String org,UserAccount user,byte[] key) {
        var auth=MongoManualAdmissionAuthorization.openVerified(c,db.getName(),
                new MongoManualAdmissionAuthorization.VerifiedActor(user.getId(),org),Duration.ofSeconds(3)).orElseThrow();
        return new ManualAdmissionStore(c,db.getName(),CLOCK,raceLimits(),key,auth);
    }
    private static void assertRaceState(MongoDatabase db,String org,String workflow,long roots,long mcpRoots,long auditEvents) {
        assertEquals(roots,db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).countDocuments(eq("organizationId",org)));
        assertEquals(mcpRoots,db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).countDocuments(eq("triggeredBy","MCP")));
        assertEquals(roots,db.getCollection("execution_admissions").countDocuments());
        assertEquals(roots,db.getCollection("execution_dispatch_outbox").countDocuments());
        assertEquals(roots,db.getCollection("execution_policy_guards").find(eq("_id",org)).first().getLong("admissionSequence"));
        assertEquals(2L,db.getCollection("execution_usage_buckets").countDocuments());
        for (Document bucket : db.getCollection("execution_usage_buckets").find(eq("scopeId",org)))
            assertEquals(roots,bucket.getLong("count"));
        assertEquals(auditEvents,db.getCollection(JOURNAL).countDocuments());
        assertEquals(auditEvents,db.getCollection(DELIVERY).countDocuments());
        for (String row : List.of(ORGANIZATIONS,READY))
            assertEquals(mcpRoots,db.getCollection(row).find(eq("_id",org)).first().getLong(INV_FENCE));
        assertEquals(mcpRoots,db.getCollection(SUBJECTS).find(eq("_id",org+":subject")).first().getLong(INV_FENCE));
        for (String row : List.of(CREDENTIALS,TOKENS)) {
            long total=0;
            for (Document item : db.getCollection(row).find(eq("organizationId",org))) total+=item.getLong(INV_FENCE);
            assertEquals(mcpRoots,total);
        }
        assertEquals(mcpRoots,db.getCollection(ACTIVE).find(eq("workflowDefinitionId",workflow)).first().getLong(INV_FENCE));
        assertEquals(mcpRoots,db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).find(eq("_id",workflow)).first().getLong(INV_FENCE));
    }

    /**
     * Fixture-only driver listener. Neither command body nor result is retained or logged: inspect
     * only startTransaction metadata, request ID and numeric update-failure code. Waiting after
     * successful first read holds a real, already-open snapshot while other clients proceed.
     */
    private static final class SnapshotGate implements CommandListener {
        final CountDownLatch reached,release;
        final AtomicInteger firstRequest=new AtomicInteger(-1),conflicts=new AtomicInteger();
        final AtomicBoolean timedOut=new AtomicBoolean();
        SnapshotGate(CountDownLatch reached,CountDownLatch release) { this.reached=reached; this.release=release; }
        @Override public void commandStarted(CommandStartedEvent event) {
            if ("find".equals(event.getCommandName()) && event.getCommand().getBoolean(
                    "startTransaction",org.bson.BsonBoolean.FALSE).getValue())
                firstRequest.compareAndSet(-1,event.getRequestId());
        }
        @Override public void commandSucceeded(CommandSucceededEvent event) {
            if ("find".equals(event.getCommandName()) && event.getRequestId()==firstRequest.get()) {
                reached.countDown();
                try { if (!release.await(15,TimeUnit.SECONDS)) timedOut.set(true); }
                catch (InterruptedException interrupted) { timedOut.set(true); Thread.currentThread().interrupt(); }
            }
        }
        @Override public void commandFailed(CommandFailedEvent event) {
            if ("update".equals(event.getCommandName()) && event.getThrowable() instanceof MongoException e && e.getCode()==112)
                conflicts.incrementAndGet();
        }
    }
    private static MongoClient gatedClient(String uri,SnapshotGate gate) {
        return MongoClients.create(MongoClientSettings.builder().applyConnectionString(new ConnectionString(uri))
                .addCommandListener(gate).build());
    }
    private record Two<A,B>(A left,B right,int conflicts) {}
    private static <A,B> Two<A,B> forcedRace(String uri,Function<MongoClient,A> left,Function<MongoClient,B> right) throws Exception {
        CountDownLatch reached=new CountDownLatch(2),release=new CountDownLatch(1);
        var ga=new SnapshotGate(reached,release); var gb=new SnapshotGate(reached,release);
        var workers=Executors.newFixedThreadPool(2);
        try (MongoClient ca=gatedClient(uri,ga);MongoClient cb=gatedClient(uri,gb)) {
            var fa=workers.submit(()->left.apply(ca)); var fb=workers.submit(()->right.apply(cb));
            try {
                assertTrue(reached.await(12,TimeUnit.SECONDS),"both actual first snapshot reads must complete before release");
                release.countDown();
                A a=fa.get(30,TimeUnit.SECONDS); B b=fb.get(30,TimeUnit.SECONDS);
                assertFalse(ga.timedOut.get() || gb.timedOut.get());
                return new Two<>(a,b,ga.conflicts.get()+gb.conflicts.get());
            } finally { release.countDown(); }
        } finally { workers.shutdownNow(); }
    }
    private static <T> T forcedStale(String uri,Function<MongoClient,T> work,Runnable mutation) throws Exception {
        CountDownLatch reached=new CountDownLatch(1),release=new CountDownLatch(1);
        var g=new SnapshotGate(reached,release); var worker=Executors.newSingleThreadExecutor();
        try (MongoClient c=gatedClient(uri,g)) {
            var future=worker.submit(()->work.apply(c));
            try {
                assertTrue(reached.await(12,TimeUnit.SECONDS),"actual first snapshot read must complete before mutation commits");
                mutation.run(); release.countDown();
                T outcome=future.get(30,TimeUnit.SECONDS);
                assertFalse(g.timedOut.get()); assertEquals(1,g.conflicts.get(),"actual server stale write conflict");
                return outcome;
            } finally { release.countDown(); }
        } finally { worker.shutdownNow(); }
    }

    private static void republish(MongoClient client,MongoDatabase db,String workflow,int pin,Document snapshot) {
        try (ClientSession publish=tx(client)) {
            db.getCollection(CollectionNames.WORKFLOW_VERSIONS).insertOne(publish,snapshot);
            db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).updateOne(publish,eq("_id",workflow),set("publishedVersion",pin));
            db.getCollection(ACTIVE).updateOne(publish,eq("workflowDefinitionId",workflow),set("pinnedVersion",pin));
            publish.commitTransaction();
        }
    }

    private static void assertMcpAdmissionState(MongoDatabase db,String org,String subject,String digest,String workflow,
                                                long roots,long auditEvents) {
        assertEquals(roots,db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).countDocuments());
        assertEquals(roots,db.getCollection("execution_admissions").countDocuments());
        assertEquals(roots,db.getCollection("execution_dispatch_outbox").countDocuments());
        assertEquals(roots,db.getCollection("execution_policy_guards").find(eq("_id",org)).first().getLong("admissionSequence"));
        assertEquals(2L,db.getCollection("execution_usage_buckets").countDocuments());
        for (Document bucket : db.getCollection("execution_usage_buckets").find(eq("scopeId",org)))
            assertEquals(roots,bucket.getLong("count"));
        assertEquals(auditEvents,db.getCollection(JOURNAL).countDocuments());
        assertEquals(auditEvents,db.getCollection(DELIVERY).countDocuments());
        assertEquals(roots,db.getCollection(TOKENS).find(eq("_id",digest)).first().getLong(INV_FENCE));
        assertEquals(roots,db.getCollection(CREDENTIALS).find(eq("_id","cred-service")).first().getLong(INV_FENCE));
        assertEquals(roots,db.getCollection(ORGANIZATIONS).find(eq("_id",org)).first().getLong(INV_FENCE));
        assertEquals(roots,db.getCollection(SUBJECTS).find(eq("_id",org+":"+subject)).first().getLong(INV_FENCE));
        assertEquals(roots,db.getCollection(READY).find(eq("_id",org)).first().getLong(INV_FENCE));
        assertEquals(roots,db.getCollection(ACTIVE).find(eq("workflowDefinitionId",workflow)).first().getLong(INV_FENCE));
        assertEquals(roots,db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).find(eq("_id",workflow)).first().getLong(INV_FENCE));
    }

    private static ClientSession tx(MongoClient client) {
        ClientSession s=client.startSession(ClientSessionOptions.builder().causallyConsistent(false).build());
        s.startTransaction(SNAPSHOT);
        return s;
    }

    private static void deny(MongoMcpInvocationFence fence,ClientSession session,String token,String name) {
        assertThrows(IllegalStateException.class,()->fence.verifyAndFence(session,token,name));
        assertFalse(session.hasActiveTransaction());
    }

    private static void assertCounters(MongoDatabase db,String org,String credential,String digest,String workflow,long expected) {
        assertEquals(expected,db.getCollection(TOKENS).find(eq("_id",digest)).first().getLong(INV_FENCE));
        assertEquals(expected,db.getCollection(CREDENTIALS).find(eq("_id",credential)).first().getLong(INV_FENCE));
        assertEquals(expected,db.getCollection(ORGANIZATIONS).find(eq("_id",org)).first().getLong(INV_FENCE));
        assertEquals(expected,db.getCollection(SUBJECTS).find(eq("_id",org+":subject")).first().getLong(INV_FENCE));
        assertEquals(expected,db.getCollection(READY).find(eq("_id",org)).first().getLong(INV_FENCE));
        assertEquals(expected,db.getCollection(ACTIVE).find(eq("workflowDefinitionId",workflow)).first().getLong(INV_FENCE));
        assertEquals(expected,db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).find(eq("_id",workflow)).first().getLong(INV_FENCE));
    }

    private static String seedTool(MongoDatabase db,MongoTemplate template,String org,String tool,int pin) {
        String wf=UUID.randomUUID().toString();
        db.getCollection(ACTIVE).insertOne(new Document("schemaVersion",1).append("organizationId",org)
                .append("workflowDefinitionId",wf).append("toolName",tool).append("pinnedVersion",pin).append("active",true));
        template.insert(WorkflowDefinition.builder().id(wf).organizationId(org).status(WorkflowStatus.PUBLISHED)
                .publishedVersion(pin).trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build()).build());
        template.insert(WorkflowVersion.builder().id(UUID.randomUUID().toString()).organizationId(org)
                .workflowDefinitionId(wf).version(pin).snapshotType(WorkflowVersionSnapshotType.PUBLISHED).inputs(List.of())
                .trigger(TriggerConfig.builder().type(TriggerType.MCP).mcp(McpTriggerConfig.builder().toolName(tool)
                        .active(true).description("synthetic-private-description").build()).build()).build());
        return wf;
    }
    private static void seedAuthority(MongoDatabase db,String org) {
        db.getCollection(ADMINS).insertOne(new Document("_id",org+":admin").append("schemaVersion",1).append("organizationId",org)
                .append("actorRef","admin").append("revision",5L).append("enabled",true).append("canManageMcpCredentials",true).append(FENCE,0L));
        db.getCollection(ORGANIZATIONS).insertOne(new Document("_id",org).append("schemaVersion",1).append("revision",4L)
                .append("enabled",true).append("inboundEnabled",true).append(FENCE,0L).append("scopes",List.of("DISCOVER","INVOKE")));
        db.getCollection(SUBJECTS).insertOne(new Document("_id",org+":subject").append("schemaVersion",1).append("organizationId",org)
                .append("subjectId","subject").append("revision",3L).append("enabled",true).append(FENCE,0L)
                .append("scopes",List.of("DISCOVER","INVOKE")));
    }
    private static IndexOptions unique(String name) {
        return new IndexOptions().name(name).unique(true).collation(Collation.builder().locale("simple").build());
    }
}
