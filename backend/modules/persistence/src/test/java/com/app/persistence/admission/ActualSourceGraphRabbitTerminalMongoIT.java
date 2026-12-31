package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.mongodb.ConnectionString;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import com.app.messaging.dispatch.RabbitDispatchPublishPort;
import com.app.common.model.dispatch.DispatchPublishPort;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import java.util.Map;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.DispatchOutboxStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.app.persistence.admission.MongoManualAdmissionAuthorization.*;
import static com.mongodb.client.model.Filters.*;
import static org.junit.jupiter.api.Assertions.*;

/** QA ONLY: composition of dormant actual-source admission and strict slot primitives. */
class ActualSourceGraphRabbitTerminalMongoIT {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"),ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30,3,Duration.ofSeconds(30));

    @Test
    void realSourcePinnedGraphThroughRabbitAndFencedFixtureTerminal() throws Exception {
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
            String name = "wap_qa_source_slots_" + UUID.randomUUID().toString().replace("-","");
            var db = clientA.getDatabase(name);
            var template = new MongoTemplate(clientA,name);
            String orgA = new ObjectId().toHexString();
            String orgB = "qa-other-org";
            String workflowA = UUID.randomUUID().toString();
            String workflowB = UUID.randomUUID().toString();
            var actor = new UserAccount();
            actor.setId(new ObjectId());
            actor.setSignInMethod(SignInMethod.OAUTH);
            actor.setProviderUserId("synthetic-source-slot");
            actor.setPlatformAdmin(false);
            byte[] key = new byte[32];
            Arrays.fill(key,(byte)67);
            try {
                template.insert(actor);
                seedSource(template,actor,orgA,workflowA);
                seedSource(template,actor,orgB,workflowB);
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS)
                        .createIndex(memberKeys(),new IndexOptions().name(MEMBER_INDEX).unique(true));
                db.getCollection(CollectionNames.WORKFLOW_VERSIONS)
                        .createIndex(versionKeys(),new IndexOptions().name(VERSION_INDEX).unique(true));
                // Actual source authority, NOT a fake AdmissionStore.Authorization returning synthetic Pin.
                var admissionsA = admissions(clientA,db,actor,orgA,key);
                var admissionsB = admissions(clientA,db,actor,orgB,key);
                admissionsA.createSchemaForVerifiedEmptyFixture();
                db.createCollection(CONCURRENCY_SLOTS);
                db.getCollection(GUARDS).insertMany(List.of(guard(orgA,3),guard(orgB,2)));

                var occurrences = new TaskOccurrenceStore(clientA,name,CLOCK,LIMITS,16);
                occurrences.createSchemaForVerifiedEmptyFixture();
                var graph = MongoDurableGraphResolver.openVerified(clientA,name,template.getConverter(),Duration.ofSeconds(5)).orElseThrow();
                var runner = new AdmissionTransactionRunner(clientA,CLOCK,LIMITS);
                var firstCommand = command(actor,orgA,workflowA,"first");
                var first = admissionsA.admit(firstCommand);
                var second = admissionsA.admit(command(actor,orgA,workflowA,"second"));
                assertEquals(Decision.ACCEPTED,first.decision());
                assertEquals(Decision.ACCEPTED,second.decision());
                assertEquals(Decision.DENIED,admissionsA.admit(command(actor,orgA,workflowB,"foreign")).decision());
                assertEquals(Integer.valueOf(130),first.version());
                var quota = rows(db,USAGE);
                var firstIntent = new Intent(orgA,first.rootId(),0);
                var secondIntent = new Intent(orgA,second.rootId(),0);
                // Draft changes after admission cannot alter the accepted immutable graph.
                var draft = template.findById(workflowA,WorkflowDefinition.class);
                assertNotNull(draft);
                draft.setTasks(List.of(task("changed","changed")));
                template.save(draft);

                int rp = Integer.parseInt(System.getenv("WAP_QA_RABBIT_PORT"));
                assertTrue(rp>0 && rp<=65535);
                ConnectionFactory factory = new ConnectionFactory();
                factory.setHost("127.0.0.1"); factory.setPort(rp);
                factory.setUsername("wap_qa"); factory.setPassword("synthetic_fixture_only");
                factory.setVirtualHost("wap_qa"); factory.setAutomaticRecoveryEnabled(false);
                factory.setTopologyRecoveryEnabled(false); factory.setConnectionTimeout(5000);
                factory.setHandshakeTimeout(5000); factory.setChannelRpcTimeout(5000);
                try(var connection=factory.newConnection("wap-qa-pinned-chain"); var channel=connection.createChannel()) {
                    channel.exchangeDeclare("qa.pinned.chain","direct",true);
                    channel.queueDeclare("qa.pinned.chain.queue",true,false,false,null);
                    channel.queueBind("qa.pinned.chain.queue","qa.pinned.chain","routed");
                    var store=new DispatchOutboxStore(db,CLOCK,new DispatchOutboxStore.Limits(3,Duration.ofSeconds(30),Duration.ofSeconds(1),Duration.ofSeconds(4)));
                    store.createClaimIndexesForFixture();
                    var portAdapter=new RabbitDispatchPublishPort(connection,"qa.pinned.chain","routed");
                    var publisher=new DispatchLeasePublisher(store,portAdapter,CLOCK);
                    var a=new WorkerLeaseStore(clientA,name,CLOCK,LIMITS,Duration.ofSeconds(30));
                    var b=new WorkerLeaseStore(clientB,name,CLOCK,LIMITS,Duration.ofSeconds(30));
                    var terminal=new FixtureTerminalStore(clientA,name,CLOCK,LIMITS);
                    var adapter=new DeterministicFixtureTaskAdapter(occurrences);
                    assertEquals(DispatchLeasePublisher.Outcome.SENT,publisher.publish(store.claim(firstIntent,"publisher").orElseThrow(),Duration.ofSeconds(10)));
                    assertEquals(firstIntent,resolveDeliveredIntent(db,channel.basicGet("qa.pinned.chain.queue",true)));
                    var lease=a.claimWithTenantConcurrencySlot(firstIntent,"worker-a").orElseThrow();
                    var plan=readPlan(runner,graph,db,firstIntent);
                    assertEquals(List.of("alpha","beta"),plan.orderedTaskIds());
                    assertTrue(terminal.registerPlan(lease,new FixtureTerminalStore.VettedFixturePlan(workflowA,workflowA,130,plan.orderedTaskIds())));
                    assertTrue(adapter.execute(lease,fixtureTask(orgA,workflowA,0,plan.orderedTaskIds().getFirst())));
                    assertFalse(terminal.complete(lease));
                    // A genuinely routed second envelope can arrive while its publisher is LEASED.
                    var early=store.claim(secondIntent,"publisher").orElseThrow();
                    var secondEnvelope=new DispatchPublishPort.Envelope(1,secondIntent.executionId(),0,secondIntent.executionId()+":0");
                    assertEquals(DispatchPublishPort.Result.ROUTED,portAdapter.publish(secondEnvelope,Duration.ofSeconds(10)));
                    assertEquals(secondIntent,resolveDeliveredIntent(db,channel.basicGet("qa.pinned.chain.queue",true)));
                    assertTrue(b.claimWithTenantConcurrencySlot(secondIntent,"worker-b").isEmpty());
                    assertTrue(adapter.execute(lease,fixtureTask(orgA,workflowA,1,plan.orderedTaskIds().getLast())));
                    assertTrue(terminal.complete(lease));
                    assertFalse(terminal.complete(lease));
                    assertEquals("FIXTURE_COMPLETED",root(db,firstIntent).getString("status"));
                    assertEquals(0L,guard(db,orgA).getLong("concurrencyInUse"));
                    // Duplicate actual transport cannot resurrect a terminal root.
                    var firstEnvelope=new DispatchPublishPort.Envelope(1,firstIntent.executionId(),0,firstIntent.executionId()+":0");
                    assertEquals(DispatchPublishPort.Result.ROUTED,portAdapter.publish(firstEnvelope,Duration.ofSeconds(10)));
                    assertEquals(firstIntent,resolveDeliveredIntent(db,channel.basicGet("qa.pinned.chain.queue",true)));
                    assertTrue(b.claimWithTenantConcurrencySlot(firstIntent,"worker-b").isEmpty());
                    // Re-publish only in this test: actual pre-confirm duplicate delivery claims the now free slot.
                    assertEquals(DispatchPublishPort.Result.ROUTED,portAdapter.publish(secondEnvelope,Duration.ofSeconds(10)));
                    assertEquals(secondIntent,resolveDeliveredIntent(db,channel.basicGet("qa.pinned.chain.queue",true)));
                    var unknown=b.claimWithTenantConcurrencySlot(secondIntent,"worker-b").orElseThrow();
                    assertTrue(store.markSent(early,ConfirmEvidence.POSITIVE_ROUTED));
                    var secondPlan=readPlan(runner,graph,db,secondIntent);
                    assertEquals(plan.pin(),secondPlan.pin());
                    assertEquals(plan.orderedTaskIds(),secondPlan.orderedTaskIds());
                    assertTrue(terminal.registerPlan(unknown,new FixtureTerminalStore.VettedFixturePlan(workflowA,workflowA,130,secondPlan.orderedTaskIds())));
                    var pending=fixtureTask(orgA,workflowA,0,secondPlan.orderedTaskIds().getFirst());
                    assertTrue(occurrences.prepareFixture(unknown,pending));
                    assertTrue(occurrences.markFixtureOutcomeUnknown(unknown,pending));
                    assertFalse(terminal.complete(unknown));
                    assertFalse(adapter.execute(unknown,pending));
                    assertEquals(1L,guard(db,orgA).getLong("concurrencyInUse"));
                    assertEquals(1L,db.getCollection(JOURNAL).countDocuments(eq("action","FIXTURE_TERMINAL_RELEASE")));
                    assertEquals(db.getCollection(JOURNAL).countDocuments(),db.getCollection(DELIVERY).countDocuments());
                    assertEquals(Decision.REPLAYED,admissionsA.admit(firstCommand).decision());
                    assertEquals(quota,rows(db,USAGE));
                    assertNull(channel.basicGet("qa.pinned.chain.queue",true));
                    System.out.println("PASS: actual mapped source and immutable graph pin, genuine Rabbit SENT and LEASED deliveries, cap1, constant Boolean synthetic fixture terminal slot release, genuine duplicates and unknown freeze; no native business effect");
                }
            } finally { db.drop(); }
        }
    }
    private static DurableLinearGraphValidator.CompatiblePlan readPlan(AdmissionTransactionRunner runner,MongoDurableGraphResolver graph,MongoDatabase db,Intent intent) {
        Document root=root(db,intent);
        var pin=new DurableLinearGraphValidator.Pin(intent.organizationId(),root.getString("workflowDefinitionId"),root.getInteger("workflowVersion"));
        var result=runner.run((session,now)->graph.resolve(session,pin));
        assertTrue(result instanceof AdmissionTransactionRunner.Committed<Optional<DurableLinearGraphValidator.CompatiblePlan>>);
        return ((AdmissionTransactionRunner.Committed<Optional<DurableLinearGraphValidator.CompatiblePlan>>) result).value().orElseThrow();
    }
    private static DeterministicFixtureTaskAdapter.VettedFixtureTask fixtureTask(String org,String workflow,long ordinal,String taskId) {
        return new DeterministicFixtureTaskAdapter.VettedFixtureTask(org,workflow,workflow,130,new TaskOccurrenceStore.Occurrence(ordinal,taskId));
    }
    private static void seedSource(MongoTemplate template,UserAccount actor,String orgId,String workflow) {
        var org = new Organization();
        org.setId(orgId);
        org.setName("Synthetic QA tenant");
        template.insert(org);
        var member = new OrganizationMembership();
        member.setId(new ObjectId());
        member.setUserId(actor.getId());
        member.setOrganizationId(orgId);
        member.setRole(OrganizationRole.MEMBER);
        template.insert(member);
        var definition = new WorkflowDefinition();
        definition.setId(workflow);
        definition.setOrganizationId(orgId);
        definition.setName("Synthetic QA workflow");
        definition.setTasks(List.of(task("alpha","beta"),task("beta",null)));
        definition.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());
        definition.setInputs(List.of()); definition.setVariables(Map.of());
        definition.setStatus(WorkflowStatus.PUBLISHED);
        definition.setPublishedVersion(130);
        template.insert(definition);
        var snapshot = new WorkflowVersionSnapshotMapper().toSnapshot(definition,130,
                WorkflowVersionSnapshotType.PUBLISHED,actor.getId().toHexString(),null,null,null);
        snapshot.setId(UUID.randomUUID().toString());
        template.insert(snapshot);
    }

    private static ManualAdmissionStore admissions(MongoClient client,MongoDatabase db,UserAccount actor,String org,byte[] key) {
        var authorization = openVerified(client,db.getName(),new VerifiedActor(actor.getId(),org),Duration.ofSeconds(5))
                .orElseThrow();
        return new ManualAdmissionStore(client,db.getName(),CLOCK,LIMITS,key,authorization);
    }
    private static Command command(UserAccount actor,String org,String workflow,String key) {
        return new Command(org,actor.getId().toHexString(),workflow,null,key);
    }
    private static Document guard(String org,long quotaCap) {
        return new Document("_id",org).append("state","ACTIVE").append("revision",1L).append("zone","UTC")
                .append("daily",quotaCap).append("monthly",quotaCap).append("testDaily",0L).append("testMonthly",0L)
                .append("admissionSequence",0L).append("concurrencyState","READY").append("concurrencyEpoch",1L)
                .append("concurrencyCap",1L).append("concurrencyInUse",0L);
    }
    private static Document guard(MongoDatabase db,String org) {
        return db.getCollection(GUARDS).find(eq("_id",org)).first();
    }
    private static Document root(MongoDatabase db,Intent intent) {
        return db.getCollection(ROOTS).find(eq("_id",intent.executionId())).first();
    }
    private static List<Document> rows(MongoDatabase db,String collection) {
        return db.getCollection(collection).find().sort(new Document("_id",1)).into(new ArrayList<>());
    }
    private static WorkflowTask task(String id,String next) {
        var task = new WorkflowTask();
        task.setTaskId(id); task.setType(TaskType.DATA_TRANSFORM); task.setNextTaskId(next);
        var params = new DataTransformTaskParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH); params.setExpression("SHA-256"); params.setInputData("synthetic-literal");
        task.setParameters(params);
        return task;
    }
    private static Intent resolveDeliveredIntent(com.mongodb.client.MongoDatabase db, com.rabbitmq.client.GetResponse message) throws Exception {
        assertNotNull(message);
        var body=new com.fasterxml.jackson.databind.ObjectMapper().readTree(message.getBody());
        assertTrue(body.isObject());
        assertEquals(4,body.size());
        assertTrue(body.path("schemaVersion").isIntegralNumber());
        assertEquals(1,body.path("schemaVersion").intValue());
        assertTrue(body.path("executionId").isTextual());
        String executionId=body.path("executionId").textValue();
        assertTrue(executionId.matches("[A-Za-z0-9_-]{1,128}"));
        assertTrue(body.path("wakeGeneration").isIntegralNumber() && body.path("wakeGeneration").canConvertToLong());
        long generation=body.path("wakeGeneration").longValue();
        assertEquals(0L,generation); // this dormant vertical only handles initial generation
        String intentId=executionId+":"+generation;
        assertTrue(body.path("intentId").isTextual());
        assertEquals(intentId,body.path("intentId").textValue());
        assertEquals(intentId,message.getProps().getMessageId());
        assertEquals(2,message.getProps().getDeliveryMode());
        var durable=db.withReadPreference(com.mongodb.ReadPreference.primary())
                .withReadConcern(com.mongodb.ReadConcern.MAJORITY).getCollection(OUTBOX)
                .find(eq("_id",intentId)).first();
        assertNotNull(durable);
        assertEquals(1,durable.getInteger("schemaVersion"));
        assertEquals(executionId,durable.getString("executionId"));
        assertEquals(generation,durable.getLong("wakeGeneration"));
        assertTrue(List.of("LEASED","SENT").contains(durable.getString("status")));
        return new Intent(durable.getString("organizationId"),executionId,generation);
    }
}
