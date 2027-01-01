package com.app.core.service;

import com.app.common.constant.ExecutionProtocol;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PublishedRuntimePinTest {

    @Mock private WorkflowDefinitionRepository definitions;
    @Mock private WorkflowVersionRepository versions;
    @Mock private WorkflowExecutionRepository executions;
    @Mock private WorkflowTaskExecutionRepository tasks;
    @Mock private ExecutionEventPublisher events;
    @Mock private TaskExecutor taskExecutor;

    private PinnedWorkflowDefinitionResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new PinnedWorkflowDefinitionResolver(definitions, versions,
                new WorkflowVersionSnapshotMapper());
    }

    @Test
    void scopedPublicationRemainsExecutableIndependentOfCurrentDraft() {
        when(versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-a", "wf-a", 2))
                .thenReturn(Optional.of(snapshot("org-a", "wf-a", 2, WorkflowVersionSnapshotType.PUBLISHED)));

        WorkflowDefinition result = resolver.resolveForExecution(execution("org-a", 2));

        assertThat(result.getOrganizationId()).isEqualTo("org-a");
        assertThat(result.getId()).isEqualTo("wf-a");
        assertThat(result.getPublishedVersion()).isEqualTo(2);
        assertThat(result.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        verifyNoInteractions(definitions);
    }

    @Test
    void scopedSnapshotsMustMatchTheExactPublishedTuple() {
        List<WorkflowVersion> invalidSnapshots = List.of(
                snapshot("org-a", "wf-a", 2, WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP),
                snapshot("org-a", "wf-a", 2, null),
                snapshot("org-b", "wf-a", 2, WorkflowVersionSnapshotType.PUBLISHED),
                snapshot("org-a", "wf-b", 2, WorkflowVersionSnapshotType.PUBLISHED),
                snapshot("org-a", "wf-a", 3, WorkflowVersionSnapshotType.PUBLISHED),
                snapshot(null, "wf-a", 2, WorkflowVersionSnapshotType.PUBLISHED),
                snapshot(" ", "wf-a", 2, WorkflowVersionSnapshotType.PUBLISHED));

        for (WorkflowVersion invalid : invalidSnapshots) {
            when(versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-a", "wf-a", 2))
                    .thenReturn(Optional.of(invalid));
            assertThatThrownBy(() -> resolver.resolveForExecution(execution("org-a", 2)))
                    .isInstanceOf(ResourceNotFoundException.class);
        }
        verifyNoInteractions(definitions);
    }

    @Test
    void nonPositiveExplicitPinIsNotInterpretedAsDraft() {
        assertThatThrownBy(() -> resolver.resolveForExecution(execution("org-a", 0)))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> resolver.resolveForExecution(execution("org-a", -1)))
                .isInstanceOf(ResourceNotFoundException.class);
        verifyNoInteractions(definitions, versions);
    }

    @Test
    void legacyPinStillResolvesAValidPublicationButNeverABackup() {
        when(versions.findByWorkflowDefinitionIdAndVersion("wf-a", 2))
                .thenReturn(Optional.of(snapshot("org-a", "wf-a", 2, WorkflowVersionSnapshotType.PUBLISHED)),
                        Optional.of(snapshot("org-a", "wf-a", 2, WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP)));

        assertThat(resolver.resolveForExecution(execution(null, 2)).getPublishedVersion()).isEqualTo(2);
        assertThatThrownBy(() -> resolver.resolveForExecution(execution(null, 2)))
                .isInstanceOf(ResourceNotFoundException.class);
        verifyNoInteractions(definitions);
    }

    @Test
    void unpinnedDraftPathRemainsCompatible() {
        WorkflowDefinition draft = WorkflowDefinition.builder().id("wf-a").organizationId("org-a")
                .status(WorkflowStatus.DRAFT).build();
        when(definitions.findByIdAndOrganizationId("wf-a", "org-a")).thenReturn(Optional.of(draft));
        when(definitions.findById("wf-a")).thenReturn(Optional.of(draft));

        assertThat(resolver.resolveForExecution(execution("org-a", null))).isSameAs(draft);
        assertThat(resolver.resolveForExecution(execution(null, null))).isSameAs(draft);
        verifyNoInteractions(versions);
    }

    @Test
    void backupPinFailsAtEngineEntryBeforeClaimEventOrTask() {
        WorkflowExecution execution = execution("org-a", 2);
        when(executions.findLegacyById("exec-a")).thenReturn(Optional.of(execution));
        when(versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-a", "wf-a", 2))
                .thenReturn(Optional.of(snapshot("org-a", "wf-a", 2, WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP)));

        WorkflowEngine engine = new WorkflowEngine(List.of(taskExecutor), executions, tasks, resolver,
                events, 1, 1, 1, 30_000L);
        try {
            assertThatThrownBy(() -> engine.processExecution("exec-a"))
                    .isInstanceOf(ResourceNotFoundException.class);
            assertThat(execution.getStatus()).isEqualTo(WorkflowExecutionStatus.QUEUED);
            verify(executions).findLegacyById("exec-a");
            verifyNoMoreInteractions(executions);
            verifyNoInteractions(definitions, tasks, events, taskExecutor);
        } finally {
            engine.shutdown();
        }
    }

    private static WorkflowExecution execution(String organizationId, Integer pin) {
        WorkflowExecution execution = new WorkflowExecution();
        execution.setId("exec-a");
        execution.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        execution.setWorkflowDefinitionId("wf-a");
        execution.setOrganizationId(organizationId);
        execution.setWorkflowVersion(pin);
        execution.setStatus(WorkflowExecutionStatus.QUEUED);
        return execution;
    }

    private static WorkflowVersion snapshot(String organizationId, String definitionId, int version,
                                            WorkflowVersionSnapshotType snapshotType) {
        return WorkflowVersion.builder().organizationId(organizationId).workflowDefinitionId(definitionId)
                .version(version).snapshotType(snapshotType).name("Synthetic version").build();
    }
}
