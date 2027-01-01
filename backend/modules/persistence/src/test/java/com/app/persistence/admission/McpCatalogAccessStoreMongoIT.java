package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;

import static com.app.persistence.admission.MongoMcpGrantLookup.*;
import static com.app.persistence.admission.MongoMcpTenantCatalog.*;
import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class McpCatalogAccessStoreMongoIT {
    @Test
    void actualTenantGrantAndPinnedCatalogAuditCommitBeforeDisclosure() {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port)>0&&Integer.parseInt(port)<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try(var client=MongoClients.create(uri)){
            var hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_mcp_catalog_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            Instant now=Instant.parse("2026-12-30T00:00:00Z");
            String one=new ObjectId().toHexString(),two=new ObjectId().toHexString();
            byte[] key=new byte[32];new SecureRandom().nextBytes(key);
            var store=new McpCatalogAccessStore(client,name,Clock.fixed(now,ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)),key);
            try{
                for(String collection:List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,ACTIVE,READY,
                        CollectionNames.ORGANIZATIONS,CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,
                        ScopedSourceWriteFence.COLLECTION,SCHEMA,JOURNAL,DELIVERY))db.createCollection(collection);
                unique(db,ACTIVE,NAME_INDEX,new Document("organizationId",1).append("toolName",1));
                unique(db,ACTIVE,WORKFLOW_INDEX,new Document("organizationId",1).append("workflowDefinitionId",1));
                unique(db,CollectionNames.WORKFLOW_VERSIONS,VERSION_INDEX,new Document("organizationId",1)
                        .append("workflowDefinitionId",1).append("version",1));
                unique(db,JOURNAL,EVENT_INDEX,new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1));
                unique(db,JOURNAL,"eventId_1",new Document("eventId",1));
                unique(db,DELIVERY,DELIVERY_INDEX,new Document("partitionType",1).append("partitionScopeId",1).append("eventId",1).append("sinkId",1));
                db.getCollection(SCHEMA).insertOne(McpCatalogAccessStore.preparationMarker());
                String t1=seedTenant(db,one,now,"a"),t2=seedTenant(db,two,now,"b");
                seedTool(db,one,"alpha","one-alpha");seedTool(db,one,"beta","one-beta");
                seedTool(db,two,"alpha","two-alpha");seedTool(db,two,"foreign","two-foreign");
                UUID op=UUID.randomUUID();
                var first=store.discover(new McpCatalogAccessStore.Request(t1,null,op,1)).orElseThrow();
                assertEquals(List.of(new McpTenantDiscovery.Tool("alpha",1)),first.tools());assertEquals("alpha",first.nextAfterName());
                assertTrue(store.discover(new McpCatalogAccessStore.Request(t1,null,op,1)).isEmpty());
                var second=store.discover(new McpCatalogAccessStore.Request(t1,first.nextAfterName(),UUID.randomUUID(),20)).orElseThrow();
                assertEquals(List.of(new McpTenantDiscovery.Tool("beta",1)),second.tools());assertNull(second.nextAfterName());
                var foreign=store.discover(new McpCatalogAccessStore.Request(t2,null,UUID.randomUUID(),20)).orElseThrow();
                assertEquals(List.of(new McpTenantDiscovery.Tool("alpha",1),new McpTenantDiscovery.Tool("foreign",1)),foreign.tools());
                assertEquals(3,db.getCollection(JOURNAL).countDocuments());
                assertEquals(3,db.getCollection(DELIVERY).countDocuments());
                assertEquals(2,db.getCollection(JOURNAL).countDocuments(eq("organizationId",one)));
                for(var audit:db.getCollection(JOURNAL).find()){
                    String json=audit.toJson();
                    assertFalse(json.contains(t1));assertFalse(json.contains(t2));
                    assertFalse(json.contains("alpha"));assertFalse(json.contains("foreign"));
                    assertEquals("MCP_CATALOG_ACCESS_AUTHORIZED",audit.getString("action"));
                    assertEquals("ACCEPTED",audit.getString("outcome"));
                }
                db.getCollection(TOKENS).updateOne(eq("_id",McpServicePrincipalVerifier.digestForLookup(t1).orElseThrow()),set("revoked",true));
                assertTrue(store.discover(new McpCatalogAccessStore.Request(t1,null,UUID.randomUUID(),20)).isEmpty());
                db.getCollection(ScopedSourceWriteFence.COLLECTION).updateOne(eq("_id","org:"+two),set("state","PREPARED"));
                assertTrue(store.discover(new McpCatalogAccessStore.Request(t2,null,UUID.randomUUID(),20)).isEmpty());
                assertEquals(3,db.getCollection(JOURNAL).countDocuments());
                assertEquals(3,db.getCollection(DELIVERY).countDocuments());
            }finally{db.drop();Arrays.fill(key,(byte)0);}
        }
    }
    private static void unique(MongoDatabase db,String collection,String name,Document keys){
        db.getCollection(collection).createIndex(keys,new IndexOptions().name(name).unique(true));
    }
    private static String seedTenant(MongoDatabase db,String org,Instant now,String suffix){
        byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);
        String token="wap_mcp_v1_"+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);Arrays.fill(bytes,(byte)0);
        String digest=McpServicePrincipalVerifier.digestForLookup(token).orElseThrow();
        String credential="credential-"+suffix,subject="service-"+suffix;
        db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id",new ObjectId(org)));
        db.getCollection(TOKENS).insertOne(base(digest).append("organizationId",org).append("credentialId",credential)
                .append("credentialRevision",1L).append("revoked",false).append("notBefore",Date.from(now.minusSeconds(1)))
                .append("expiresAt",Date.from(now.plusSeconds(300))));
        db.getCollection(CREDENTIALS).insertOne(base(credential).append("organizationId",org).append("subjectId",subject)
                .append("revision",1L).append("subjectRevision",1L).append("policyRevision",1L)
                .append("currentDigest",digest).append("enabled",true).append("scopes",List.of("DISCOVER")));
        db.getCollection(ORGANIZATIONS).insertOne(base(org).append("revision",1L).append("enabled",true)
                .append("inboundEnabled",true).append("scopes",List.of("DISCOVER")));
        db.getCollection(SUBJECTS).insertOne(base(org+":"+subject).append("organizationId",org).append("subjectId",subject)
                .append("revision",1L).append("enabled",true).append("scopes",List.of("DISCOVER")));
        db.getCollection(READY).insertOne(base(org).append("ready",true).append("discoveryFenceReady",true));
        db.getCollection(ScopedSourceWriteFence.COLLECTION).insertOne(new Document("_id","org:"+org)
                .append("protocol",1).append("state","READY").append("authorityRevision",1L).append("serialization",0L));
        return token;
    }
    private static Document base(String id){return new Document("_id",id).append("schemaVersion",1).append("discoverySequence",0L);}
    private static void seedTool(MongoDatabase db,String org,String name,String workflow){
        db.getCollection(ACTIVE).insertOne(base(workflow).append("organizationId",org).append("workflowDefinitionId",workflow)
                .append("toolName",name).append("pinnedVersion",1).append("active",true));
        db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).insertOne(new Document("_id",workflow).append("organizationId",org)
                .append("status","PUBLISHED").append("publishedVersion",1));
        db.getCollection(CollectionNames.WORKFLOW_VERSIONS).insertOne(new Document("organizationId",org)
                .append("workflowDefinitionId",workflow).append("version",1).append("snapshotType","PUBLISHED").append("inputs",List.of())
                .append("trigger",new Document("type","MCP").append("mcp",new Document("active",true)
                        .append("toolName",name).append("responseMode","EXECUTION_ID"))));
    }
}
