package com.app.common.graph;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.app.common.graph.DurableLinearGraphValidator.*;
import static org.junit.jupiter.api.Assertions.*;

class DurableLinearGraphValidatorTest {
    private static final Pin PIN = new Pin("org","workflow",2);

    @Test
    void metadataOnlyImmutablePlanForExactNativeLinearPath() {
        WorkflowVersion snapshot = graph();
        var plan = validate(PIN,snapshot).orElseThrow();
        assertEquals(PIN,plan.pin());
        assertEquals(List.of("alpha","beta"),plan.orderedTaskIds());
        assertThrows(UnsupportedOperationException.class, () -> plan.orderedTaskIds().add("extra"));
        snapshot.getTasks().getFirst().setTaskId("changed");
        assertEquals(List.of("alpha","beta"),plan.orderedTaskIds());
        assertEquals("CompatiblePlan[redacted]",plan.toString());
        assertEquals("GraphPin[redacted]",plan.pin().toString());
    }

    @Test
    void exactPositivePublicationPinOnly() {
        reject(null);
        WorkflowVersion snapshot = graph();
        snapshot.setSnapshotType(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP);
        reject(snapshot);
        snapshot = graph(); snapshot.setOrganizationId("other"); reject(snapshot);
        snapshot = graph(); snapshot.setWorkflowDefinitionId("other"); reject(snapshot);
        snapshot = graph(); snapshot.setVersion(3); reject(snapshot);
        snapshot = graph(); snapshot.setVersion(null); reject(snapshot);
        snapshot = graph(); snapshot.setId(null); reject(snapshot);
        assertThrows(IllegalArgumentException.class, () -> new Pin("org","workflow",0));
    }

    @Test
    void onlyClosedNativeHashAndNoOtherTaskOrTool() {
        for (TaskType type : TaskType.values()) {
            if (type == TaskType.DATA_TRANSFORM) continue;
            WorkflowVersion snapshot = graph();
            snapshot.getTasks().getFirst().setType(type);
            reject(snapshot);
        }
        WorkflowVersion snapshot = graph(); snapshot.getTasks().getFirst().setIsTool(true); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().getFirst().setParameters(null); reject(snapshot);
        for (TransformOperation operation : TransformOperation.values()) {
            if (operation == TransformOperation.CALCULATE_HASH) continue;
            snapshot = graph(); params(snapshot).setOperation(operation); reject(snapshot);
        }
        snapshot = graph(); params(snapshot).setOperation(null); reject(snapshot);
        for (String expression : new String[]{"", "MD5","sha256","sha-256"," SHA-256 ", "{{algorithm}}",null}) {
            snapshot = graph(); params(snapshot).setExpression(expression); reject(snapshot);
        }
    }

    @Test
    void explicitBoundedTopologyOnly() {
        WorkflowVersion snapshot = graph(); snapshot.setTasks(List.of()); reject(snapshot);
        snapshot = graph(); snapshot.setTasks(null); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().getFirst().setNextTaskId(null); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().getFirst().setNextTaskId("absent"); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().getLast().setNextTaskId("alpha"); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().getLast().setTaskId("alpha"); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().getFirst().setTaskId("__reserved"); reject(snapshot);
        snapshot = graph(); snapshot.getTasks().set(1,null); reject(snapshot);
        var excessive = new ArrayList<WorkflowTask>();
        for (int i=0; i <= MAX_STEPS; i++) excessive.add(task("step"+i,i==MAX_STEPS?null:"step"+(i+1)));
        snapshot = graph(); snapshot.setTasks(excessive); reject(snapshot);
        snapshot = graph(); snapshot.setTasks(List.of(task("single",null)));
        assertEquals(List.of("single"),validate(PIN,snapshot).orElseThrow().orderedTaskIds());
    }

    @Test
    void denyExpressionsUnboundedAndNonStringsWithoutInterpreting() {
        for (Object literal : new Object[]{"", "{{ $input.value }}", "a{{ $tasks.step.result }}",
                "literal".repeat(200),"é".repeat(513),String.valueOf((char)0xD800), false,42,Map.of("key","value"),List.of("value")}) {
            WorkflowVersion snapshot = graph(); params(snapshot).setInputData(literal); reject(snapshot);
        }
        WorkflowVersion snapshot = graph(); params(snapshot).setInputData(null); reject(snapshot);
        snapshot = graph(); params(snapshot).setInputData("é".repeat(512));
        assertTrue(validate(PIN,snapshot).isPresent()); // 1024 UTF-8 bytes
    }

    @Test
    void manualEmptyContextAndPresentationOnlyLayout() {
        WorkflowVersion snapshot = graph();
        var coordinate = new WorkflowDefinition.NodePosition();
        coordinate.setX(20); coordinate.setY(30); coordinate.setDisplayName("synthetic");
        snapshot.setLayout(Map.of("alpha",coordinate));
        snapshot.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());
        assertTrue(validate(PIN,snapshot).isPresent());
        coordinate.setStudioChainOut("beta"); reject(snapshot);
        coordinate.setStudioChainOut(""); coordinate.setStudioDoneWire("beta"); reject(snapshot);
        coordinate.setStudioDoneWire(""); snapshot.setLayout(Map.of("orphan",coordinate)); reject(snapshot);
        snapshot = graph(); snapshot.setInputs(List.of(new WorkflowDefinition.WorkflowInput())); reject(snapshot);
        snapshot = graph(); snapshot.setVariables(Map.of("unbound",new com.app.common.model.variable.VariableValue())); reject(snapshot);
        for (TriggerType type : TriggerType.values()) {
            if (type == TriggerType.MANUAL) continue;
            snapshot = graph(); snapshot.setTrigger(TriggerConfig.builder().type(type).build()); reject(snapshot);
        }
    }

    private static WorkflowVersion graph() {
        return WorkflowVersion.builder().id("snapshot").organizationId("org").workflowDefinitionId("workflow")
                .version(2).snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .tasks(new ArrayList<>(List.of(task("alpha","beta"),task("beta",null)))).build();
    }
    private static WorkflowTask task(String id,String next) {
        var task = new WorkflowTask();
        task.setTaskId(id); task.setType(TaskType.DATA_TRANSFORM); task.setNextTaskId(next);
        var params = new DataTransformTaskParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH); params.setExpression("SHA-256");
        params.setInputData("synthetic-literal");
        task.setParameters(params);
        return task;
    }
    private static DataTransformTaskParameters params(WorkflowVersion snapshot) {
        return (DataTransformTaskParameters)snapshot.getTasks().getFirst().getParameters();
    }
    private static void reject(WorkflowVersion snapshot) {
        assertTrue(validate(PIN,snapshot).isEmpty());
    }
}
