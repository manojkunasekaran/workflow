package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.app.common.model.trigger.*;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import com.app.persistence.admission.AdmissionTransactionRunner;
import com.app.persistence.admission.McpAdmissionStore;
import com.app.persistence.admission.McpCatalogAccessStore;
import com.mongodb.event.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import com.fasterxml.jackson.databind.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.app.persistence.mcp.MongoMcpTenantCatalog.*;
import static com.app.persistence.mcp.MongoMcpCredentialStore.*;
import static com.app.persistence.mcp.MongoMcpInvocationFence.FENCE_READY;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class QaScopedMcpTransportMongoIT {
    private static final Clock CLOCK=Clock.fixed(Instant.parse("2026-12-31T00:00:00Z"),ZoneOffset.UTC);
    private static final String INV_FENCE=MongoMcpInvocationFence.FENCE;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String LIST="{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}";
    private static final String KEY="synthetic_key_0001";
    @Test void actualSdkStatelessServletReverifiesScopedBearerAndAdmitsEmptyInputOnly() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);assertTrue(port.matches("[0-9]{1,5}"));
        int number=Integer.parseInt(port);assertTrue(number>0&&number<=65535);
        try(MongoClient client=MongoClients.create("mongodb://127.0.0.1:"+number
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000")) {
            Document hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            MongoDatabase db=client.getDatabase("wap_qa_mcp_transport_"+UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for(String collection:List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY,ACTIVE,READY,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,CollectionNames.WORKFLOW_EXECUTIONS,
                        "execution_admissions","execution_usage_buckets","execution_dispatch_outbox","execution_policy_guards"))
                    db.createCollection(collection);
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("toolName",1),unique(NAME_INDEX));
                db.getCollection(ACTIVE).createIndex(new Document("organizationId",1).append("workflowDefinitionId",1),unique(WORKFLOW_INDEX));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS).createIndex(new Document("organizationId",1)
                        .append("workflowDefinitionId",1).append("version",1),unique(VERSION_INDEX));
                db.getCollection("execution_admissions").createIndex(new Document("rootExecutionId",1),unique("qa_root_unique"));
                db.getCollection("execution_usage_buckets").createIndex(new Document("scopeType",1).append("scopeId",1)
                        .append("pool",1).append("metric",1).append("zone",1).append("windowStartUtc",1).append("windowEndUtc",1),unique("qa_usage_unique"));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("operationEventKey",1),unique("qa_event_operation_unique"));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),unique("qa_event_id_unique"));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),unique("qa_delivery_unique"));
                db.getCollection("execution_dispatch_outbox").createIndex(new Document("executionId",1).append("wakeGeneration",1),unique("qa_dispatch_unique"));
                for(String org:List.of("org-a","org-b")){
                    seedAuthority(db,org);
                    db.getCollection(READY).insertOne(new Document("_id",org).append("schemaVersion",1)
                            .append("ready",true).append(FENCE_READY,true).append(INV_FENCE,0L));
                    db.getCollection("execution_policy_guards").insertOne(new Document("_id",org).append("state","ACTIVE")
                            .append("revision",1L).append("zone","UTC").append("daily",1L).append("monthly",1L)
                            .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                }
                var template=new MongoTemplate(client,db.getName());
                String wfA=seedTool(db,template,"org-a","shared",2);
                String wfB=seedTool(db,template,"org-b","shared",7);
                seedTool(db,template,"org-a","only-a",3);
                String onlyB=seedTool(db,template,"org-b","only-b",8);
                var issuer=new MongoMcpCredentialStore(client,db,CLOCK,Duration.ofDays(1));
                var adminA=new Admin("org-a","admin",5);
                var a=issuer.issue(new Issue(adminA,"op-a","cred-a","subject",Set.of(Scope.DISCOVER,Scope.INVOKE),Duration.ofHours(1)));
                var b=issuer.issue(new Issue(new Admin("org-b","admin",5),"op-b","cred-b","subject",Set.of(Scope.DISCOVER,Scope.INVOKE),Duration.ofHours(1)));
                var discover=issuer.issue(new Issue(adminA,"op-read","cred-read","subject",Set.of(Scope.DISCOVER),Duration.ofHours(1)));
                assertEquals(Decision.ISSUED,a.decision());assertEquals(Decision.ISSUED,b.decision());assertEquals(Decision.ISSUED,discover.decision());
                for(String name:List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,ACTIVE,CollectionNames.WORKFLOW_DEFINITIONS))
                    db.getCollection(name).updateMany(new Document(),set(INV_FENCE,0L));
                byte[] fixtureKey=new byte[32];Arrays.fill(fixtureKey,(byte)53);
                var verifier=new McpServicePrincipalVerifier(new MongoMcpGrantLookup(client,db),CLOCK);
                var discovery=new McpCatalogAccessStore(client,db.getName(),CLOCK,
                        new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(5)),fixtureKey);
                var store=new McpAdmissionStore(client,db.getName(),CLOCK,new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(5)),fixtureKey);
                var factory=new TomcatServletWebServerFactory(0);
                factory.setAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}));
                var server=factory.getWebServer(context->context.addServlet("qaSdk",new QaScopedMcpServlet(verifier,discovery,store)).addMapping(QaScopedMcpServlet.ENDPOINT));
                try(var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()){
                    server.start();String base="http://127.0.0.1:"+server.getPort()+QaScopedMcpServlet.ENDPOINT;
                    String op="synthetic_catalog_op_01";
                    // Actual journal and delivery schema failures roll back fence writes and disclose nothing.
                    db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document("action",new Document("$ne","MCP_CATALOG_ACCESS_AUTHORIZED")))
                            .append("validationLevel","strict").append("validationAction","error"));
                    assertDenied(post(http,base,a.token(),LIST,op));
                    db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));
                    db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document("sinkId","DENY_TEST"))
                            .append("validationLevel","strict").append("validationAction","error"));
                    assertDenied(post(http,base,a.token(),LIST,op));
                    db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document()));
                    assertEquals(3L,db.getCollection(JOURNAL).countDocuments());
                    assertEquals(3L,db.getCollection(DELIVERY).countDocuments());
                    assertEquals(0L,db.getCollection(CREDENTIALS).find(eq("_id","cred-a")).first().getLong(INV_FENCE));
                    assertEquals(0L,db.getCollection(READY).find(eq("_id","org-a")).first().getLong(INV_FENCE));
                    assertNames(post(http,base,a.token(),LIST,op),Set.of("only-a","shared"));
                    assertDenied(post(http,base,a.token(),LIST,op)); // duplicate cannot renew catalog data
                    assertNames(post(http,base,b.token(),LIST,op),Set.of("only-b","shared")); // same caller op separate tenant
                    assertUnauthorized(post(http,base,a.token(),LIST,null));
                    assertEquals(2L,db.getCollection(JOURNAL).countDocuments(eq("action","MCP_CATALOG_ACCESS_AUTHORIZED")));
                    for(Document event:db.getCollection(JOURNAL).find(eq("action","MCP_CATALOG_ACCESS_AUTHORIZED"))) {
                        String raw=event.toJson();assertFalse(raw.contains(op));assertFalse(raw.contains("shared"));
                        assertFalse(raw.contains("only-a"));assertFalse(raw.contains("only-b"));
                        assertFalse(raw.contains(a.token()));assertFalse(raw.contains(b.token()));
                        assertEquals(1L,db.getCollection(DELIVERY).countDocuments(eq("eventId",event.get("eventId"))));
                    }
                    assertUnauthorized(post(http,base,null,LIST,"synthetic_catalog_op_02"));
                    assertUnauthorized(post(http,base,"invalid",LIST,"synthetic_catalog_op_02"));
                    String forged="wap_mcp_v1_"+Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
                    assertUnauthorized(post(http,base,forged,LIST,"synthetic_catalog_op_02"));
                    assertUnauthorized(post(http,base,a.token(),call("shared","{\"unexpected\":\"synthetic\"}"),KEY));
                    assertUnauthorized(post(http,base,a.token(),call("shared","{}"),null));
                    assertUnauthorized(post(http,base,discover.token(),call("shared","{}"),KEY));
                    assertUnauthorized(post(http,base,a.token(),LIST.replace("\"id\":1","\"id\":1,\"id\":2"),"synthetic_catalog_op_02"));
                    assertUnauthorized(send(http,base,a.token(),LIST,"synthetic_catalog_op_02","X-Organization-Id","org-b"));
                    assertUnauthorized(send(http,base,a.token(),LIST,"synthetic_catalog_op_02","Authorization","Bearer "+b.token()));
                    assertDenied(post(http,base,a.token(),call("only-b","{}"),KEY));
                    assertEquals(0L,db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).countDocuments());
                    assertEquals(0L,db.getCollection("execution_usage_buckets").countDocuments());
                    assertEquals(5L,db.getCollection(JOURNAL).countDocuments());
                    String rootA=root(post(http,base,a.token(),call("shared","{}"),KEY));
                    assertEquals(rootA,root(post(http,base,a.token(),call("shared","{}"),KEY)));
                    String rootB=root(post(http,base,b.token(),call("shared","{}"),KEY));
                    assertNotEquals(rootA,rootB);
                    Document rowA=db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).find(eq("_id",rootA)).first();
                    Document rowB=db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).find(eq("_id",rootB)).first();
                    assertEquals("org-a",rowA.getString("organizationId"));assertEquals(wfA,rowA.getString("workflowDefinitionId"));assertEquals(2,rowA.getInteger("workflowVersion"));
                    assertEquals("org-b",rowB.getString("organizationId"));assertEquals(wfB,rowB.getString("workflowDefinitionId"));assertEquals(7,rowB.getInteger("workflowVersion"));
                    assertEquals("QUEUED",rowA.getString("status"));assertEquals("QUEUED",rowB.getString("status"));
                    assertFalse(rowA.toJson().contains(a.token()));assertFalse(rowB.toJson().contains(b.token()));
                    assertEquals(2L,db.getCollection("execution_dispatch_outbox").countDocuments());
                    assertEquals(2L,db.getCollection("execution_admissions").countDocuments());
                    assertEquals(4L,db.getCollection("execution_usage_buckets").countDocuments());
                    assertEquals(7L,db.getCollection(JOURNAL).countDocuments());
                    assertDenied(post(http,base,a.token(),call("shared","{}"),"synthetic_key_0002"));
                    // Alter one test-only immutable snapshot to simulate unsupported mapped catalog
                    // metadata, not a production publication. No false empty schema should be emitted.
                    db.getCollection(CollectionNames.WORKFLOW_VERSIONS).updateOne(eq("workflowDefinitionId",onlyB),set("trigger.mcp.responseMode","TASK_OUTPUT"));
                    assertDenied(post(http,base,b.token(),LIST,"synthetic_catalog_op_03"));
                    assertNames(post(http,base,a.token(),LIST,"synthetic_catalog_op_03"),Set.of("only-a","shared"));
                    // Expired clock cannot authorize any catalog release or create event.
                    var expired=new McpCatalogAccessStore(client,db.getName(),Clock.offset(CLOCK,Duration.ofHours(2)),
                            new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(5)),fixtureKey);
                    assertTrue(expired.discover(new McpCatalogAccessStore.Request(a.token(),null,"synthetic_expired_op",20)).isEmpty());
                    assertEquals(8L,db.getCollection(JOURNAL).countDocuments());
                    // Hold a real stale discovery snapshot, then revoke via actual issuer on independent client.
                    assertRevokeRace(number,db,issuer,adminA,discover.token(),fixtureKey);
                    assertEquals(9L,db.getCollection(JOURNAL).countDocuments());
                    assertEquals(Decision.REVOKED,issuer.revoke(new Revoke(adminA,"revoke-a","cred-a",1)).decision());
                    assertUnauthorized(post(http,base,a.token(),LIST,"synthetic_catalog_op_04"));
                    assertUnauthorized(post(http,base,a.token(),call("shared","{}"),KEY));
                    assertEquals(2L,db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).countDocuments());
                    assertEquals(10L,db.getCollection(JOURNAL).countDocuments());
                    assertEquals(10L,db.getCollection(DELIVERY).countDocuments());
                    System.out.println("PASS: audited SDK discovery, scoped single-use operation, journal/delivery rollback, actual revoke conflict, no duplicate disclosure; roots still queued");
                } finally {server.stop();}
            } finally {db.drop();}
        }
    }
    private static void assertRevokeRace(int port,MongoDatabase db,MongoMcpCredentialStore issuer,Admin admin,
                                         String token,byte[] key) throws Exception {
        AtomicInteger conflicts=new AtomicInteger(), firstRequest=new AtomicInteger(-1);
        AtomicBoolean armed=new AtomicBoolean(true);
        CountDownLatch snapshot=new CountDownLatch(1), release=new CountDownLatch(1);
        var settings=MongoClientSettings.builder().applyConnectionString(new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000"))
                .addCommandListener(new CommandListener(){
                    @Override public void commandStarted(CommandStartedEvent event){
                        // Inspect only command-name and transactional start flag, not filter/token.
                        if("find".equals(event.getCommandName()) && event.getCommand().containsKey("startTransaction")
                                && armed.compareAndSet(true,false)) firstRequest.set(event.getRequestId());
                    }
                    @Override public void commandSucceeded(CommandSucceededEvent event){
                        if(event.getRequestId()==firstRequest.get()){
                            snapshot.countDown();
                            try {if(!release.await(8,TimeUnit.SECONDS))throw new AssertionError("fixture gate timeout");}
                            catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AssertionError("fixture interrupted");}
                        }
                    }
                    @Override public void commandFailed(CommandFailedEvent event){
                        if("update".equals(event.getCommandName())&&event.getThrowable() instanceof MongoException ex&&ex.getCode()==112)
                            conflicts.incrementAndGet();
                    }
                }).build();
        try(MongoClient separate=MongoClients.create(settings);var workers=Executors.newSingleThreadExecutor()){
            var access=new McpCatalogAccessStore(separate,db.getName(),CLOCK,
                    new AdmissionTransactionRunner.Limits(1,2,Duration.ofSeconds(8)),key);
            var future=workers.submit(()->access.discover(new McpCatalogAccessStore.Request(token,null,"synthetic_race_op_01",20)));
            try{
                assertTrue(snapshot.await(8,TimeUnit.SECONDS));
                assertEquals(Decision.REVOKED,issuer.revoke(new Revoke(admin,"revoke-read","cred-read",1)).decision());
            }finally{release.countDown();}
            assertTrue(future.get(8,TimeUnit.SECONDS).isEmpty());
            assertEquals(1,conflicts.get(),"actual stale transaction must conflict on a real mutable authority row");
            assertEquals(0L,db.getCollection(CREDENTIALS).find(eq("_id","cred-read")).first().getLong(INV_FENCE));
            assertEquals(3L,db.getCollection(JOURNAL).countDocuments(eq("action","MCP_CATALOG_ACCESS_AUTHORIZED")));
        }
    }

    private static String call(String tool,String args){
        return "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\""+tool+"\",\"arguments\":"+args+"}}";
    }
    private static HttpResponse<String> post(HttpClient client,String base,String token,String body,String key) throws Exception {
        return send(client,base,token,body,key,null,null);
    }
    private static HttpResponse<String> send(HttpClient client,String base,String token,String body,String key,String extra,String value) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base)).timeout(Duration.ofSeconds(8))
                .header("Content-Type","application/json").header("Accept","application/json, text/event-stream");
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(key!=null)request.header("X-WAP-Idempotency-Key",key);
        if(extra!=null)request.header(extra,value);
        var reply=client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals("no-store",reply.headers().firstValue("Cache-Control").orElse(""));
        if(token!=null)assertFalse(reply.body().contains(token));
        return reply;
    }
    private static void assertNames(HttpResponse<String> response,Set<String> expected) throws Exception {
        assertEquals(200,response.statusCode());JsonNode body=JSON.readTree(response.body());assertFalse(body.hasNonNull("error"));
        Set<String> names=new HashSet<>();for(JsonNode tool:body.path("result").path("tools")){
            names.add(tool.path("name").textValue());assertEquals(false,tool.path("inputSchema").path("additionalProperties").booleanValue());
            assertTrue(tool.path("inputSchema").path("properties").isEmpty());}
        assertEquals(expected,names);
    }
    private static void assertUnauthorized(HttpResponse<String> response){
        assertEquals(404,response.statusCode());assertEquals("{\"message\":\"MCP request unavailable\"}",response.body());
    }
    private static void assertDenied(HttpResponse<String> response) throws Exception {
        assertEquals(200,response.statusCode());JsonNode body=JSON.readTree(response.body());
        assertEquals("MCP request unavailable",body.path("error").path("message").textValue());assertFalse(body.hasNonNull("result"));
    }
    private static String root(HttpResponse<String> response) throws Exception {
        assertEquals(200,response.statusCode());JsonNode json=JSON.readTree(response.body());assertFalse(json.hasNonNull("error"));
        String root=json.path("result").path("content").get(0).path("text").textValue();assertNotNull(root);return root;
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
    private static IndexOptions unique(String name){return new IndexOptions().name(name).unique(true).collation(Collation.builder().locale("simple").build());}
}
