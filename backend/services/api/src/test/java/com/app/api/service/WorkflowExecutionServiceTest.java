package com.app.api.service;

import com.app.common.constant.ExecutionProtocol;
import com.app.api.config.properties.DemoRootAdmissionFixture;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.constant.ExecutionType;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerType;
import com.app.messaging.dispatch.ExecutionMessageDispatcherRegistry;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowExecutionServiceTest {

    @Mock private WorkflowExecutionRepository executionRepository;
    @Mock private WorkflowDefinitionRepository definitionRepository;
    @Mock private WorkflowTaskExecutionRepository taskExecutionRepository;
    @Mock private WorkflowVersionRepository versionRepository;
    @Mock private ExecutionMessageDispatcherRegistry messageDispatcherRegistry;
    @Mock private ExecutionSyncWaiter syncWaiter;
    @Mock private HumanTaskResponseService humanTaskResponseService;
    @Mock private OrganizationAccess organizationAccess;

    private WorkflowExecutionService service;

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn("org-1");
        lenient().when(executionRepository.save(any())).thenAnswer(inv -> {
            WorkflowExecution exec = inv.getArgument(0);
            if (exec.getId() == null) {
                exec.setId("exec-1");
            }
            return exec;
        });
        service = new WorkflowExecutionService(
                executionRepository,
                definitionRepository,
                taskExecutionRepository,
                versionRepository,
                messageDispatcherRegistry,
                syncWaiter,
                humanTaskResponseService,
                DemoRootAdmissionFixture.properties(),
                organizationAccess);
    }

    @Test
    void triggerExecutionForOrganization_pinsVersionAndValidatesExistence() {
        WorkflowDefinition def = WorkflowDefinition.builder().id("wf-1").organizationId("org-1").build();
        when(definitionRepository.findByIdAndOrganizationId("wf-1", "org-1")).thenReturn(Optional.of(def));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 2))
                .thenReturn(Optional.of(WorkflowVersion.builder().version(2).build()));

        WorkflowExecution exec = service.triggerExecutionForOrganization(
                "wf-1", "org-1", Map.of(), ExecutionType.ASYNC, TriggerType.WEBHOOK, 2);

        assertThat(exec.getExecutionProtocol()).isEqualTo(ExecutionProtocol.LEGACY_V1);
        assertThat(exec.getWorkflowVersion()).isEqualTo(2);
        assertThat(exec.getOrganizationId()).isEqualTo("org-1");
        verify(messageDispatcherRegistry).dispatch(ExecutionType.ASYNC, exec.getId());

        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 99))
                .thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.triggerExecutionForOrganization(
                "wf-1", "org-1", Map.of(), ExecutionType.ASYNC, TriggerType.WEBHOOK, 99));
    }

    @Test
    void triggerExecution_manualLeavesWorkflowVersionNull_andGetAllExecutionsCapsPageSize() {
        WorkflowDefinition def = WorkflowDefinition.builder().id("wf-1").organizationId("org-1").build();
        when(definitionRepository.findByIdAndOrganizationId("wf-1", "org-1")).thenReturn(Optional.of(def));

        WorkflowExecution exec = service.triggerExecution("wf-1", null, ExecutionType.ASYNC);
        assertThat(exec.getWorkflowVersion()).isNull();

        when(executionRepository.findHistorySummaries(eq("org-1"), any()))
                .thenReturn(Page.empty());
        service.getAllExecutions(PageRequest.of(0, 500));

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(executionRepository).findHistorySummaries(eq("org-1"), captor.capture());
        assertThat(captor.getValue().getPageSize()).isEqualTo(100);
        assertThat(captor.getValue().getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "startTime", "_id"));

        service.getAllExecutions(PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "startTime")));
        assertThrows(ValidationException.class, () ->
                service.getAllExecutions(PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "unknownField"))));
        assertThrows(ValidationException.class, () ->
                service.getAllExecutions(PageRequest.of(6000, 20, Sort.by(Sort.Direction.DESC, "startTime"))));
        assertThrows(ValidationException.class, () ->
                service.getAllExecutions(PageRequest.of(0, 20, Sort.by("startTime", "startTime"))));
    }

    @Test
    void executionReadsUseTenantScopedLookupAndHideForeignOrMissingRows() {
        WorkflowExecution own = new WorkflowExecution();
        own.setId("own-execution");
        own.setOrganizationId("org-1");
        when(executionRepository.findByIdAndOrganizationId("own-execution", "org-1"))
                .thenReturn(Optional.of(own));
        when(executionRepository.findByIdAndOrganizationId("foreign-or-missing", "org-1"))
                .thenReturn(Optional.empty());

        assertThat(service.getExecutionById("own-execution")).isSameAs(own);
        assertThrows(ResourceNotFoundException.class, () -> service.getExecutionById("foreign-or-missing"));
        assertThrows(ResourceNotFoundException.class, () -> service.getTaskExecutions("foreign-or-missing"));
        verify(executionRepository, never()).findById(any());
        verifyNoInteractions(taskExecutionRepository);
    }

}
