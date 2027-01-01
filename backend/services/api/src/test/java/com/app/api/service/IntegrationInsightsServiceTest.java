package com.app.api.service;

import com.app.api.dto.IntegrationInsightsResponse;
import com.app.api.dto.UseCaseInsightsItem;
import com.app.api.dto.UseCaseInsightsResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.persistence.entity.IntegrationEntity;
import com.app.persistence.repository.IntegrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IntegrationInsightsServiceTest {

    private static final String ORG_ID = "org-1";

    @Mock
    private IntegrationRepository integrationRepository;

    @Mock
    private WorkflowDefinitionRepository workflowDefinitionRepository;

    @Mock
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Mock
    private OrganizationAccess organizationAccess;

    @InjectMocks
    private IntegrationInsightsService service;

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG_ID);
    }

    @Test
    void getInsights_unknownIntegration_throwsNotFound() {
        when(integrationRepository.findByIdAndOrganizationId("missing", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.getInsights("missing"));
    }

    @Test
    void getInsights_otherOrganizationIntegration_isNotFoundAndNoUseCaseQuery() {
        when(integrationRepository.findByIdAndOrganizationId("other-org-int", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.getInsights("other-org-int"));
        verify(workflowDefinitionRepository, never()).findByIntegrationIdAndOrganizationId(any(), any());
    }

    @Test
    void getInsights_queriesReceiveCallerOrganizationId() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of());

        service.getInsights("int-1");

        verify(integrationRepository).findByIdAndOrganizationId("int-1", ORG_ID);
        verify(workflowDefinitionRepository).findByIntegrationIdAndOrganizationId("int-1", ORG_ID);
        verify(integrationRepository, never()).findById(any());
    }

    @Test
    void getInsights_withoutOrganizationContext_failsClosed() {
        when(organizationAccess.requireOrganizationId()).thenThrow(new ValidationException("Missing organization context"));

        assertThrows(ValidationException.class, () -> service.getInsights("int-1"));
        verify(integrationRepository, never()).findByIdAndOrganizationId(any(), any());
    }

    @Test
    void getUseCaseInsights_otherOrganizationWorkflow_isNotFound() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        when(workflowDefinitionRepository.findByIdAndOrganizationId("other-org-wf", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.getUseCaseInsights("int-1", "other-org-wf"));
        verify(workflowExecutionRepository, never()).findTop10ByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc(any());
    }

    @Test
    void getInsights_noUseCases_returnsEmptyMetrics() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of());

        IntegrationInsightsResponse response = service.getInsights("int-1");

        assertEquals("int-1", response.getIntegrationId());
        assertEquals(0, response.getUseCaseCount());
        assertEquals(0, response.getTotalRuns());
        assertEquals(0, response.getUseCases().size());
    }

    @Test
    void getInsights_withUseCases_aggregatesCountsAndExcludesTestRunsViaRepository() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));

        WorkflowDefinition wf = WorkflowDefinition.builder()
                .id("wf-1")
                .name("Sync Contacts")
                .useCaseTitle("Daily sync")
                .integrationId("int-1")
                .build();
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of(wf));

        when(workflowExecutionRepository.countByWorkflowDefinitionIdInAndTargetTaskIdIsNull(List.of("wf-1")))
                .thenReturn(10L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdInAndTargetTaskIdIsNullAndStatus(
                List.of("wf-1"), WorkflowExecutionStatus.COMPLETED)).thenReturn(7L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdInAndTargetTaskIdIsNullAndStatus(
                List.of("wf-1"), WorkflowExecutionStatus.FAILED)).thenReturn(2L);

        WorkflowExecution latest = new WorkflowExecution();
        latest.setStartTime(Instant.parse("2026-01-15T10:00:00Z"));
        when(workflowExecutionRepository.findFirstByWorkflowDefinitionIdInAndTargetTaskIdIsNullOrderByStartTimeDesc(
                List.of("wf-1"))).thenReturn(Optional.of(latest));

        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNull("wf-1"))
                .thenReturn(10L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.COMPLETED))).thenReturn(7L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED))).thenReturn(2L);
        when(workflowExecutionRepository.findFirstByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc("wf-1"))
                .thenReturn(Optional.of(latest));

        IntegrationInsightsResponse response = service.getInsights("int-1");

        assertEquals(1, response.getUseCaseCount());
        assertEquals(10, response.getTotalRuns());
        assertEquals(7, response.getCompletedRuns());
        assertEquals(2, response.getFailedRuns());
        assertEquals(1, response.getInProgressRuns());

        UseCaseInsightsItem row = response.getUseCases().get(0);
        assertEquals("wf-1", row.getWorkflowDefinitionId());
        assertEquals("Daily sync", row.getUseCaseTitle());
        assertEquals(10, row.getTotalRuns());
        assertEquals(1, row.getInProgressRuns());

        verify(workflowExecutionRepository).countByWorkflowDefinitionIdInAndTargetTaskIdIsNull(any());
    }

    @Test
    void getInsights_noRuns_lastRunAtIsNull() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition wf = WorkflowDefinition.builder().id("wf-1").name("Empty").integrationId("int-1").build();
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of(wf));
        when(workflowExecutionRepository.countByWorkflowDefinitionIdInAndTargetTaskIdIsNull(List.of("wf-1")))
                .thenReturn(0L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdInAndTargetTaskIdIsNullAndStatus(
                List.of("wf-1"), WorkflowExecutionStatus.COMPLETED)).thenReturn(0L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdInAndTargetTaskIdIsNullAndStatus(
                List.of("wf-1"), WorkflowExecutionStatus.FAILED)).thenReturn(0L);
        when(workflowExecutionRepository.findFirstByWorkflowDefinitionIdInAndTargetTaskIdIsNullOrderByStartTimeDesc(
                List.of("wf-1"))).thenReturn(Optional.empty());
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNull("wf-1")).thenReturn(0L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.COMPLETED))).thenReturn(0L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED))).thenReturn(0L);
        when(workflowExecutionRepository.findFirstByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc("wf-1"))
                .thenReturn(Optional.empty());

        IntegrationInsightsResponse response = service.getInsights("int-1");

        assertNull(response.getLastRunAt());
        assertNull(response.getUseCases().get(0).getLastRunAt());
    }

    @Test
    void getUseCaseInsights_workflowNotOnIntegration_throws() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition wf = WorkflowDefinition.builder().id("wf-1").integrationId("other-int").build();
        when(workflowDefinitionRepository.findByIdAndOrganizationId("wf-1", ORG_ID)).thenReturn(Optional.of(wf));

        assertThrows(IllegalArgumentException.class, () -> service.getUseCaseInsights("int-1", "wf-1"));
    }

    @Test
    void getUseCaseInsights_returnsMetricsAndRecentExecutions() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition wf = WorkflowDefinition.builder()
                .id("wf-1")
                .name("Sync")
                .useCaseTitle("Daily sync")
                .useCaseDescription("Desc")
                .integrationId("int-1")
                .build();
        when(workflowDefinitionRepository.findByIdAndOrganizationId("wf-1", ORG_ID)).thenReturn(Optional.of(wf));

        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNull("wf-1")).thenReturn(3L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.COMPLETED))).thenReturn(2L);
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED))).thenReturn(1L);

        WorkflowExecution recent = new WorkflowExecution();
        recent.setId("exec-1");
        recent.setStatus(WorkflowExecutionStatus.COMPLETED);
        recent.setStartTime(Instant.parse("2026-01-15T10:00:00Z"));
        when(workflowExecutionRepository.findFirstByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc("wf-1"))
                .thenReturn(Optional.of(recent));
        when(workflowExecutionRepository.findTop10ByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc("wf-1"))
                .thenReturn(List.of(recent));

        UseCaseInsightsResponse response = service.getUseCaseInsights("int-1", "wf-1");

        assertEquals("int-1", response.getIntegrationId());
        assertEquals("wf-1", response.getWorkflowDefinitionId());
        assertEquals("Daily sync", response.getUseCaseTitle());
        assertEquals(3, response.getTotalRuns());
        assertEquals(1, response.getRecentExecutions().size());
        assertEquals("exec-1", response.getRecentExecutions().get(0).getExecutionId());
        assertTrue(response.getInProgressRuns() == 0);
    }
}
