package com.app.persistence.service;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.variable.VariableValue;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class WorkflowVersionSnapshotMapper {

    private static final TypeReference<List<WorkflowTask>> TASKS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, WorkflowDefinition.NodePosition>> LAYOUT_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, VariableValue>> VARIABLES_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<WorkflowDefinition.WorkflowInput>> INPUTS_TYPE = new TypeReference<>() {};

    private final ObjectMapper objectMapper;

    public WorkflowVersionSnapshotMapper() {
        this.objectMapper = configureMapper(new ObjectMapper());
    }

    @Autowired
    public WorkflowVersionSnapshotMapper(ObjectMapper objectMapper) {
        ObjectMapper base = objectMapper != null ? objectMapper.copy() : new ObjectMapper();
        this.objectMapper = configureMapper(base);
    }

    private static ObjectMapper configureMapper(ObjectMapper mapper) {
        return mapper
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    /**
     * Runtime readers must only accept an exact tenant-scoped published pin.
     * The general history mapper remains usable for pre-restore backups.
     */
    public static boolean matchesPublishedPin(WorkflowVersion snapshot, String organizationId,
                                              String workflowDefinitionId, Integer version) {
        return snapshot != null
                && organizationId != null && !organizationId.isBlank()
                && workflowDefinitionId != null && !workflowDefinitionId.isBlank()
                && version != null && version > 0
                && snapshot.getSnapshotType() == WorkflowVersionSnapshotType.PUBLISHED
                && organizationId.equals(snapshot.getOrganizationId())
                && workflowDefinitionId.equals(snapshot.getWorkflowDefinitionId())
                && version.equals(snapshot.getVersion());
    }

    public WorkflowDefinition toReadOnlyDefinition(WorkflowVersion version) {
        Objects.requireNonNull(version, "WorkflowVersion must not be null");

        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId(version.getWorkflowDefinitionId());
        definition.setOrganizationId(version.getOrganizationId());
        definition.setName(version.getName());
        definition.setTasks(deepCopy(version.getTasks(), TASKS_TYPE));
        definition.setTrigger(deepCopy(version.getTrigger(), TriggerConfig.class));
        definition.setLayout(deepCopy(version.getLayout(), LAYOUT_TYPE));
        definition.setVariables(deepCopy(version.getVariables(), VARIABLES_TYPE));
        definition.setInputs(deepCopy(version.getInputs(), INPUTS_TYPE));
        definition.setIntegrationId(version.getIntegrationId());
        definition.setUseCaseTitle(version.getUseCaseTitle());
        definition.setUseCaseDescription(version.getUseCaseDescription());
        definition.setPublishedVersion(version.getVersion());
        definition.setStatus(WorkflowStatus.PUBLISHED);
        definition.setHasUnpublishedChanges(false);
        definition.setCreatedAt(version.getCreatedAt());
        definition.setUpdatedAt(version.getUpdatedAt());
        definition.setCreatedBy(version.getCreatedBy());
        definition.setLastModifiedBy(version.getLastModifiedBy());
        return definition;
    }

    public WorkflowVersion toSnapshot(
            WorkflowDefinition draft,
            int version,
            WorkflowVersionSnapshotType snapshotType,
            String publishedBy,
            String publishedByEmail,
            String changeNote,
            Integer restoredFromVersion) {
        Objects.requireNonNull(draft, "WorkflowDefinition must not be null");
        Objects.requireNonNull(snapshotType, "WorkflowVersionSnapshotType must not be null");

        return WorkflowVersion.builder()
                .organizationId(draft.getOrganizationId())
                .workflowDefinitionId(draft.getId())
                .version(version)
                .snapshotType(snapshotType)
                .name(draft.getName())
                .tasks(deepCopy(draft.getTasks(), TASKS_TYPE))
                .trigger(deepCopy(draft.getTrigger(), TriggerConfig.class))
                .layout(deepCopy(draft.getLayout(), LAYOUT_TYPE))
                .variables(deepCopy(draft.getVariables(), VARIABLES_TYPE))
                .inputs(deepCopy(draft.getInputs(), INPUTS_TYPE))
                .integrationId(draft.getIntegrationId())
                .useCaseTitle(draft.getUseCaseTitle())
                .useCaseDescription(draft.getUseCaseDescription())
                .publishedAt(Instant.now())
                .publishedBy(publishedBy)
                .publishedByEmail(publishedByEmail)
                .changeNote(changeNote)
                .restoredFromVersion(restoredFromVersion)
                .build();
    }

    public void applySnapshotToDraft(WorkflowVersion snapshot, WorkflowDefinition targetDraft) {
        Objects.requireNonNull(snapshot, "WorkflowVersion snapshot must not be null");
        Objects.requireNonNull(targetDraft, "Target WorkflowDefinition must not be null");

        targetDraft.setName(snapshot.getName());
        targetDraft.setTasks(deepCopy(snapshot.getTasks(), TASKS_TYPE));
        targetDraft.setTrigger(deepCopy(snapshot.getTrigger(), TriggerConfig.class));
        targetDraft.setLayout(deepCopy(snapshot.getLayout(), LAYOUT_TYPE));
        targetDraft.setVariables(deepCopy(snapshot.getVariables(), VARIABLES_TYPE));
        targetDraft.setInputs(deepCopy(snapshot.getInputs(), INPUTS_TYPE));
        targetDraft.setIntegrationId(snapshot.getIntegrationId());
        targetDraft.setUseCaseTitle(snapshot.getUseCaseTitle());
        targetDraft.setUseCaseDescription(snapshot.getUseCaseDescription());
    }

    private <T> T deepCopy(T source, Class<T> targetType) {
        if (source == null) {
            return null;
        }
        try {
            byte[] json = objectMapper.writeValueAsBytes(source);
            return objectMapper.readValue(json, targetType);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deep-copy " + targetType.getSimpleName(), ex);
        }
    }

    private <T> T deepCopy(T source, TypeReference<T> targetType) {
        if (source == null) {
            return null;
        }
        try {
            byte[] json = objectMapper.writeValueAsBytes(source);
            return objectMapper.readValue(json, targetType);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deep-copy workflow snapshot payload", ex);
        }
    }
}
