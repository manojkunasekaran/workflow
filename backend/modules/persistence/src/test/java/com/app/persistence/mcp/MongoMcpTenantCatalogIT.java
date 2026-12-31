package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.McpTriggerConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import org.springframework.data.mongodb.core.MongoTemplate;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.*;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.app.common.model.mcp.McpTenantDiscovery.*;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static com.app.persistence.mcp.MongoMcpTenantCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

class MongoMcpTenantCatalogIT {
    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");
    private static final Collation BINARY = Collation.builder().locale("simple").build();

    @Test void actualCatalogScopesAndPagesAndDeniesMalformedStaleMissingOrUnverifiedRows() {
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
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            MongoDatabase db = client.getDatabase("wap_qa_mcp_catalog_" + UUID.randomUUID().toString().replace("-", ""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String collection : List.of(ACTIVE, READY, CollectionNames.WORKFLOW_DEFINITIONS,
                        CollectionNames.WORKFLOW_VERSIONS, CollectionNames.TRIGGER_REGISTRATIONS))
                    db.createCollection(collection);

                var active = db.getCollection(ACTIVE);
                var readiness = db.getCollection(READY);
                var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                active.createIndex(new Document("organizationId",1).append("toolName",1), unique(NAME_INDEX));
                active.createIndex(new Document("organizationId",1).append("workflowDefinitionId",1), unique(WORKFLOW_INDEX));
                versions.createIndex(new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),
                        unique(VERSION_INDEX));
                readiness.insertMany(List.of(marker("org-a"), marker("org-b"), marker("org-empty")));

                MongoTemplate template = new MongoTemplate(client, db.getName());
                seed(db, template, "org-a", "a1", "Alpha", 2);
                seed(db, template, "org-a", "a2", "alpha", 3);
                seed(db, template, "org-a", "a3", "zeta", 4);
                seed(db, template, "org-b", "b1", "Alpha", 7); // same name in another tenant is legal
                // This legacy registration is never used even if it looks active.
                db.getCollection(CollectionNames.TRIGGER_REGISTRATIONS).insertOne(
                        new Document("workflowDefinitionId","b1").append("triggerType","MCP")
                                .append("status","ACTIVE").append("mcpToolName","legacy"));
                assertEquals(11000, assertThrows(MongoWriteException.class,
                        () -> active.insertOne(registration("org-a","duplicate","Alpha",8))).getCode());
                assertEquals(11000, assertThrows(MongoWriteException.class,
                        () -> active.insertOne(registration("org-a","a1","different",8))).getCode());

                var catalog = new MongoMcpTenantCatalog(client, db);
                String a = token((byte)11), b = token((byte)22), empty = token((byte)33), absent = token((byte)44);
                String aDigest = digest(a), bDigest = digest(b), emptyDigest = digest(empty), absentDigest = digest(absent);
                Map<String, String> tenants = Map.of(aDigest,"org-a", bDigest,"org-b", emptyDigest,"org-empty", absentDigest,"org-absent");
                // The real adapter is exercised through the verified-discovery contract.
                // Grant lookup here is synthetic (the separate Mongo grant adapter has its own real IT).
                var service = new McpTenantDiscovery(new McpServicePrincipalVerifier(d -> {
                    String org = tenants.get(d);
                    if (org == null) return List.of();
                    return List.of(new GrantSnapshot(d,"cred","subject",org,org,1,1,true,false,true,true,true,
                            NOW.minusSeconds(1), NOW.plusSeconds(60), Set.of(Scope.DISCOVER)));
                }, Clock.fixed(NOW,ZoneOffset.UTC)), catalog);

                Page first = service.discover(a,null,1).orElseThrow();
                assertEquals(List.of(new Tool("Alpha",2)), first.tools());
                assertEquals("Alpha", first.nextAfterName());
                Page second = service.discover(a,first.nextAfterName(),1).orElseThrow();
                assertEquals(List.of(new Tool("alpha",3)), second.tools());
                assertEquals("alpha", second.nextAfterName());
                assertEquals(new Page(List.of(new Tool("zeta",4)),null),service.discover(a,second.nextAfterName(),1).orElseThrow());
                assertEquals(new Page(List.of(new Tool("Alpha",7)),null),service.discover(b,null,100).orElseThrow());
                assertEquals(new Page(List.of(),null),service.discover(empty,null,100).orElseThrow());
                assertTrue(service.discover(absent,null,100).isEmpty()); // absent readiness never claims an empty catalog
                // Unknown readiness and revoked marker deny, not partial listing.
                readiness.updateOne(eq("_id","org-a"),set("ready",false));
                assertTrue(service.discover(a,null,1).isEmpty());
                readiness.updateOne(eq("_id","org-a"),set("ready",true));
                readiness.updateOne(eq("_id","org-a"),set("schemaVersion",2));
                assertTrue(service.discover(a,null,1).isEmpty());
                readiness.updateOne(eq("_id","org-a"),set("schemaVersion",1));

                // All following edits are isolated fault injection. Lookahead row is validated too.
                var reg = eq("workflowDefinitionId","a2");
                active.updateOne(reg,set("pinnedVersion",9));
                assertTrue(service.discover(a,null,1).isEmpty());
                active.updateOne(reg,set("pinnedVersion",3));
                active.updateOne(reg,set("organizationId",List.of("org-a","org-other")));
                assertTrue(service.discover(a,null,1).isEmpty());
                active.updateOne(reg,set("organizationId","org-a"));
                active.updateOne(reg,set("active",false));
                assertTrue(service.discover(a,null,1).isEmpty());
                active.updateOne(reg,set("active",true));
                active.updateOne(reg,set("pinnedVersion",3L)); // actual snapshots store Int32
                assertTrue(service.discover(a,null,1).isEmpty());
                active.updateOne(reg,set("pinnedVersion",3));

                definitions.updateOne(eq("_id","a2"),set("organizationId","org-b"));
                assertTrue(service.discover(a,null,1).isEmpty());
                definitions.updateOne(eq("_id","a2"),set("organizationId","org-a"));
                definitions.updateOne(eq("_id","a2"),set("status","DRAFT"));
                assertTrue(service.discover(a,null,1).isEmpty());
                definitions.updateOne(eq("_id","a2"),set("status","PUBLISHED"));
                definitions.updateOne(eq("_id","a2"),set("publishedVersion",4));
                assertTrue(service.discover(a,null,1).isEmpty());
                definitions.updateOne(eq("_id","a2"),set("publishedVersion",3));

                versions.updateOne(reg,set("organizationId","org-b"));
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.updateOne(reg,set("organizationId","org-a"));
                versions.updateOne(reg,set("snapshotType","DRAFT"));
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.updateOne(reg,set("snapshotType","PUBLISHED"));
                versions.updateOne(reg,set("trigger.mcp.toolName","other"));
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.updateOne(reg,set("trigger.mcp.toolName","alpha"));
                versions.updateOne(reg,set("trigger.mcp.active",false));
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.updateOne(reg,set("trigger.mcp.active",true));
                versions.updateOne(reg,set("trigger.mcp.active","true"));
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.updateOne(reg,set("trigger.mcp.active",true));
                versions.updateOne(reg,set("trigger.type","MANUAL"));
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.updateOne(reg,set("trigger.type","MCP"));
                assertEquals(List.of(new Tool("Alpha",2)),service.discover(a,null,1).orElseThrow().tools());

                // Unverified uniqueness must deny even a tenant whose page looks healthy.
                active.dropIndex(NAME_INDEX);
                assertTrue(service.discover(a,null,1).isEmpty());
                active.createIndex(new Document("organizationId",1).append("toolName",1),
                        new IndexOptions().name(NAME_INDEX).collation(BINARY));
                assertTrue(service.discover(b,null,1).isEmpty());
                active.dropIndex(NAME_INDEX);
                active.createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                versions.dropIndex(VERSION_INDEX);
                assertTrue(service.discover(a,null,1).isEmpty());
                versions.createIndex(new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));
                assertEquals(List.of(new Tool("Alpha",7)),service.discover(b,null,1).orElseThrow().tools());
                System.out.println("PASS: actual primary snapshot catalog; binary keyset, tenant uniqueness, pinned published metadata, generic deny, no legacy fallback");
            } finally { db.drop(); }
        }
    }

    private static String token(byte fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes,fill);
        return "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private static String digest(String token) { return McpServicePrincipalVerifier.digestForLookup(token).orElseThrow(); }

    private static IndexOptions unique(String name) { return new IndexOptions().name(name).unique(true).collation(BINARY); }
    private static Document marker(String org) { return new Document("_id",org).append("schemaVersion",1).append("ready",true); }
    private static Document registration(String org,String wf,String name,int pin) {
        return new Document("schemaVersion",1).append("organizationId",org).append("workflowDefinitionId",wf)
                .append("toolName",name).append("pinnedVersion",pin).append("active",true);
    }
    private static void seed(MongoDatabase db,MongoTemplate template,String org,String wf,String name,int pin) {
        db.getCollection(ACTIVE).insertOne(registration(org,wf,name,pin));
        // Use the mapped entities and Spring's actual MongoTemplate writer for the existing
        // collection field types, not invented BSON. Draft trigger deliberately differs.
        template.insert(WorkflowDefinition.builder().id(wf).organizationId(org)
                .publishedVersion(pin).status(WorkflowStatus.PUBLISHED)
                .trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build()).build());
        WorkflowDefinition.WorkflowInput input = new WorkflowDefinition.WorkflowInput();
        input.setName("syntheticInput");
        input.setDefaultValue("synthetic-private-default");
        template.insert(WorkflowVersion.builder().id(UUID.randomUUID().toString())
                .organizationId(org).workflowDefinitionId(wf).version(pin)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(TriggerConfig.builder().type(TriggerType.MCP).mcp(McpTriggerConfig.builder()
                        .toolName(name).active(true).description("synthetic-private-description").build()).build())
                .inputs(List.of(input)).build());
        Document definition = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).find(eq("_id",wf)).first();
        assertNotNull(definition);
        assertEquals(org,definition.get("organizationId"));
        assertEquals(Integer.valueOf(pin),definition.get("publishedVersion"));
        assertEquals("PUBLISHED",definition.get("status"));
        Document version = db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(eq("workflowDefinitionId",wf)).first();
        assertNotNull(version);
        assertEquals(org,version.get("organizationId"));
        assertEquals(Integer.valueOf(pin),version.get("version"));
        assertEquals("PUBLISHED",version.get("snapshotType"));
        Document trigger = version.get("trigger",Document.class);
        assertEquals("MCP",trigger.get("type"));
        Document mcp = trigger.get("mcp",Document.class);
        assertEquals(Boolean.TRUE,mcp.get("active"));
        assertEquals(name,mcp.get("toolName"));
    }
}
