package com.app.persistence.admission;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.client.MongoClients;
import com.mongodb.client.ClientSession;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.event.CommandFailedEvent;
import com.mongodb.event.CommandListener;
import org.bson.BsonDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class AdmissionCommitFaultMongoIT {
    @Test void actualInjectedUnknownLabelRetriesSameTransactionWithoutDoubleCharge() {
        assertEquals("true",System.getProperty("wap.qa.commitFault.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port); assertTrue(port.matches("[0-9]{1,5}"));
        int n=Integer.parseInt(port); assertTrue(n>0 && n<=65535);
        String uri="mongodb://127.0.0.1:"+n+"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true&readConcernLevel=majority&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000";
        String appName="wap-qa-commit-fault-"+UUID.randomUUID();
        record CommitIdentity(String binaryId, byte subtype, long txnNumber) {}
        List<CommitIdentity> commits=Collections.synchronizedList(new ArrayList<>());
        List<Set<String>> lsidShapes=Collections.synchronizedList(new ArrayList<>());
        AtomicInteger faults=new AtomicInteger();
        var settings=MongoClientSettings.builder().applyConnectionString(new ConnectionString(uri)).applicationName(appName)
            .addCommandListener(new CommandListener() {
                @Override public void commandStarted(CommandStartedEvent e) {
                    if ("commitTransaction".equals(e.getCommandName())) {
                        var cmd=e.getCommand();
                        var lsid=cmd.getDocument("lsid");
                        var id=lsid.getBinary("id");
                        // Freeze the command-event UUID bytes/type and txn number at capture time.
                        commits.add(new CommitIdentity(Base64.getEncoder().encodeToString(id.getData().clone()),
                                id.getType(),cmd.getInt64("txnNumber").getValue()));
                        lsidShapes.add(Set.copyOf(lsid.keySet()));
                    }
                }
                @Override public void commandFailed(CommandFailedEvent e) {
                    if ("commitTransaction".equals(e.getCommandName()) && e.getThrowable() instanceof MongoException m
                            && m.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) faults.incrementAndGet();
                }
            }).build();
        try (var adminClient=MongoClients.create(uri); var client=MongoClients.create(settings)) {
            var admin=adminClient.getDatabase("admin");
            Document hello=admin.runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_commit_fault_"+UUID.randomUUID().toString().replace("-","");
            var db=adminClient.getDatabase(name).withReadConcern(ReadConcern.MAJORITY);
            byte[] key=new byte[32]; Arrays.fill(key,(byte)19);
            AtomicInteger resolves=new AtomicInteger();
            var store=new ManualAdmissionStore(client,name,Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC),
                new AdmissionTransactionRunner.Limits(5,5,Duration.ofSeconds(30)),key,new Authorization() {
                    public Pin resolveNew(ClientSession session,Command command) {
                        resolves.incrementAndGet(); return new Pin("definition",1);
                    }
                    public boolean canReadExisting(ClientSession session,Command command,String id,Pin pin) { return true; }
                });
            try {
                store.createSchemaForVerifiedEmptyFixture();
                db.getCollection(GUARDS).insertOne(new Document("_id","org").append("state","ACTIVE")
                    .append("revision",1L).append("zone","UTC").append("daily",2L).append("monthly",2L)
                    .append("testDaily",0L).append("testMonthly",0L).append("admissionSequence",0L));
                // Test-command-enabled dedicated fixture only: target the synthetic app, exactly two commit commands.
                admin.runCommand(new Document("configureFailPoint","failCommand").append("mode",new Document("times",2))
                    .append("data",new Document("failCommands",List.of("commitTransaction")).append("appName",appName)
                    .append("errorCode",1).append("errorLabels",List.of("UnknownTransactionCommitResult"))));
                var command=new Command("org","actor","workflow",null,"key");
                assertTrue(commits.isEmpty(),"fixture setup must not issue any commits on monitored client");
                Outcome accepted=store.admit(command);
                assertEquals(Decision.ACCEPTED,accepted.decision());
                assertEquals(2,faults.get(),"two actual server-injected labelled failures expected");
                assertEquals(3,commits.size(),"two failed commit commands plus successful same transaction");
                System.out.println("QA diagnostic: resolver calls="+resolves.get()+"; UUID bytes distinct="+commits.stream().map(CommitIdentity::binaryId).distinct().count()+"; subtype distinct="+commits.stream().map(CommitIdentity::subtype).distinct().count()+"; txnNumber distinct="+commits.stream().map(CommitIdentity::txnNumber).distinct().count()+"; lsid key shapes="+lsidShapes.stream().distinct().toList());
                assertEquals(1,resolves.get(),"admission body did not replay");
                assertEquals(1,commits.stream().distinct().count(),"same logical session and transaction number");
                for (CommitIdentity identity : commits) {
                    assertEquals(4, Byte.toUnsignedInt(identity.subtype()), "standard UUID subtype");
                    assertEquals(16, Base64.getDecoder().decode(identity.binaryId()).length, "128-bit UUID");
                }
                assertCounts(db,accepted.rootId());
                Outcome replay=store.admit(command);
                assertEquals(Decision.REPLAYED,replay.decision());
                assertEquals(accepted.rootId(),replay.rootId());
                assertEquals(1,resolves.get());
                assertCounts(db,accepted.rootId());
                System.out.println("PASS: two actual server-injected UnknownTransactionCommitResult failures, same lsid and txnNumber on three commits; admission body once, exact replay uncharged and linked documents unique");
            } finally {
                try { admin.runCommand(new Document("configureFailPoint","failCommand").append("mode","off")); }
                finally { db.drop(); }
            }
        }
    }
    private static void assertCounts(com.mongodb.client.MongoDatabase db,String root) {
        for(String collection:List.of(ADMISSIONS,ROOTS,JOURNAL,DELIVERY,OUTBOX))
            assertEquals(1L,db.getCollection(collection).countDocuments(),collection);
        assertEquals(1L,db.getCollection(GUARDS).find(eq("_id","org")).first().getLong("admissionSequence"));
        assertEquals(2L,db.getCollection(USAGE).countDocuments());
        for(Document bucket:db.getCollection(USAGE).find()) assertEquals(1L,bucket.getLong("count"));
        var admission=db.getCollection(ADMISSIONS).find(eq("rootExecutionId",root)).first();
        assertNotNull(admission);
        assertEquals(admission.getString("_id"),db.getCollection(ROOTS).find(eq("_id",root)).first().getString("admissionId"));
        var event=db.getCollection(JOURNAL).find(eq("_id",admission.getString("eventId"))).first();
        assertNotNull(event); assertEquals(root,event.getString("rootRunId"));
        assertNotNull(db.getCollection(DELIVERY).find(eq("_id",event.getString("_id"))).first());
        assertNotNull(db.getCollection(OUTBOX).find(eq("_id",root+":0")).first());
    }
}
