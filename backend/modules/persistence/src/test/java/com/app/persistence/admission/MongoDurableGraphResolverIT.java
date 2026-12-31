package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.graph.DurableLinearGraphValidator.CompatiblePlan;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.app.persistence.admission.MongoManualAdmissionAuthorization.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class MongoDurableGraphResolverIT {
    @Test
    void exactImmutableSpringMappedNativeGraphWithoutAnyExecutionOrDraftFallback() {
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
        try (var client = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name = "wap_qa_graph_" + UUID.randomUUID().toString().replace("-","");
            var db = client.getDatabase(name);
            var template = new MongoTemplate(client,name);
            var mapper = new WorkflowVersionSnapshotMapper();
            var runner = new AdmissionTransactionRunner(client,Clock.fixed(Instant.parse("2026-12-31T00:00:00Z"), ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(10,3,Duration.ofSeconds(20)));
            String id = UUID.randomUUID().toString();
            var pin = new Pin("org-a",id,2);
            var historic = new Pin("org-a",id,1);
            var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
            try {
                // Actual snapshot publisher mapper + Spring Mongo mapping, not invented task BSON.
                var draft = definition(id,"org-a","alpha","beta");
                template.insert(draft);
                WorkflowVersion v2 = snapshot(mapper,draft,2,WorkflowVersionSnapshotType.PUBLISHED);
                template.insert(v2);
                template.insert(snapshot(mapper,draft,1,WorkflowVersionSnapshotType.PUBLISHED));
                template.insert(snapshot(mapper,draft,3,WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP));
                var unsupported = definition(id,"org-a","alpha","beta");
                unsupported.getTasks().getFirst().setType(TaskType.HTTP_TASK);
                template.insert(snapshot(mapper,unsupported,4,WorkflowVersionSnapshotType.PUBLISHED));
                var wait = definition(id,"org-a","alpha","beta");
                wait.getTasks().getFirst().setType(TaskType.WAIT);
                wait.getTasks().getFirst().setParameters(
                        com.app.common.model.task.parameters.WaitTaskParameters.builder().duration(1000L).build());
                template.insert(snapshot(mapper,wait,5,WorkflowVersionSnapshotType.PUBLISHED));
                template.insert(snapshot(mapper,definition(id,"org-b","tenant-b-first","tenant-b-last"),
                        2,WorkflowVersionSnapshotType.PUBLISHED));
                assertTrue(MongoDurableGraphResolver.openVerified(client,name,template.getConverter(),Duration.ofSeconds(5)).isEmpty());
                versions.createIndex(versionKeys(),new IndexOptions().name(VERSION_INDEX));
                assertTrue(MongoDurableGraphResolver.openVerified(client,name,template.getConverter(),Duration.ofSeconds(5)).isEmpty());
                versions.dropIndex(VERSION_INDEX);
                versions.createIndex(versionKeys(),new IndexOptions().name(VERSION_INDEX).unique(true)
                        .partialFilterExpression(eq("snapshotType","PUBLISHED")));
                assertTrue(MongoDurableGraphResolver.openVerified(client,name,template.getConverter(),Duration.ofSeconds(5)).isEmpty());
                versions.dropIndex(VERSION_INDEX);
                versions.createIndex(versionKeys(),new IndexOptions().name(VERSION_INDEX).unique(true));
                var resolver = MongoDurableGraphResolver.openVerified(client,name,template.getConverter(),Duration.ofSeconds(5)).orElseThrow();
                // Require a caller's actual primary transaction, not an adhoc read.
                assertTrue(resolver.resolve(null,pin).isEmpty());
                try (var session = client.startSession()) {
                    assertTrue(resolver.resolve(session,pin).isEmpty());
                }

                var plan = read(runner,resolver,pin).orElseThrow();
                assertEquals(pin,plan.pin());
                assertEquals(List.of("alpha","beta"),plan.orderedTaskIds());
                assertEquals("CompatiblePlan[redacted]",plan.toString());
                assertFalse(plan.toString().contains("synthetic-literal"));
                assertEquals(List.of("alpha","beta"),read(runner,resolver,historic).orElseThrow().orderedTaskIds());
                assertEquals(List.of("tenant-b-first","tenant-b-last"),
                        read(runner,resolver,new Pin("org-b",id,2)).orElseThrow().orderedTaskIds());
                assertTrue(read(runner,resolver,new Pin("org-other",id,2)).isEmpty());
                assertTrue(read(runner,resolver,new Pin("org-a",id,3)).isEmpty());
                assertTrue(read(runner,resolver,new Pin("org-a",id,4)).isEmpty());
                assertTrue(read(runner,resolver,new Pin("org-a",id,5)).isEmpty(),
                        "Native deterministic WAIT is gated until generation transitions and resume are proven");
                assertTrue(read(runner,resolver,new Pin("org-a",id,999)).isEmpty());

                var v2Filter = eq("_id",v2.getId());
                Document raw = versions.find(v2Filter).first();
                assertNotNull(raw);
                var first = raw.getList("tasks",Document.class).getFirst();
                assertEquals("DATA_TRANSFORM",first.get("type"));
                assertEquals(DataTransformTaskParameters.class.getName(),first.get("parameters",Document.class).get("_class"));
                assertEquals("synthetic-literal",first.get("parameters",Document.class).get("inputData"));

                // Mutable draft changes cannot change an already selected immutable version.
                draft.setTasks(List.of(task("changed","self")));
                draft.setStatus(WorkflowStatus.DRAFT); draft.setPublishedVersion(null);
                template.save(draft);
                assertEquals(List.of("alpha","beta"),read(runner,resolver,pin).orElseThrow().orderedTaskIds());
                assertTrue(read(runner,resolver,new Pin("org-a",id,999)).isEmpty());

                // Corrupt simulated historical BSON fields deliberately; restore each exact original.
                // Mongo equality/type coercion must not accept an array/alternate numeric pin or unsafe class.
                for (Mutation mutation : List.of(
                        new Mutation("organizationId",List.of("org-a","foreign")),
                        new Mutation("workflowDefinitionId",List.of(id,"foreign")),
                        new Mutation("version",2L),
                        new Mutation("snapshotType",List.of("PUBLISHED")),
                        new Mutation("_class","unexpected.type"),
                        new Mutation("tasks.0.type","SCRIPT_TASK"),
                        new Mutation("tasks.0.isTool",List.of(false)),
                        new Mutation("tasks.0.nextTaskId",42),
                        new Mutation("tasks.0.parameters._class","unexpected.type"),
                        new Mutation("tasks.0.parameters.operation","JSON_PARSE"),
                        new Mutation("tasks.0.parameters.expression","MD5"),
                        new Mutation("tasks.0.parameters.inputData",new Document("raw","malformed")),
                        new Mutation("tasks.0.parameters.inputData","{{ $variables.unbound }}"),
                        new Mutation("tasks.0.parameters.unknown","unexpected"),
                        new Mutation("tasks.1.taskId","alpha"),
                        new Mutation("tasks.1.nextTaskId","alpha"),
                        new Mutation("layout.alpha.studioChainOut","beta"),
                        new Mutation("layout.alpha.studioDoneWire","beta"),
                        new Mutation("trigger.type","MCP"),
                        new Mutation("variables",new Document("name","unknown")),
                        new Mutation("inputs",List.of(new Document("name","unknown"))))) {
                    assertEquals(1L,versions.updateOne(v2Filter,set(mutation.path(),mutation.value())).getMatchedCount());
                    assertTrue(read(runner,resolver,pin).isEmpty(),"Malformed or unsupported mapped graph must deny");
                    assertEquals(1L,versions.replaceOne(v2Filter,raw).getMatchedCount());
                    assertEquals(List.of("alpha","beta"),read(runner,resolver,pin).orElseThrow().orderedTaskIds());
                }
                // No task or execution side effects; this is only a snapshot read.
                assertEquals(6L,versions.countDocuments());
                assertEquals(0L,db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).countDocuments());
                versions.dropIndex(VERSION_INDEX);
                assertTrue(MongoDurableGraphResolver.openVerified(client,name,template.getConverter(),Duration.ofSeconds(5)).isEmpty());
                var lostIndex = runner.run((session, now) -> resolver.resolve(session,pin));
                assertFalse(lostIndex instanceof AdmissionTransactionRunner.Committed<Optional<CompatiblePlan>> committed
                        && committed.value().isPresent());
                System.out.println("PASS: actual immutable Spring-mapped published native hash graph, ordered metadata-only plan, historical pin independent of mutable draft, exact tenant/version, malformed shape/unsafe task rejection, index readiness; no execution");
            } finally {
                db.drop();
            }
        }
    }

    private record Mutation(String path,Object value) {}

    private static Optional<CompatiblePlan> read(AdmissionTransactionRunner runner,MongoDurableGraphResolver resolver,Pin pin) {
        var result = runner.run((session, now) -> resolver.resolve(session,pin));
        assertTrue(result instanceof AdmissionTransactionRunner.Committed<Optional<CompatiblePlan>>);
        return ((AdmissionTransactionRunner.Committed<Optional<CompatiblePlan>>) result).value();
    }

    private static WorkflowDefinition definition(String id,String org,String first,String last) {
        var definition = new WorkflowDefinition();
        definition.setId(id); definition.setOrganizationId(org); definition.setName("Synthetic QA graph");
        definition.setStatus(WorkflowStatus.PUBLISHED); definition.setPublishedVersion(2);
        definition.setTasks(List.of(task(first,last),task(last,null)));
        var position = new WorkflowDefinition.NodePosition();
        position.setX(10); position.setY(20); position.setDisplayName("synthetic");
        definition.setLayout(Map.of(first,position));
        definition.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());
        definition.setInputs(List.of()); definition.setVariables(Map.of());
        return definition;
    }
    private static WorkflowTask task(String id,String next) {
        var task = new WorkflowTask();
        task.setTaskId(id); task.setType(TaskType.DATA_TRANSFORM); task.setNextTaskId(next);
        var params = new DataTransformTaskParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH); params.setExpression("SHA-256"); params.setInputData("synthetic-literal");
        task.setParameters(params);
        return task;
    }
    private static WorkflowVersion snapshot(WorkflowVersionSnapshotMapper mapper,WorkflowDefinition draft,int version,
                                            WorkflowVersionSnapshotType type) {
        var snapshot = mapper.toSnapshot(draft,version,type,"synthetic-actor",null,null,null);
        snapshot.setId(UUID.randomUUID().toString());
        return snapshot;
    }
}
