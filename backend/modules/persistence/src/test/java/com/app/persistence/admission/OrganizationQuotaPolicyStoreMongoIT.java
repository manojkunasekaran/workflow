package com.app.persistence.admission;

import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.OrganizationQuotaPolicyStore.Decision.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class OrganizationQuotaPolicyStoreMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits TRANSACTIONS =
            new AdmissionTransactionRunner.Limits(30, 3, Duration.ofSeconds(30));
    private static final String AUTH = "synthetic_quota_authority";

    @Test
    void tightenAtomicallyWithoutResettingAcceptedUsageAndSerializeCompetingWriters() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_quota_policy_" + UUID.randomUUID().toString().replace("-", "");
            var dbA = clientA.getDatabase(name);
            var dbB = clientB.getDatabase(name);
            var admissions = admissions(clientA, dbA, null);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                dbA.createCollection(AUTH);
                for (String org : List.of("orgA", "orgB", "orgRace", "orgAdminRace")) {
                    dbA.getCollection(GUARDS).insertOne(guard(org, 3L, 3L));
                    grant(dbA,org,"admin","QUOTA_ADMIN");
                    grant(dbA,org,"runner","EXECUTOR");
                }
                // A member can execute but must not edit quotas. Admin belongs to orgA only.
                grant(dbA,"orgA","adminA","QUOTA_ADMIN");
                var policy = policy(clientA, dbA, null);
                assertEquals(DENIED, policy.tighten(change("orgA","runner",1,1,1,1,1)).decision());
                assertEquals(DENIED, policy.tighten(change("orgB","adminA",1,1,1,1,1)).decision());
                assertNull(policy.tighten(change("unknown","adminA",1,1,1,1,1)).revision());
                assertEquals(0L, dbA.getCollection(JOURNAL).countDocuments());

                var accepted = admissions.admit(admission("orgA","first"));
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, accepted.decision());
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED, admissions.admit(admission("orgA","second")).decision());
                var countersBefore = dbA.getCollection(USAGE).find(eq("scopeId","orgA")).sort(new Document("_id",1))
                        .into(new java.util.ArrayList<>());
                assertEquals(2, countersBefore.size());
                var firstPolicyChange = policy.tighten(change("orgA","adminA",1,1,2,1,1));
                assertEquals(UPDATED, firstPolicyChange.decision());
                assertEquals(2L, firstPolicyChange.revision());
                Document a = dbA.getCollection(GUARDS).find(eq("_id","orgA")).first();
                assertEquals(2L,a.getLong("revision"));
                assertEquals(2L,a.getLong("admissionSequence"));
                assertEquals("UTC",a.getString("zone"));
                assertEquals(1L,a.getLong("daily"));
                assertEquals(2L,a.getLong("monthly"));
                assertEquals(1L,a.getLong("testDaily"));
                assertEquals(1L,a.getLong("testMonthly"));
                assertEquals(countersBefore,dbA.getCollection(USAGE).find(eq("scopeId","orgA")).sort(new Document("_id",1))
                        .into(new java.util.ArrayList<>()));
                assertEquals(ManualAdmissionStore.Decision.DAILY_QUOTA,admissions.admit(admission("orgA","third")).decision());
                var replay = admissions.admit(admission("orgA","first"));
                assertEquals(ManualAdmissionStore.Decision.REPLAYED,replay.decision());
                assertEquals(accepted.rootId(),replay.rootId());
                for (String collection : List.of(ADMISSIONS, ROOTS, OUTBOX))
                    assertEquals(2L,dbA.getCollection(collection).countDocuments(eq("organizationId","orgA")));
                assertEquals(NO_CHANGE,policy.tighten(change("orgA","adminA",2,1,2,1,1)).decision());
                assertEquals(CONFLICT,policy.tighten(change("orgA","adminA",1,0,0,0,0)).decision());
                assertEquals(INCREASE_NOT_ALLOWED,policy.tighten(change("orgA","adminA",2,1,3,1,1)).decision());
                assertEquals(INCREASE_NOT_ALLOWED,policy.tighten(change("orgA","adminA",2,1,2,1,2)).decision());
                assertEquals(a,dbA.getCollection(GUARDS).find(eq("_id","orgA")).first());
                Document audit = dbA.getCollection(JOURNAL).find(and(eq("organizationId","orgA"),
                        eq("action","QUOTA_POLICY_TIGHTENED"))).first();
                assertNotNull(audit);
                assertEquals("adminA",audit.getString("actorRef"));
                assertEquals("quota-policy-revision:2",audit.getString("operationEventKey"));
                assertEquals(2L,audit.getLong("policyVersion"));
                assertEquals(1L,audit.get("metadata",Document.class).getLong("previousRevision"));
                assertEquals(3L,audit.get("metadata",Document.class).get("previous",Document.class).getLong("daily"));
                assertEquals(1L,audit.get("metadata",Document.class).get("effective",Document.class).getLong("daily"));
                assertEquals(1L,policyEvents(dbA,"orgA"));
                assertEquals(1L,dbA.getCollection(DELIVERY).countDocuments(and(
                        eq("eventId",audit.getString("eventId")),eq("partitionScopeId","orgA"),eq("status","PENDING"))));
                dbA.getCollection(AUTH).deleteOne(eq("_id","orgA:adminA"));
                assertEquals(DENIED,policy.tighten(change("orgA","adminA",2,0,0,0,0)).decision());
                assertEquals(a,dbA.getCollection(GUARDS).find(eq("_id","orgA")).first());
                System.out.println("PASS: authorized cap tightening below accepted usage preserves both buckets, ledger and replay; denied/increase/stale/no-op unchanged, one audit and delivery");

                for (Document invalid : List.of(
                        guard("frozen",3L,3L).append("state","FROZEN"),
                        guard("staged",3L,3L).append("stagedTransition",null),
                        guard("pending",3L,3L).append("pendingEntitlement",true),
                        guard("badZone",3L,3L).append("zone","+01:00"),
                        guard("badRevision",3L,3L).append("revision",1),
                        guard("revisionOverflow",3L,3L).append("revision",Long.MAX_VALUE),
                        guard("badSequence",3L,3L).append("admissionSequence",Long.MAX_VALUE),
                        guard("badCaps",3L,3L).append("daily",List.of(3L)),
                        guard("badTenant",3L,3L).append("organizationId","orgB"),
                        guard("negativeCaps",3L,3L).append("testDaily",-1L))) {
                    String org = invalid.getString("_id");
                    grant(dbA,org,"admin","QUOTA_ADMIN");
                    dbA.getCollection(GUARDS).insertOne(invalid);
                    var result = policy.tighten(change(org,"admin",1,0,0,0,0));
                    assertEquals(UNAVAILABLE,result.decision());
                    assertNull(result.revision());
                    assertEquals(invalid,dbA.getCollection(GUARDS).find(eq("_id",org)).first());
                    assertEquals(0L,policyEvents(dbA,org));
                }
                grant(dbA,"missing","admin","QUOTA_ADMIN");
                assertEquals(UNAVAILABLE,policy.tighten(change("missing","admin",1,0,0,0,0)).decision());
                assertNull(dbA.getCollection(GUARDS).find(eq("_id","missing")).first());
                assertThrows(IllegalArgumentException.class,() -> change("orgA","bad actor!",2,1,1,1,1));
                assertThrows(IllegalArgumentException.class,() -> change("orgA","admin",0,1,1,1,1));
                assertThrows(IllegalArgumentException.class,() -> change("orgA","admin",1,-1,1,1,1));

                // Both actual server-side validation failures occur after the provisional guard update;
                // delivery failure additionally occurs after the provisional canonical journal insert.
                Document initialB = dbA.getCollection(GUARDS).find(eq("_id","orgB")).first();
                for (String collection : List.of(JOURNAL,DELIVERY)) {
                    Document deny = collection.equals(JOURNAL)
                            ? new Document("action",new Document("$ne","QUOTA_POLICY_TIGHTENED"))
                            : new Document("partitionScopeId",new Document("$ne","orgB"));
                    dbA.runCommand(new Document("collMod",collection).append("validator",deny));
                    assertEquals(UNAVAILABLE,policy.tighten(change("orgB","admin",1,0,0,0,0)).decision());
                    assertEquals(initialB,dbA.getCollection(GUARDS).find(eq("_id","orgB")).first());
                    assertEquals(0L,policyEvents(dbA,"orgB"));
                    assertEquals(0L,dbA.getCollection(DELIVERY).countDocuments(eq("partitionScopeId","orgB")));
                    dbA.runCommand(new Document("collMod",collection).append("validator",new Document()));
                }

                // Zero is a real cap (not unlimited), including when no bucket exists.
                assertEquals(UPDATED,policy.tighten(change("orgB","admin",1,0,0,0,0)).decision());
                assertEquals(ManualAdmissionStore.Decision.DAILY_QUOTA,admissions.admit(admission("orgB","blocked")).decision());
                assertEquals(0L,dbA.getCollection(USAGE).countDocuments(eq("scopeId","orgB")));
                assertEquals(0L,dbA.getCollection(ADMISSIONS).countDocuments(eq("organizationId","orgB")));
                System.out.println("PASS: missing/frozen/staged/malformed guards fail closed; real journal and delivery rejection roll back guard, zero cap denies new roots");

                var pool = Executors.newFixedThreadPool(2);
                try {
                    // The synthetic permission read establishes both snapshots before the latch.
                    // Two independently connected transactions cannot both win expected revision 1.
                    var adminBarrier = new CountDownLatch(2);
                    var pA = policy(clientA,dbA,adminBarrier);
                    var pB = policy(clientB,dbB,adminBarrier);
                    var editA = pool.submit(() -> pA.tighten(change("orgAdminRace","admin",1,1,2,1,1)));
                    var editB = pool.submit(() -> pB.tighten(change("orgAdminRace","admin",1,2,1,1,1)));
                    var first = editA.get(40,TimeUnit.SECONDS);
                    var second = editB.get(40,TimeUnit.SECONDS);
                    assertEquals(1,List.of(first.decision(),second.decision()).stream().filter(d -> d == UPDATED).count());
                    assertEquals(1,List.of(first.decision(),second.decision()).stream().filter(d -> d == CONFLICT).count());
                    assertEquals(2L,dbA.getCollection(GUARDS).find(eq("_id","orgAdminRace")).first().getLong("revision"));
                    assertEquals(1L,policyEvents(dbA,"orgAdminRace"));

                    assertEquals(ManualAdmissionStore.Decision.ACCEPTED,
                            admissions.admit(admission("orgRace","first")).decision());
                    var raceBarrier = new CountDownLatch(2);
                    var p = policy(clientA,dbA,raceBarrier);
                    var concurrentAdmissions = admissions(clientB,dbB,raceBarrier);
                    var edit = pool.submit(() -> p.tighten(change("orgRace","admin",1,1,1,1,1)));
                    var run = pool.submit(() -> concurrentAdmissions.admit(admission("orgRace","competing")));
                    assertEquals(UPDATED,edit.get(40,TimeUnit.SECONDS).decision());
                    var admitted = run.get(40,TimeUnit.SECONDS);
                    assertTrue(List.of(ManualAdmissionStore.Decision.ACCEPTED,ManualAdmissionStore.Decision.DAILY_QUOTA)
                            .contains(admitted.decision()));
                    long acceptedCount = admitted.decision() == ManualAdmissionStore.Decision.ACCEPTED ? 2L : 1L;
                    Document latest = dbA.getCollection(GUARDS).find(eq("_id","orgRace")).first();
                    assertEquals(2L,latest.getLong("revision"));
                    assertEquals(acceptedCount,latest.getLong("admissionSequence"));
                    assertEquals(1L,latest.getLong("daily"));
                    assertEquals(1L,latest.getLong("monthly"));
                    assertEquals(acceptedCount,dbA.getCollection(ADMISSIONS).countDocuments(eq("organizationId","orgRace")));
                    assertEquals(acceptedCount,dbA.getCollection(ADMISSIONS).countDocuments(and(
                            eq("organizationId","orgRace"),eq("policyRevision",1L))));
                    assertEquals(2L,dbA.getCollection(USAGE).countDocuments(eq("scopeId","orgRace")));
                    for (Document bucket : dbA.getCollection(USAGE).find(eq("scopeId","orgRace")))
                        assertEquals(acceptedCount,bucket.getLong("count"));
                    assertEquals(ManualAdmissionStore.Decision.DAILY_QUOTA,admissions.admit(admission("orgRace","late")).decision());
                    assertEquals(1L,policyEvents(dbA,"orgRace"));
                    System.out.println("PASS: two-client admin CAS exactly one winner; concurrent admission serialized with cap edit, subsequent admission denied without counter reset");
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
                }
            } finally {
                dbA.drop();
            }
        }
    }

    private static OrganizationQuotaPolicyStore policy(MongoClient client, MongoDatabase db, CountDownLatch barrier) {
        return new OrganizationQuotaPolicyStore(client, db.getName(), CLOCK, TRANSACTIONS,
                (session, org, actor) -> {
                    boolean allowed = permission(db,session,org,actor,"QUOTA_ADMIN");
                    if (allowed) await(barrier);
                    return allowed;
                });
    }

    private static ManualAdmissionStore admissions(MongoClient client, MongoDatabase db, CountDownLatch barrier) {
        byte[] key = new byte[32]; // isolated synthetic key, not a deployment default
        java.util.Arrays.fill(key,(byte) 37);
        return new ManualAdmissionStore(client, db.getName(), CLOCK, TRANSACTIONS,key,
                new ManualAdmissionStore.Authorization() {
                    public Pin resolveNew(ClientSession session, ManualAdmissionStore.Command command) {
                        if (!permission(db,session,command.organizationId(),command.actorRef(),"EXECUTOR")) return null;
                        await(barrier);
                        return new Pin("definition",1);
                    }
                    public boolean canReadExisting(ClientSession session, ManualAdmissionStore.Command command,
                                                   String rootId, Pin pin) {
                        return permission(db,session,command.organizationId(),command.actorRef(),"EXECUTOR");
                    }
                });
    }

    private static void await(CountDownLatch barrier) {
        if (barrier == null) return;
        barrier.countDown();
        try {
            if (!barrier.await(10,TimeUnit.SECONDS)) throw new IllegalStateException("QA concurrency timeout");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("QA concurrency interrupted");
        }
    }

    private static boolean permission(MongoDatabase db, ClientSession session,String org,String actor,String role) {
        return db.getCollection(AUTH).find(session,and(eq("_id",org + ":" + actor),
                eq("organizationId",org),eq("actorRef",actor),eq("role",role))).first() != null;
    }

    private static void grant(MongoDatabase db,String org,String actor,String role) {
        db.getCollection(AUTH).insertOne(new Document("_id",org + ":" + actor)
                .append("organizationId",org).append("actorRef",actor).append("role",role));
    }

    private static long policyEvents(MongoDatabase db,String org) {
        return db.getCollection(JOURNAL).countDocuments(and(eq("organizationId",org),eq("action","QUOTA_POLICY_TIGHTENED")));
    }

    private static OrganizationQuotaPolicyStore.Command change(String org,String actor,long revision,
                                                                 long daily,long monthly,long testDaily,long testMonthly) {
        return new OrganizationQuotaPolicyStore.Command(org,actor,revision,
                new ExecutionQuotaPolicy.Limits(daily,monthly),new ExecutionQuotaPolicy.Limits(testDaily,testMonthly));
    }

    private static ManualAdmissionStore.Command admission(String org,String key) {
        return new ManualAdmissionStore.Command(org,"runner","workflow",null,key);
    }

    private static Document guard(String org,long daily,long monthly) {
        return new Document("_id",org).append("state","ACTIVE").append("revision",1L)
                .append("zone","UTC").append("daily",daily).append("monthly",monthly)
                .append("testDaily",2L).append("testMonthly",2L).append("admissionSequence",0L);
    }
}
