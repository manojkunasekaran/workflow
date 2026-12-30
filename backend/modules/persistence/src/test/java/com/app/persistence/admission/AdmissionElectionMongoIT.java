package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.MongoException;
import com.mongodb.MongoSocketException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.ClientSession;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicInteger;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class AdmissionElectionMongoIT {
    private static final Set<String> HOSTS = Set.of("qa-mongo-a:27017","qa-mongo-b:27017","qa-mongo-c:27017");
    private static final String CONFIG = "&connectTimeoutMS=2000&serverSelectionTimeoutMS=2000&socketTimeoutMS=20000";
    private static final ConnectionString REPLICA = new ConnectionString(
        "mongodb://qa-mongo-a:27017,qa-mongo-b:27017,qa-mongo-c:27017/?replicaSet=wap-qa-failover&w=majority&journal=true&readConcernLevel=majority" + CONFIG);

    @Test
    void javaDriverDiscoversElectedPrimaryAndReplaysWithoutCharging() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.failover.required"));
        // No URI or external database supplied. This test runs on the internal fixture network only.
        try (var client = MongoClients.create(REPLICA)) {
            var admin = client.getDatabase("admin").withReadPreference(ReadPreference.primary());
            Document hello = admin.runCommand(new Document("hello",1));
            assertTopology(hello);
            String old = hello.getString("me");
            String name = "wap_qa_java_failover_" + UUID.randomUUID().toString().replace("-","");
            var db = client.getDatabase(name).withReadConcern(ReadConcern.MAJORITY)
                         .withReadPreference(ReadPreference.primary()).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            byte[] key = new byte[32]; Arrays.fill(key,(byte)19);
            AtomicInteger newResolutions = new AtomicInteger();
            var store = new ManualAdmissionStore(client,name,
                Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC),
                new AdmissionTransactionRunner.Limits(100,3,Duration.ofSeconds(30)),key,
                new Authorization() {
                    public Pin resolveNew(ClientSession session, Command command) {
                        newResolutions.incrementAndGet();
                        return new Pin("definition",1);
                    }
                    public boolean canReadExisting(ClientSession session, Command command, String rootId, Pin pin) { return true; }
                });
            try {
                store.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                    .append("revision",1L).append("zone","UTC").append("daily",2L).append("monthly",2L)
                    .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                Command first = new Command("org","actor","workflow",null,"first-key");
                Outcome accepted = store.admit(first);
                assertEquals(Decision.ACCEPTED, accepted.decision());
                assertLinked(db, accepted.rootId());
                assertCounts(db,1);
                System.out.println("PASS: Java admission committed linked state on initial primary");
                try (var direct = MongoClients.create("mongodb://" + old + "/?directConnection=true" + CONFIG)) {
                    assertEquals(Boolean.TRUE, direct.getDatabase("admin").runCommand(new Document("hello",1)).getBoolean("isWritablePrimary"));
                    try {
                        assertEquals(1.0, ((Number) direct.getDatabase("admin").runCommand(
                            new Document("replSetStepDown",60).append("secondaryCatchUpPeriodSecs",10)).get("ok")).doubleValue());
                    } catch (MongoSocketException disconnected) {
                        // Only a transport disconnect; primary change must still be independently observed.
                    }
                    String elected = null;
                    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
                    while (System.nanoTime() < deadline) {
                        try {
                            Document current = admin.runCommand(new Document("hello",1));
                            Document prior = direct.getDatabase("admin").runCommand(new Document("hello",1));
                            if (Boolean.TRUE.equals(current.getBoolean("isWritablePrimary"))
                                    && !old.equals(current.getString("me")) && Boolean.TRUE.equals(prior.getBoolean("secondary"))) {
                                assertTopology(current);
                                elected = current.getString("me");
                                break;
                            }
                        } catch (MongoException unavailable) {
                            // Bounded discovery, no transaction replay here.
                        }
                        Thread.sleep(250);
                    }
                    assertNotNull(elected,"same driver did not discover a different primary");
                    assertNotEquals(old,elected);
                    System.out.println("PASS: same Java client discovered new primary; old primary is secondary");
                }
                assertLinked(db,accepted.rootId());
                assertCounts(db,1);
                int before = newResolutions.get();
                Outcome replay = store.admit(first);
                assertEquals(Decision.REPLAYED,replay.decision());
                assertEquals(accepted.rootId(),replay.rootId());
                assertEquals(before,newResolutions.get());
                assertCounts(db,1);
                System.out.println("PASS: prior linked rows survived election and same-key replay charged nothing");
                Outcome second = store.admit(new Command("org","actor","workflow",null,"second-key"));
                assertEquals(Decision.ACCEPTED,second.decision());
                assertNotEquals(accepted.rootId(),second.rootId());
                assertLinked(db,accepted.rootId());
                assertLinked(db,second.rootId());
                assertCounts(db,2);
                assertEquals(Decision.DAILY_QUOTA,store.admit(new Command("org","actor","workflow",null,"third-key")).decision());
                assertCounts(db,2);
                System.out.println("PASS: new leader accepted one new linked root and denied excess without duplicate charge");
            } finally {
                db.drop();
            }
        }
    }
    private static void assertTopology(Document hello) {
        assertEquals("wap-qa-failover",hello.getString("setName"));
        assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
        assertEquals(HOSTS,new HashSet<>(hello.getList("hosts",String.class)));
        assertTrue(HOSTS.contains(hello.getString("me")));
    }
    private static void assertLinked(MongoDatabase db,String rootId) {
        Document admission = db.getCollection(ADMISSIONS).find(eq("rootExecutionId",rootId)).first();
        assertNotNull(admission);
        Document root = db.getCollection(ROOTS).find(eq("_id",rootId)).first();
        assertNotNull(root);
        assertEquals(admission.getString("_id"),root.getString("admissionId"));
        assertEquals(1,root.getInteger("workflowVersion"));
        String eventId = admission.getString("eventId");
        Document event = db.getCollection(JOURNAL).find(eq("_id",eventId)).first();
        assertNotNull(event);
        assertEquals(rootId,event.getString("rootRunId"));
        assertNotNull(db.getCollection(DELIVERY).find(eq("_id",eventId)).first());
        Document dispatch = db.getCollection(OUTBOX).find(eq("_id",rootId+":0")).first();
        assertNotNull(dispatch);
        assertEquals(0L,dispatch.getLong("wakeGeneration"));
    }
    private static void assertCounts(MongoDatabase db,long expected) {
        for (String collection : List.of(ADMISSIONS,ROOTS,JOURNAL,DELIVERY,OUTBOX))
            assertEquals(expected,db.getCollection(collection).countDocuments(),collection);
        assertEquals(expected,db.getCollection(GUARDS).find(eq("_id","org")).first().getLong("admissionSequence"));
        assertEquals(2L,db.getCollection(USAGE).countDocuments());
        for (Document bucket : db.getCollection(USAGE).find()) assertEquals(expected,bucket.getLong("count"));
    }
}
