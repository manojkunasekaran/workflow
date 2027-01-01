package com.app.persistence.admission;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.task.parameters.WaitTaskParameters;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Synthetic actual mapped publication fixtures; never an authority or runtime composition. */
final class NativeGraphAdmissionFixture {
    private NativeGraphAdmissionFixture() {}

    static WorkflowVersion compatible(String org, String workflow, int version) {
        var task = new WorkflowTask();
        task.setTaskId("hash-one");
        task.setType(TaskType.DATA_TRANSFORM);
        var parameters = new DataTransformTaskParameters();
        parameters.setOperation(TransformOperation.CALCULATE_HASH);
        parameters.setExpression("SHA-256");
        parameters.setInputData("synthetic-literal");
        task.setParameters(parameters);
        return snapshot(org, workflow, version, List.of(task));
    }

    /** Low-level non-worker test only: a model fixture is not verified source authority. */
    static NativeGraphBinding.Binding syntheticBinding(String org) {
        var snapshot = compatible(org, "wf", 1);
        return NativeGraphBinding.fromSnapshot(new AdmissionHmac(new byte[32]),
                new com.app.common.graph.DurableLinearGraphValidator.Pin(org, "wf", 1), snapshot).orElseThrow();
    }

    /** Valid legacy no-input MANUAL workflow, deliberately outside the native subset. */
    static WorkflowVersion unsupportedWait(String org, String workflow, int version) {
        var task = new WorkflowTask();
        task.setTaskId("wait-one");
        task.setType(TaskType.WAIT);
        task.setParameters(new WaitTaskParameters(1000L));
        return snapshot(org, workflow, version, List.of(task));
    }

    private static WorkflowVersion snapshot(String org, String workflow, int version, List<WorkflowTask> tasks) {
        var draft = new WorkflowDefinition();
        draft.setId(workflow);
        draft.setOrganizationId(org);
        draft.setName("Synthetic");
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(version);
        draft.setTasks(tasks);
        draft.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());
        draft.setInputs(List.of());
        draft.setVariables(Map.of());
        var result = new WorkflowVersionSnapshotMapper().toSnapshot(draft, version,
                WorkflowVersionSnapshotType.PUBLISHED, "synthetic-actor", null, null, null);
        result.setId(UUID.randomUUID().toString());
        return result;
    }
}
