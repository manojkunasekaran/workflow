package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.app.common.model.mcp.McpTenantInvocation;
import com.app.common.model.trigger.*;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.app.persistence.mcp.MongoMcpTenantCatalog.*;
import static com.app.persistence.mcp.MongoMcpCredentialStore.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class MongoMcpInvocationIT {
    private static final Instant NOW = Instant.parse("2026-12-31T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW,ZoneOffset.UTC);

    @Test void realIssuedInvokeOnlyAuthorityAndExactTenantPublishedCandidate() {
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
            MongoDatabase db = client.getDatabase("wap_qa_mcp_invoke_" + UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String c : List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY,ACTIVE,READY,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,CollectionNames.TRIGGER_REGISTRATIONS))
                    db.createCollection(c);
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("workflowDefinitionId",1),unique(WORKFLOW_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(
                        new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));
                for (String org : List.of("org-a","org-b")) {
                    seedAuthority(db,org);
                    db.getCollection(READY).insertOne(new Document("_id",org).append("schemaVersion",1).append("ready",true));
                }

                MongoTemplate template = new MongoTemplate(client,db.getName());
                String wfA=seedTool(db,template,"org-a","shared",2);
                String wfB=seedTool(db,template,"org-b","shared",7);
                seedTool(db,template,"org-b","foreign",9);
                db.getCollection(CollectionNames.TRIGGER_REGISTRATIONS).insertOne(
                        new Document("workflowDefinitionId",wfB).append("triggerType","MCP")
                                .append("status","ACTIVE").append("mcpToolName","legacy"));
                var issuer = new MongoMcpCredentialStore(client,db,CLOCK,Duration.ofDays(1));
                Admin aAdmin = new Admin("org-a","admin",5), bAdmin = new Admin("org-b","admin",5);
                Result a=issuer.issue(new Issue(aAdmin,"op-a","cred-a","subject",Set.of(Scope.INVOKE),Duration.ofHours(1)));
                Result b=issuer.issue(new Issue(bAdmin,"op-b","cred-b","subject",Set.of(Scope.INVOKE),Duration.ofHours(1)));
                Result discoverOnly=issuer.issue(new Issue(aAdmin,"op-discover","cred-discover","subject",
                        Set.of(Scope.DISCOVER),Duration.ofHours(1)));
                for (Result result : List.of(a,b,discoverOnly)) assertEquals(Decision.ISSUED,result.decision());
                var verifier = new McpServicePrincipalVerifier(new MongoMcpGrantLookup(client,db),CLOCK);
                var catalog = new MongoMcpTenantCatalog(client,db);
                var invocation = new McpTenantInvocation(verifier,catalog);
                var discovery = new McpTenantDiscovery(verifier,catalog);
                var candidateA=invocation.preflight(a.token(),"shared").orElseThrow();
                var candidateB=invocation.preflight(b.token(),"shared").orElseThrow();
                assertEquals("org-a",candidateA.principal().organizationId());
                assertEquals("org-b",candidateB.principal().organizationId());
                assertEquals(Set.of(Scope.INVOKE),candidateA.principal().scopes());
                assertEquals(wfA,candidateA.workflowId()); assertEquals(wfB,candidateB.workflowId());
                assertEquals(2,candidateA.publishedVersion()); assertEquals(7,candidateB.publishedVersion());
                assertTrue(discovery.discover(a.token(),null,100).isEmpty());
                assertTrue(invocation.preflight(a.token(),"Shared").isEmpty()); // exact binary name
                assertTrue(invocation.preflight(a.token(),"foreign").isEmpty());
                assertTrue(invocation.preflight(a.token(),"legacy").isEmpty());
                assertTrue(invocation.preflight(discoverOnly.token(),"shared").isEmpty());
                assertEquals(List.of(new McpTenantDiscovery.Tool("shared",2)),
                        discovery.discover(discoverOnly.token(),null,100).orElseThrow().tools());

                // Fail closed on potentially ambiguous exact names when uniqueness is not verified.
                var active=db.getCollection(ACTIVE);
                active.dropIndex(NAME_INDEX);
                Document duplicate=new Document("schemaVersion",1).append("organizationId","org-a")
                        .append("workflowDefinitionId","duplicate").append("toolName","shared").append("pinnedVersion",2).append("active",true);
                active.insertOne(duplicate);
                assertTrue(invocation.preflight(a.token(),"shared").isEmpty());
                active.deleteOne(eq("workflowDefinitionId","duplicate"));
                active.createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));

                var defs=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                defs.updateOne(eq("_id",wfA),set("publishedVersion",3));
                assertTrue(invocation.preflight(a.token(),"shared").isEmpty());
                defs.updateOne(eq("_id",wfA),set("publishedVersion",2));
                active.updateOne(eq("workflowDefinitionId",wfA),set("organizationId",List.of("org-a","other")));
                assertTrue(invocation.preflight(a.token(),"shared").isEmpty());
                active.updateOne(eq("workflowDefinitionId",wfA),set("organizationId","org-a"));

                AtomicInteger calls=new AtomicInteger();
                var changing=new McpTenantInvocation(verifier,(p,n)-> {
                    var snapshot=catalog.findExact(p,n);
                    assertTrue(snapshot.uniqueActiveNamesVerified());
                    assertEquals(1,snapshot.rows().size());
                    assertEquals(wfA,snapshot.rows().getFirst().workflowId());
                    calls.incrementAndGet();
                    // Real transaction commits a revocation after catalog resolution and before final verifier.
                    assertEquals(Decision.REVOKED,issuer.revoke(new Revoke(aAdmin,"op-revoke-a","cred-a",1)).decision());
                    return snapshot;
                });
                assertTrue(changing.preflight(a.token(),"shared").isEmpty());
                assertEquals(1,calls.get());
                assertTrue(changing.preflight(a.token(),"shared").isEmpty()); // denied before catalog read
                assertEquals(1,calls.get());
                assertEquals(wfB,invocation.preflight(b.token(),"shared").orElseThrow().workflowId());
                assertEquals(4,db.getCollection(JOURNAL).countDocuments()); // only three issues + one revoke
                assertEquals(4,db.getCollection(DELIVERY).countDocuments());
                System.out.println("PASS: actual issued INVOKE-only credentials, exact isolated publication candidate and real post-lookup revocation denial");
            } finally { db.drop(); }
        }
    }

    private static String seedTool(MongoDatabase db,MongoTemplate template,String org,String tool,int pin) {
        String wf=UUID.randomUUID().toString();
        db.getCollection(ACTIVE).insertOne(new Document("schemaVersion",1).append("organizationId",org)
                .append("workflowDefinitionId",wf).append("toolName",tool).append("pinnedVersion",pin).append("active",true));
        template.insert(WorkflowDefinition.builder().id(wf).organizationId(org).status(WorkflowStatus.PUBLISHED)
                .publishedVersion(pin).trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build()).build());
        template.insert(WorkflowVersion.builder().id(UUID.randomUUID().toString()).organizationId(org)
                .workflowDefinitionId(wf).version(pin).snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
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
