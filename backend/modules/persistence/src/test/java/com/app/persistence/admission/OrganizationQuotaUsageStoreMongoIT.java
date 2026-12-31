package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.mongodb.ConnectionString;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.OrganizationQuotaUsageStore.Decision.*;
import static com.app.persistence.admission.UsageBucketIdentity.Metric.*;
import static com.app.common.model.quota.ExecutionQuotaPolicy.Pool.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class OrganizationQuotaUsageStoreMongoIT {
    private static final Instant SPRING = Instant.parse("2026-03-08T07:00:00Z");
    private static final String NY = "America/New_York";
    private static final AdmissionTransactionRunner.Limits TRANSACTIONS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));
    private static final String AUTH = "synthetic_usage_authority";
    private static final byte[] KEY = key((byte)42);

    @Test
    void realSnapshotReadsExactCalendarBucketsWithoutMutationsOrForeignDisclosure() throws Exception {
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
        try (var clientA = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = clientA.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name = "wap_qa_usage_projection_" + UUID.randomUUID().toString().replace("-","");
            var dbA = clientA.getDatabase(name);
            var dbB = clientB.getDatabase(name);
            var clock = new MutableClock(SPRING);
            var admissions = admissions(clientA,dbA);
            var policy = policy(clientA,dbA);
            try {
                admissions.createSchemaForVerifiedEmptyFixture();
                dbA.createCollection(AUTH);
                for (String org : List.of("orgNY","orgOther","orgRace")) {
                    dbA.getCollection(GUARDS).insertOne(guard(org,org.equals("orgOther") ? "UTC" : NY));
                    grant(dbA,org,"runner","EXECUTOR");
                    grant(dbA,org,"quotaAdmin","QUOTA_ADMIN");
                }
                grant(dbA,"orgNY","viewerNY","QUOTA_VIEW");
                grant(dbA,"orgOther","viewerOther","QUOTA_VIEW");
                grant(dbA,"orgRace","viewerRace","QUOTA_VIEW");
                var usage = usage(clientA,dbA,clock,KEY);
                denied(usage.read(query("orgNY","runner")),DENIED);
                denied(usage.read(query("orgNY","quotaAdmin")),DENIED);
                denied(usage.read(query("orgOther","viewerNY")),DENIED);
                assertThrows(IllegalArgumentException.class,() -> query("orgNY","not opaque!"));
                assertThrows(IllegalArgumentException.class,() -> usage(clientA,dbA,clock,new byte[31]));

                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,admissions.admit(admission("orgNY","one")).decision());
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,admissions.admit(admission("orgNY","two")).decision());
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,admissions.admit(admission("orgOther","one")).decision());
                // Independent reference of original length-prefixed HmacSHA256 format and UTC boundaries.
                // This is synthetic fixed input, never an actual production key or digest in logs.
                String originalDaily = originalDigest("usage-v1","orgNY","PRODUCTION",NY,"DAILY",
                        "2026-03-08T05:00:00Z","2026-03-09T04:00:00Z");
                Document productionDaily = dbA.getCollection(USAGE).find(eq("_id",originalDaily)).first();
                assertNotNull(productionDaily);
                assertEquals(2L,productionDaily.getLong("count"));

                // Test-pool schema is dormant; these exact rows are synthetic fixture data,
                // not an actual studio test admission or evidence of an active test ingress.
                var fixturePolicy = new ExecutionQuotaPolicy(1,ZoneId.of(NY),
                        new ExecutionQuotaPolicy.Limits(5,7),new ExecutionQuotaPolicy.Limits(3,4));
                var windows = CalendarQuotaWindows.at(fixturePolicy,SPRING);
                var hmac = new AdmissionHmac(KEY);
                dbA.getCollection(USAGE).insertOne(UsageBucketIdentity.document(hmac,"orgNY",TEST,NY,DAILY,windows.daily()).append("count",2L));
                dbA.getCollection(USAGE).insertOne(UsageBucketIdentity.document(hmac,"orgNY",TEST,NY,MONTHLY,windows.monthly()).append("count",3L));

                var before = available(usage.read(query("orgNY","viewerNY")));
                assertEquals(1L,before.revision());
                assertEquals(NY,before.zone());
                assertEquals(SPRING,before.evaluatedAtUtc());
                window(before.production().daily(),5,2,3,"2026-03-08T05:00:00Z","2026-03-09T04:00:00Z");
                window(before.production().monthly(),7,2,5,"2026-03-01T05:00:00Z","2026-04-01T04:00:00Z");
                window(before.test().daily(),3,2,1,"2026-03-08T05:00:00Z","2026-03-09T04:00:00Z");
                window(before.test().monthly(),4,3,1,"2026-03-01T05:00:00Z","2026-04-01T04:00:00Z");

                var other = available(usage.read(query("orgOther","viewerOther")));
                assertEquals("UTC",other.zone());
                window(other.production().daily(),5,1,4,"2026-03-08T00:00:00Z","2026-03-09T00:00:00Z");
                assertEquals(0L,other.test().daily().accepted());
                assertEquals(0L,other.test().monthly().accepted());

                var exactRowsBefore = rows(dbA,USAGE);
                assertEquals(OrganizationQuotaPolicyStore.Decision.UPDATED,
                        policy.tighten(change("orgNY",1,1,2,1,0)).decision());
                var after = available(usage.read(query("orgNY","viewerNY")));
                assertEquals(2L,after.revision());
                window(after.production().daily(),1,2,0,"2026-03-08T05:00:00Z","2026-03-09T04:00:00Z");
                window(after.production().monthly(),2,2,0,"2026-03-01T05:00:00Z","2026-04-01T04:00:00Z");
                window(after.test().daily(),1,2,0,"2026-03-08T05:00:00Z","2026-03-09T04:00:00Z");
                window(after.test().monthly(),0,3,0,"2026-03-01T05:00:00Z","2026-04-01T04:00:00Z");
                assertEquals(exactRowsBefore,rows(dbA,USAGE));
                assertEquals(ManualAdmissionStore.Decision.DAILY_QUOTA,admissions.admit(admission("orgNY","third")).decision());

                var guardRows = rows(dbA,GUARDS);
                var journalRows = rows(dbA,JOURNAL);
                var deliveryRows = rows(dbA,DELIVERY);
                var ledgerRows = rows(dbA,ADMISSIONS);
                // Exact spring-forward daily reset: month and prior rows remain, daily starts new interval.
                clock.set(Instant.parse("2026-03-09T03:59:59Z"));
                assertEquals(2L,available(usage.read(query("orgNY","viewerNY"))).production().daily().accepted());
                clock.set(Instant.parse("2026-03-09T04:00:00Z"));
                var nextDay = available(usage.read(query("orgNY","viewerNY")));
                window(nextDay.production().daily(),1,0,1,"2026-03-09T04:00:00Z","2026-03-10T04:00:00Z");
                assertEquals(2L,nextDay.production().monthly().accepted());
                assertEquals(0L,nextDay.test().daily().accepted());
                assertEquals(3L,nextDay.test().monthly().accepted());

                clock.set(Instant.parse("2026-04-01T04:00:00Z"));
                var nextMonth = available(usage.read(query("orgNY","viewerNY")));
                window(nextMonth.production().monthly(),2,0,2,"2026-04-01T04:00:00Z","2026-05-01T04:00:00Z");
                window(nextMonth.test().monthly(),0,0,0,"2026-04-01T04:00:00Z","2026-05-01T04:00:00Z");

                clock.set(Instant.parse("2026-11-01T06:00:00Z"));
                var autumn = available(usage.read(query("orgNY","viewerNY")));
                window(autumn.production().daily(),1,0,1,"2026-11-01T04:00:00Z","2026-11-02T05:00:00Z");
                assertEquals(25,Duration.between(autumn.production().daily().windowStartUtc(),autumn.production().daily().nextResetUtc()).toHours());
                assertEquals(exactRowsBefore,rows(dbA,USAGE));
                assertEquals(guardRows,rows(dbA,GUARDS));
                assertEquals(journalRows,rows(dbA,JOURNAL));
                assertEquals(deliveryRows,rows(dbA,DELIVERY));
                assertEquals(ledgerRows,rows(dbA,ADMISSIONS));
                System.out.println("PASS: parent admission digest and real production counts, synthetic test counts, exact DST 23/25-hour day and UTC reset boundaries; lowering caps preserves usage and clamps remaining; no projection writes");

                clock.set(SPRING);
                // A wrong stable key is detected by the natural compound key, not mistaken for absence.
                denied(usage(clientA,dbA,clock,key((byte)99)).read(query("orgNY","viewerNY")),UNAVAILABLE);
                var bucket = eq("_id",originalDaily);
                dbA.getCollection(USAGE).updateOne(bucket,set("count",2)); // Int32 not Int64
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE);
                dbA.getCollection(USAGE).updateOne(bucket,set("count",-1L));
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE);
                dbA.getCollection(USAGE).updateOne(bucket,set("count",2L));
                dbA.getCollection(USAGE).updateOne(bucket,set("scopeId","orgOther"));
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE); // expected id with foreign identity
                // Corruption on both identities must not silently select either row.
                Document foreignKeyed = new Document(productionDaily).append("_id","synthetic-wrong-digest");
                dbA.getCollection(USAGE).insertOne(foreignKeyed);
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE);
                dbA.getCollection(USAGE).deleteOne(bucket);
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE); // natural key exists, digest wrong
                dbA.getCollection(USAGE).deleteOne(eq("_id","synthetic-wrong-digest"));
                dbA.getCollection(USAGE).insertOne(productionDaily);
                assertEquals(2L,available(usage.read(query("orgNY","viewerNY"))).production().daily().accepted());

                for (Document invalid : List.of(
                        guard("frozen",NY).append("state","FROZEN"),
                        guard("staged",NY).append("stagedTransition",null),
                        guard("pending",NY).append("pendingEntitlement",true),
                        guard("badZone","+01:00"),
                        guard("badRevision",NY).append("revision",1),
                        guard("badTenant",NY).append("organizationId","orgOther"),
                        guard("badCount",NY).append("monthly",List.of(7L)))) {
                    String org = invalid.getString("_id");
                    grant(dbA,org,"viewer","QUOTA_VIEW");
                    dbA.getCollection(GUARDS).insertOne(invalid);
                    denied(usage.read(query(org,"viewer")),UNAVAILABLE);
                }
                grant(dbA,"missing","viewer","QUOTA_VIEW");
                denied(usage.read(query("missing","viewer")),UNAVAILABLE);
                dbA.getCollection(AUTH).deleteOne(eq("_id","orgNY:viewerNY:QUOTA_VIEW"));
                denied(usage.read(query("orgNY","viewerNY")),DENIED);
                grant(dbA,"orgNY","viewerNY","QUOTA_VIEW");

                var index = UsageBucketIdentity.indexKeys();
                dbA.getCollection(USAGE).dropIndex(index);
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE);
                dbA.getCollection(USAGE).createIndex(index,new IndexOptions().name("wrong_nonunique"));
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE);
                dbA.getCollection(USAGE).dropIndex("wrong_nonunique");
                dbA.getCollection(USAGE).createIndex(index,new IndexOptions().name("wrong_partial").unique(true)
                        .partialFilterExpression(eq("pool","PRODUCTION")));
                denied(usage.read(query("orgNY","viewerNY")),UNAVAILABLE);
                dbA.getCollection(USAGE).dropIndex("wrong_partial");
                dbA.getCollection(USAGE).createIndex(index,new IndexOptions().unique(true));
                assertEquals(2L,available(usage.read(query("orgNY","viewerNY"))).production().daily().accepted());
                System.out.println("PASS: exact role/tenant and guard checks; revoked view denied; malformed, wrong-digest, ambiguous or foreign-keyed row denied; missing/nonunique/partial index unavailable");

                // The read-only snapshot is fixed by the real synthetic authority lookup. Hold
                // it while another client commits both admission and cap revision, then read
                // all four buckets. Returning a mix of old caps and new counts would fail.
                assertEquals(ManualAdmissionStore.Decision.ACCEPTED,admissions.admit(admission("orgRace","first")).decision());
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var concurrentReader = new OrganizationQuotaUsageStore(clientB,name,clock,TRANSACTIONS,KEY,
                        (session,org,actor) -> {
                            boolean allowed = permission(dbB,session,org,actor,"QUOTA_VIEW");
                            entered.countDown();
                            try {
                                if (!release.await(15,TimeUnit.SECONDS)) throw new IllegalStateException("QA snapshot timeout");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("QA snapshot interrupted");
                            }
                            return allowed;
                        });
                var pool = Executors.newSingleThreadExecutor();
                try {
                    var oldRead = pool.submit(() -> concurrentReader.read(query("orgRace","viewerRace")));
                    assertTrue(entered.await(15,TimeUnit.SECONDS));
                    assertEquals(ManualAdmissionStore.Decision.ACCEPTED,admissions.admit(admission("orgRace","second")).decision());
                    assertEquals(OrganizationQuotaPolicyStore.Decision.UPDATED,
                            policy.tighten(change("orgRace",1,1,1,1,1)).decision());
                    release.countDown();
                    var old = available(oldRead.get(30,TimeUnit.SECONDS));
                    assertEquals(1L,old.revision());
                    assertEquals(5L,old.production().daily().cap());
                    assertEquals(7L,old.production().monthly().cap());
                    assertEquals(1L,old.production().daily().accepted());
                    assertEquals(1L,old.production().monthly().accepted());
                    var fresh = available(usage.read(query("orgRace","viewerRace")));
                    assertEquals(2L,fresh.revision());
                    assertEquals(1L,fresh.production().daily().cap());
                    assertEquals(2L,fresh.production().daily().accepted());
                    assertEquals(2L,fresh.production().monthly().accepted());
                    assertEquals(0L,fresh.production().daily().remaining());
                    System.out.println("PASS: old primary transaction snapshot remains internally consistent across actual concurrent admission and policy commit; fresh read reflects both");
                } finally {
                    release.countDown();
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
                }
            } finally {
                dbA.drop();
            }
        }
    }

    private static OrganizationQuotaUsageStore usage(MongoClient client,MongoDatabase db,Clock clock,byte[] key) {
        return new OrganizationQuotaUsageStore(client,db.getName(),clock,TRANSACTIONS,key,
                (session,org,actor) -> permission(db,session,org,actor,"QUOTA_VIEW"));
    }

    private static OrganizationQuotaPolicyStore policy(MongoClient client,MongoDatabase db) {
        return new OrganizationQuotaPolicyStore(client,db.getName(),Clock.fixed(SPRING,ZoneOffset.UTC),TRANSACTIONS,
                (session,org,actor) -> permission(db,session,org,actor,"QUOTA_ADMIN"));
    }

    private static ManualAdmissionStore admissions(MongoClient client,MongoDatabase db) {
        return new ManualAdmissionStore(client,db.getName(),Clock.fixed(SPRING,ZoneOffset.UTC),TRANSACTIONS,KEY,
                new ManualAdmissionStore.Authorization() {
                    public Pin resolveNew(ClientSession session, ManualAdmissionStore.Command command) {
                        return permission(db,session,command.organizationId(),command.actorRef(),"EXECUTOR")
                                ? new Pin("definition",1) : null;
                    }
                    public boolean canReadExisting(ClientSession session, ManualAdmissionStore.Command command,String rootId,Pin pin) {
                        return permission(db,session,command.organizationId(),command.actorRef(),"EXECUTOR");
                    }
                });
    }

    private static OrganizationQuotaUsageStore.Query query(String org,String actor) {
        return new OrganizationQuotaUsageStore.Query(org,actor);
    }

    private static OrganizationQuotaUsageStore.UsageProjection available(OrganizationQuotaUsageStore.Outcome outcome) {
        assertEquals(AVAILABLE,outcome.decision());
        return assertNotNullAndReturn(outcome.usage());
    }

    private static <T> T assertNotNullAndReturn(T value) {
        assertNotNull(value);
        return value;
    }

    private static void denied(OrganizationQuotaUsageStore.Outcome outcome,OrganizationQuotaUsageStore.Decision decision) {
        assertEquals(decision,outcome.decision());
        assertNull(outcome.usage());
    }

    private static void window(OrganizationQuotaUsageStore.WindowUsage usage,long cap,long accepted,long remaining,String start,String end) {
        assertEquals(cap,usage.cap());
        assertEquals(accepted,usage.accepted());
        assertEquals(remaining,usage.remaining());
        assertEquals(Instant.parse(start),usage.windowStartUtc());
        assertEquals(Instant.parse(end),usage.nextResetUtc());
    }

    private static OrganizationQuotaPolicyStore.Command change(String org,long revision,long daily,long monthly,long testDaily,long testMonthly) {
        return new OrganizationQuotaPolicyStore.Command(org,"quotaAdmin",revision,
                new ExecutionQuotaPolicy.Limits(daily,monthly),new ExecutionQuotaPolicy.Limits(testDaily,testMonthly));
    }

    private static ManualAdmissionStore.Command admission(String org,String key) {
        return new ManualAdmissionStore.Command(org,"runner","workflow",null,key);
    }

    private static List<Document> rows(MongoDatabase db,String collection) {
        return db.getCollection(collection).find().sort(new Document("_id",1)).into(new ArrayList<>());
    }

    private static boolean permission(MongoDatabase db,ClientSession session,String org,String actor,String role) {
        return db.getCollection(AUTH).find(session,and(eq("_id",org + ":" + actor + ":" + role),
                eq("organizationId",org),eq("actorRef",actor),eq("role",role))).first() != null;
    }

    private static void grant(MongoDatabase db,String org,String actor,String role) {
        db.getCollection(AUTH).insertOne(new Document("_id",org + ":" + actor + ":" + role)
                .append("organizationId",org).append("actorRef",actor).append("role",role));
    }

    private static Document guard(String org,String zone) {
        return new Document("_id",org).append("state","ACTIVE").append("revision",1L).append("zone",zone)
                .append("daily",5L).append("monthly",7L).append("testDaily",3L).append("testMonthly",4L)
                .append("admissionSequence",0L);
    }

    private static byte[] key(byte value) {
        byte[] key = new byte[32];
        Arrays.fill(key,value);
        return key;
    }

    private static String originalDigest(String... parts) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY,"HmacSHA256"));
        for (String part : parts) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            assertTrue(bytes.length < 128);
            mac.update(new byte[]{0,0,0,(byte)bytes.length}); // independent fixed-vector length encoding
            mac.update(bytes);
        }
        return HexFormat.of().formatHex(mac.doFinal());
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        MutableClock(Instant initial) { now = new AtomicReference<>(initial); }
        void set(Instant value) { now.set(value); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now.get(),zone); }
        @Override public Instant instant() { return now.get(); }
    }
}
