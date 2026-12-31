package com.app.persistence.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.mongodb.*;
import com.mongodb.client.*;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.app.persistence.mcp.MongoMcpCredentialStore.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class MongoMcpCredentialStoreIT {
    private static final Instant NOW = Instant.parse("2026-12-31T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW,ZoneOffset.UTC);
    private static final Duration MAX = Duration.ofDays(30);
    private static final Admin ADMIN = new Admin("org-a","admin",5L);

    @Test void issueRevokeAndAtomicDenialsCollisionConcurrencyAndAuditRollback() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        String uri = "mongodb://127.0.0.1:" + number + "/?directConnection=true&replicaSet=wap-qa-rs"
                + "&w=majority&journal=true&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000";
        try (MongoClient client = MongoClients.create(uri); MongoClient other = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            String name = "wap_qa_mcp_issue_" + UUID.randomUUID().toString().replace("-","");
            MongoDatabase db = client.getDatabase(name).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String c : List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY))
                    db.createCollection(c);
                seed(db,"org-a");
                seed(db,"org-b");
                var store = new MongoMcpCredentialStore(client,db,CLOCK,MAX);
                var otherStore = new MongoMcpCredentialStore(other,other.getDatabase(name),CLOCK,MAX);
                var verifier = new McpServicePrincipalVerifier(new MongoMcpGrantLookup(client,db),CLOCK);

                // Every denial rolls back guard touches and leaves business/audit collections empty.
                deny(store.issue(issue(new Admin("org-a","admin",4L),"stale-admin","bad","subject",
                        Set.of(Scope.DISCOVER),MAX)));
                deny(store.issue(issue(new Admin("org-a","other-admin",5L),"unknown-admin","bad","subject",
                        Set.of(Scope.DISCOVER),MAX)));
                deny(store.issue(issue(ADMIN,"scope","bad","subject",Set.of(Scope.INVOKE),MAX)));
                deny(store.issue(issue(ADMIN,"foreign-subject","bad","foreign",Set.of(Scope.DISCOVER),MAX)));
                deny(store.issue(issue(ADMIN,"too-long","bad","subject",Set.of(Scope.DISCOVER),MAX.plusMillis(1))));
                deny(store.issue(issue(ADMIN,"too-short","bad","subject",Set.of(Scope.DISCOVER),Duration.ZERO)));
                db.getCollection(ADMINS).updateOne(eq("_id","org-a:admin"),set("canManageMcpCredentials",false));
                deny(store.issue(command("admin-disabled","bad")));
                db.getCollection(ADMINS).updateOne(eq("_id","org-a:admin"),set("canManageMcpCredentials",true));
                db.getCollection(SUBJECTS).updateOne(eq("_id","org-a:subject"),set("enabled",false));
                deny(store.issue(command("subject-disabled","bad")));
                db.getCollection(SUBJECTS).updateOne(eq("_id","org-a:subject"),set("enabled",true));
                db.getCollection(ORGANIZATIONS).updateOne(eq("_id","org-a"),set("inboundEnabled",false));
                deny(store.issue(command("policy-disabled","bad")));
                db.getCollection(ORGANIZATIONS).updateOne(eq("_id","org-a"),set("inboundEnabled",true));
                db.getCollection(ORGANIZATIONS).updateOne(eq("_id","org-a"),set(FENCE,0)); // malformed Int32
                deny(store.issue(command("malformed-fence","bad")));
                db.getCollection(ORGANIZATIONS).updateOne(eq("_id","org-a"),set(FENCE,0L));
                assertCounts(db,0,0,0,0);
                assertFences(db,0L,0L,0L);

                Result issued = store.issue(command("issue-1","credential-1"));
                assertEquals(Decision.ISSUED,issued.decision());
                assertNotNull(issued.token());
                assertFalse(issued.toString().contains(issued.token()));
                String digest = McpServicePrincipalVerifier.digestForLookup(issued.token()).orElseThrow();
                var principal = verifier.verify(issued.token(),Scope.DISCOVER).orElseThrow();
                assertEquals("org-a",principal.organizationId());
                assertEquals("credential-1",principal.credentialId());
                assertEquals(1L,principal.credentialRevision());
                assertTrue(verifier.verify(issued.token(),Scope.INVOKE).isEmpty());
                assertEquals(NOW.plus(MAX),principal.expiresAt());
                var expired = new McpServicePrincipalVerifier(new MongoMcpGrantLookup(client,db),
                        Clock.fixed(NOW.plus(MAX),ZoneOffset.UTC));
                assertTrue(expired.verify(issued.token(),Scope.DISCOVER).isEmpty());
                assertCounts(db,1,1,1,1);
                assertFences(db,1L,1L,1L);
                for (String c : List.of(ADMINS,TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS,JOURNAL,DELIVERY)) {
                    for (Document row : db.getCollection(c).find())
                        assertFalse(row.toJson().contains(issued.token()),"plaintext persisted");
                }
                assertFalse(db.getCollection(JOURNAL).find().first().toJson().contains(digest),"digest leaked to audit");
                assertEquals("MCP_CREDENTIAL_ISSUED",db.getCollection(JOURNAL).find().first().getString("action"));
                assertEquals(operationKey("org-a","issue-1"),db.getCollection(DELIVERY).find().first().getString("eventId"));

                // Known duplicate operation or credential is never a plaintext replay.
                deny(store.issue(command("issue-1","different")));
                deny(store.issue(command("other-operation","credential-1")));
                deny(store.revoke(new Revoke(new Admin("org-b","admin",5L),"foreign-revoke","credential-1",1)));
                deny(store.revoke(new Revoke(ADMIN,"stale-revoke","credential-1",2)));
                assertCounts(db,1,1,1,1);
                assertFences(db,1L,1L,1L);
                assertTrue(verifier.verify(issued.token(),Scope.DISCOVER).isPresent());

                // A required delivery write rejects AFTER credential and ledger updates and journal insertion.
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document("status","NEVER"))
                        .append("validationLevel","strict").append("validationAction","error"));
                deny(store.revoke(new Revoke(ADMIN,"delivery-reject","credential-1",1)));
                assertTrue(verifier.verify(issued.token(),Scope.DISCOVER).isPresent());
                assertCounts(db,1,1,1,1);
                assertFences(db,1L,1L,1L);
                db.runCommand(new Document("collMod",DELIVERY).append("validator",new Document()));

                // A current tenant admin may revoke despite a disabled target subject.
                db.getCollection(SUBJECTS).updateOne(eq("_id","org-a:subject"),set("enabled",false));
                Result revoked = store.revoke(new Revoke(ADMIN,"revoke-1","credential-1",1));
                assertEquals(Decision.REVOKED,revoked.decision());
                assertNull(revoked.token());
                db.getCollection(SUBJECTS).updateOne(eq("_id","org-a:subject"),set("enabled",true));
                assertTrue(verifier.verify(issued.token(),Scope.DISCOVER).isEmpty());
                assertEquals(Boolean.TRUE,db.getCollection(TOKENS).find(eq("_id",digest)).first().get("revoked"));
                assertEquals(2L,db.getCollection(CREDENTIALS).find(eq("_id","credential-1")).first().get("revision"));
                assertEquals(Boolean.FALSE,db.getCollection(CREDENTIALS).find(eq("_id","credential-1")).first().get("enabled"));
                assertCounts(db,1,1,2,2);
                assertFences(db,2L,2L,1L);
                deny(store.revoke(new Revoke(ADMIN,"revoke-again","credential-1",2)));
                deny(store.issue(command("reuse-revoked-id","credential-1")));

                // Actual server validator rejects canonical audit after issuance writes; all rollback.
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document("action","NEVER"))
                        .append("validationLevel","strict").append("validationAction","error"));
                deny(store.issue(command("audit-reject","credential-rejected")));
                assertCounts(db,1,1,2,2);
                assertFences(db,2L,2L,1L);
                db.runCommand(new Document("collMod",JOURNAL).append("validator",new Document()));

                // Deterministic synthetic entropy collision; never use this RNG in production.
                SecureRandom repeated = new SecureRandom() {
                    @Override public void nextBytes(byte[] bytes) { Arrays.fill(bytes,(byte)23); }
                };
                var collision = new MongoMcpCredentialStore(client,db,CLOCK,MAX,repeated);
                Result fixed = collision.issue(command("collision-first","collision-credential"));
                assertEquals(Decision.ISSUED,fixed.decision());
                assertTrue(verifier.verify(fixed.token(),Scope.DISCOVER).isPresent());
                assertEquals(Decision.REVOKED,collision.revoke(new Revoke(ADMIN,"collision-revoke","collision-credential",1)).decision());
                deny(collision.issue(command("collision-second","never-reused-digest")));
                assertCounts(db,2,2,4,4);
                assertFences(db,4L,4L,2L);

                // Independent clients contend for one credential ID; exactly one durable issuance.
                CountDownLatch start = new CountDownLatch(1);
                ExecutorService pool = Executors.newFixedThreadPool(2);
                try {
                    Future<Result> one = pool.submit(() -> { start.await(); return store.issue(command("race-one","raced")); });
                    Future<Result> two = pool.submit(() -> { start.await(); return otherStore.issue(command("race-two","raced")); });
                    start.countDown();
                    Result r1=one.get(20,TimeUnit.SECONDS), r2=two.get(20,TimeUnit.SECONDS);
                    assertEquals(1,List.of(r1,r2).stream().filter(r -> r.decision()==Decision.ISSUED).count());
                    Result winner = r1.decision()==Decision.ISSUED ? r1 : r2;
                    Result loser = r1.decision()==Decision.ISSUED ? r2 : r1;
                    deny(loser);
                    assertEquals("raced",verifier.verify(winner.token(),Scope.DISCOVER).orElseThrow().credentialId());
                } finally { pool.shutdownNow(); }
                assertCounts(db,3,3,5,5);
                assertFences(db,5L,5L,3L);
                assertEquals(0,db.getCollection(CREDENTIALS).countDocuments(eq("_id","never-reused-digest")));
                assertEquals(0,db.getCollection(CREDENTIALS).countDocuments(eq("_id","credential-rejected")));
                System.out.println("PASS: actual staged issuance/revocation, tenant admin guard, scope/expiry, one concurrent winner, digest collision and atomic audit rollback");
            } finally { db.drop(); }
        }
    }

    private static Issue command(String op,String credential) {
        return issue(ADMIN,op,credential,"subject",Set.of(Scope.DISCOVER),MAX);
    }
    private static Issue issue(Admin admin,String op,String credential,String subject,Set<Scope> scopes,Duration time) {
        return new Issue(admin,op,credential,subject,scopes,time);
    }
    private static void deny(Result result) {
        assertEquals(Decision.DENIED,result.decision());
        assertNull(result.token());
    }
    private static void assertCounts(MongoDatabase db,long creds,long tokens,long journal,long deliveries) {
        assertEquals(creds,db.getCollection(CREDENTIALS).countDocuments());
        assertEquals(tokens,db.getCollection(TOKENS).countDocuments());
        assertEquals(journal,db.getCollection(JOURNAL).countDocuments());
        assertEquals(deliveries,db.getCollection(DELIVERY).countDocuments());
    }
    private static void assertFences(MongoDatabase db,long admin,long policy,long subject) {
        assertEquals(admin,db.getCollection(ADMINS).find(eq("_id","org-a:admin")).first().get(FENCE));
        assertEquals(policy,db.getCollection(ORGANIZATIONS).find(eq("_id","org-a")).first().get(FENCE));
        assertEquals(subject,db.getCollection(SUBJECTS).find(eq("_id","org-a:subject")).first().get(FENCE));
    }
    private static void seed(MongoDatabase db,String org) {
        db.getCollection(ADMINS).insertOne(new Document("_id",org+":admin").append("schemaVersion",1)
                .append("organizationId",org).append("actorRef","admin").append("revision",5L)
                .append("enabled",true).append("canManageMcpCredentials",true).append(FENCE,0L));
        db.getCollection(ORGANIZATIONS).insertOne(new Document("_id",org).append("schemaVersion",1).append("revision",4L)
                .append("enabled",true).append("inboundEnabled",true).append(FENCE,0L).append("scopes",List.of("DISCOVER","INVOKE")));
        db.getCollection(SUBJECTS).insertOne(new Document("_id",org+":subject").append("schemaVersion",1).append("organizationId",org)
                .append("subjectId","subject").append("revision",3L).append("enabled",true).append(FENCE,0L)
                .append("scopes",List.of("DISCOVER")));
        if (org.equals("org-b")) db.getCollection(SUBJECTS).insertOne(new Document("_id",org+":foreign").append("schemaVersion",1)
                .append("organizationId",org).append("subjectId","foreign").append("revision",3L).append("enabled",true)
                .append(FENCE,0L).append("scopes",List.of("DISCOVER")));
    }
}
