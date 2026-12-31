package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.app.common.model.mcp.McpTenantDiscovery.*;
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
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class MongoMcpGrantCatalogVerticalIT {
    private static final Instant NOW = Instant.parse("2026-12-31T00:00:00Z");

    @Test void actualGrantAndCatalogRevalidateTenantAuthorityBeforeDisclosure() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        try (MongoClient client = MongoClients.create("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000")) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            MongoDatabase db = client.getDatabase("wap_qa_mcp_vertical_" + UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String c : List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,ACTIVE,READY,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS))
                    db.createCollection(c);
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("workflowDefinitionId",1),unique(WORKFLOW_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(
                        new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));

                String a = token((byte)17), b = token((byte)19);
                String ad = digest(a), bd = digest(b);
                // Synthetic test-only grants, not production issuance/identity mapping.
                seedGrant(db, ad, "cred-a", "org-a");
                seedGrant(db, bd, "cred-b", "org-b");
                MongoTemplate template = new MongoTemplate(client, db.getName());
                seedTool(db,template,"org-a","shared",2);
                seedTool(db,template,"org-a","zeta",3);
                seedTool(db,template,"org-b","shared",7);
                seedTool(db,template,"org-b","beta",8);
                for (String org : List.of("org-a","org-b"))
                    db.getCollection(READY).insertOne(new Document("_id",org).append("schemaVersion",1).append("ready",true));

                var authority = new MongoMcpGrantLookup(client,db);
                var verifier = new McpServicePrincipalVerifier(authority,Clock.fixed(NOW,ZoneOffset.UTC));
                var catalog = new MongoMcpTenantCatalog(client,db);
                var service = new McpTenantDiscovery(verifier,catalog);
                assertEquals("org-a",verifier.verify(a,Scope.DISCOVER).orElseThrow().organizationId());
                assertEquals("org-b",verifier.verify(b,Scope.DISCOVER).orElseThrow().organizationId());
                assertEquals(Set.of(Scope.DISCOVER),verifier.verify(a,Scope.DISCOVER).orElseThrow().scopes());
                assertTrue(verifier.verify(a,Scope.INVOKE).isEmpty()); // scope intersection denies invocation
                Page first = service.discover(a,null,1).orElseThrow();
                assertEquals(new Page(List.of(new Tool("shared",2)),"shared"),first);
                assertEquals(new Page(List.of(new Tool("zeta",3)),null),
                        service.discover(a,first.nextAfterName(),1).orElseThrow());
                assertEquals(new Page(List.of(new Tool("beta",8),new Tool("shared",7)),null),
                        service.discover(b,null,100).orElseThrow());
                // A cursor from another tenant grants no authority, just a lexical position.
                Page bFirst = service.discover(b,null,1).orElseThrow();
                assertEquals(new Page(List.of(new Tool("beta",8)),"beta"),bFirst);
                assertEquals(new Page(List.of(new Tool("shared",2),new Tool("zeta",3)),null),
                        service.discover(a,bFirst.nextAfterName(),100).orElseThrow());

                var tokens = db.getCollection(TOKENS);
                var creds = db.getCollection(CREDENTIALS);
                var orgs = db.getCollection(ORGANIZATIONS);
                var subjects = db.getCollection(SUBJECTS);

                // Verify no catalog query happens when the initial actual persisted authority is denied.
                AtomicInteger calls = new AtomicInteger();
                var counted = new McpTenantDiscovery(verifier,(p,after,limit) -> {
                    calls.incrementAndGet();
                    return catalog.findPage(p,after,limit);
                });
                tokens.updateOne(eq("_id",ad),set("revoked",true));
                assertTrue(counted.discover(a,null,100).isEmpty());
                assertEquals(0,calls.get());
                assertTrue(counted.discover(token((byte)99),null,100).isEmpty());
                assertEquals(0,calls.get());
                tokens.updateOne(eq("_id",ad),set("revoked",false));

                // Mutations occur after a successful actual catalog snapshot, before the second
                // authority verification. All mutations below are synthetic isolated fault injection.
                denyAfterRead(verifier,catalog,a,() -> tokens.updateOne(eq("_id",ad),set("revoked",true)));
                assertTrue(service.discover(a,null,100).isEmpty());
                assertEquals(List.of(new Tool("beta",8),new Tool("shared",7)),service.discover(b,null,100).orElseThrow().tools());
                tokens.updateOne(eq("_id",ad),set("revoked",false));

                denyAfterRead(verifier,catalog,a,() -> creds.updateOne(eq("_id","cred-a"),set("revision",8L)));
                creds.updateOne(eq("_id","cred-a"),set("revision",7L));

                denyAfterRead(verifier,catalog,a,() -> subjects.updateOne(eq("_id","org-a:subject"),set("revision",4L)));
                subjects.updateOne(eq("_id","org-a:subject"),set("revision",3L));
                denyAfterRead(verifier,catalog,a,() -> subjects.updateOne(eq("_id","org-a:subject"),set("enabled",false)));
                subjects.updateOne(eq("_id","org-a:subject"),set("enabled",true));

                denyAfterRead(verifier,catalog,a,() -> orgs.updateOne(eq("_id","org-a"),set("revision",5L)));
                orgs.updateOne(eq("_id","org-a"),set("revision",4L));
                denyAfterRead(verifier,catalog,a,() -> orgs.updateOne(eq("_id","org-a"),set("inboundEnabled",false)));
                orgs.updateOne(eq("_id","org-a"),set("inboundEnabled",true));
                denyAfterRead(verifier,catalog,a,() -> subjects.updateOne(eq("_id","org-a:subject"),set("scopes",List.of("INVOKE"))));
                subjects.updateOne(eq("_id","org-a:subject"),set("scopes",List.of("DISCOVER")));
                assertEquals(new Page(List.of(new Tool("shared",2),new Tool("zeta",3)),null),
                        service.discover(a,null,100).orElseThrow());
                assertEquals(new Page(List.of(new Tool("beta",8),new Tool("shared",7)),null),
                        service.discover(b,null,100).orElseThrow());
                System.out.println("PASS: actual persisted grants and mapped catalog; two tenants, effective scope, pre-read denial, post-read revocation and revision denial");
            } finally { db.drop(); }
        }
    }

    private static void denyAfterRead(McpServicePrincipalVerifier verifier, MongoMcpTenantCatalog catalog,
                                     String token,Runnable mutate) {
        AtomicInteger calls = new AtomicInteger();
        var changing = new McpTenantDiscovery(verifier,(p,after,limit) -> {
            assertEquals("org-a",p.organizationId());
            assertEquals(Set.of(Scope.DISCOVER),p.scopes());
            CatalogSnapshot snapshot = catalog.findPage(p,after,limit);
            assertTrue(snapshot.uniqueActiveNamesVerified());
            assertEquals(2,snapshot.rows().size()); // full page plus lookahead
            calls.incrementAndGet();
            mutate.run();
            return snapshot;
        });
        assertTrue(changing.discover(token,null,1).isEmpty());
        assertEquals(1,calls.get()); // a real successful catalog read happened before denial
    }

    private static void seedGrant(MongoDatabase db,String digest,String credential,String org) {
        db.getCollection(TOKENS).insertOne(new Document("_id",digest).append("schemaVersion",1).append("credentialId",credential)
                .append("organizationId",org).append("credentialRevision",7L).append("revoked",false)
                .append("notBefore",Date.from(NOW.minusSeconds(1))).append("expiresAt",Date.from(NOW.plusSeconds(60))));
        db.getCollection(CREDENTIALS).insertOne(new Document("_id",credential).append("schemaVersion",1).append("organizationId",org)
                .append("subjectId","subject").append("revision",7L).append("policyRevision",4L)
                .append("subjectRevision",3L).append("currentDigest",digest).append("enabled",true)
                .append("scopes",List.of("DISCOVER","INVOKE")));
        db.getCollection(ORGANIZATIONS).insertOne(new Document("_id",org).append("schemaVersion",1).append("revision",4L)
                .append("enabled",true).append("inboundEnabled",true).append("scopes",List.of("DISCOVER","INVOKE")));
        db.getCollection(SUBJECTS).insertOne(new Document("_id",org+":subject").append("schemaVersion",1).append("organizationId",org)
                .append("subjectId","subject").append("revision",3L).append("enabled",true).append("scopes",List.of("DISCOVER")));
    }

    private static void seedTool(MongoDatabase db,MongoTemplate template,String org,String name,int pin) {
        String wf = UUID.randomUUID().toString();
        db.getCollection(ACTIVE).insertOne(new Document("schemaVersion",1).append("organizationId",org)
                .append("workflowDefinitionId",wf).append("toolName",name).append("pinnedVersion",pin).append("active",true));
        template.insert(WorkflowDefinition.builder().id(wf).organizationId(org).status(WorkflowStatus.PUBLISHED)
                .publishedVersion(pin).trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build()).build());
        template.insert(WorkflowVersion.builder().id(UUID.randomUUID().toString()).organizationId(org)
                .workflowDefinitionId(wf).version(pin).snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(TriggerConfig.builder().type(TriggerType.MCP).mcp(McpTriggerConfig.builder()
                        .toolName(name).active(true).description("synthetic-private-description").build()).build()).build());
    }

    private static IndexOptions unique(String name) {
        return new IndexOptions().name(name).unique(true).collation(Collation.builder().locale("simple").build());
    }
    private static String token(byte fill) {
        byte[] bytes = new byte[32]; Arrays.fill(bytes,fill);
        return "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private static String digest(String token) { return McpServicePrincipalVerifier.digestForLookup(token).orElseThrow(); }
}
