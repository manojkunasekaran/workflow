package com.app.api.service;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.dto.IntegrationInsightsResponse;
import com.app.api.dto.IntegrationInsightsRetryResponse;
import com.app.api.dto.RecentExecutionInsightItem;
import com.app.api.dto.UseCaseInsightsItem;
import com.app.api.dto.UseCaseInsightsResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.persistence.entity.IntegrationEntity;
import com.app.persistence.repository.IntegrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IntegrationInsightsOperationsServiceTest {

    private static final String ORG_ID = "org-1";

    @Mock
    private IntegrationRepository integrationRepository;

    @Mock
    private WorkflowDefinitionRepository workflowDefinitionRepository;

    @Mock
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Mock
    private IntegrationInsightsService integrationInsightsService;

    @Mock
    private WorkflowExecutionService workflowExecutionService;

    @Mock
    private OrganizationAccess organizationAccess;

    private WorkflowApiProperties workflowApiProperties;

    @InjectMocks
    private IntegrationInsightsOperationsService service;

    @BeforeEach
    void setUpProperties() {
        workflowApiProperties = new WorkflowApiProperties();
        workflowApiProperties.getInsights().setMaxRetryBatchSize(2);
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG_ID);
        service = new IntegrationInsightsOperationsService(
                integrationRepository,
                workflowDefinitionRepository,
                workflowExecutionRepository,
                integrationInsightsService,
                workflowExecutionService,
                workflowApiProperties,
                organizationAccess);
    }

    @Test
    void exportInsightsCsv_unknownIntegration_throwsNotFound() {
        when(integrationRepository.findByIdAndOrganizationId("missing", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.exportInsightsCsv("missing"));
    }

    @Test
    void exportInsightsCsv_otherOrganizationIntegration_isNotFoundAndNoInsightsRead() {
        when(integrationRepository.findByIdAndOrganizationId("other-org-int", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.exportInsightsCsv("other-org-int"));
        verify(integrationInsightsService, never()).getInsights(any());
    }

    @Test
    void exportFilename_otherOrganizationIntegration_isNotFound() {
        when(integrationRepository.findByIdAndOrganizationId("other-org-int", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.exportFilename("other-org-int"));
    }

    @Test
    void exportUseCaseInsightsCsv_otherOrganizationIntegration_isNotFound() {
        when(integrationRepository.findByIdAndOrganizationId("other-org-int", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class,
                () -> service.exportUseCaseInsightsCsv("other-org-int", "wf-1"));
        verify(integrationInsightsService, never()).getUseCaseInsights(any(), any());
    }

    @Test
    void retryFailedExecutions_otherOrganizationWorkflow_isNotFoundAndNothingQueued() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        when(workflowDefinitionRepository.findByIdAndOrganizationId("other-org-wf", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class,
                () -> service.retryFailedExecutions("int-1", Optional.of("other-org-wf")));
        verify(workflowExecutionService, never()).triggerExecution(any(), any(), any(), any());
    }

    @Test
    void retryFailedExecutions_withoutOrganizationContext_failsClosed() {
        when(organizationAccess.requireOrganizationId()).thenThrow(new ValidationException("Missing organization context"));

        assertThrows(ValidationException.class, () -> service.retryFailedExecutions("int-1", Optional.empty()));
        verify(integrationRepository, never()).findByIdAndOrganizationId(any(), any());
    }

    @Test
    void exportInsightsCsv_includesSummaryAndUseCaseRows() {
        IntegrationEntity integration = new IntegrationEntity();
        integration.setId("int-1");
        integration.setName("Gmail to CRM");
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(integration));

        UseCaseInsightsItem useCase = UseCaseInsightsItem.builder()
                .workflowDefinitionId("wf-1")
                .useCaseTitle("Sync contacts")
                .workflowName("sync-contacts")
                .totalRuns(10)
                .completedRuns(8)
                .failedRuns(2)
                .inProgressRuns(0)
                .build();

        when(integrationInsightsService.getInsights("int-1")).thenReturn(
                IntegrationInsightsResponse.builder()
                        .integrationId("int-1")
                        .totalRuns(10)
                        .completedRuns(8)
                        .failedRuns(2)
                        .inProgressRuns(0)
                        .useCases(List.of(useCase))
                        .build());

        byte[] csv = service.exportInsightsCsv("int-1");
        String text = new String(csv, StandardCharsets.UTF_8);

        assertTrue(text.contains("INTEGRATION"));
        assertTrue(text.contains("USE_CASE"));
        assertTrue(text.contains("Gmail to CRM"));
        assertTrue(text.contains("Sync contacts"));
    }

    @Test
    void exportInsightsCsv_neutralizesUntrustedIntegrationAndUseCaseNames() {
        IntegrationEntity integration = new IntegrationEntity();
        integration.setId("int-1");
        integration.setName("=1+2");
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(integration));
        when(integrationInsightsService.getInsights("int-1")).thenReturn(
                IntegrationInsightsResponse.builder().integrationId("int-1").useCases(List.of(
                        UseCaseInsightsItem.builder().workflowDefinitionId("wf-1")
                                .useCaseTitle(" @SUM(A1)").workflowName("-1+2").build())).build());

        String csv = new String(service.exportInsightsCsv("int-1"), StandardCharsets.UTF_8);
        assertTrue(csv.contains("\"'=1+2\""));
        assertTrue(csv.contains("\"' @SUM(A1)\""));
        assertTrue(csv.contains("\"'-1+2\""));
    }

    @Test
    void exportUseCaseInsightsCsv_includesSummaryAndRecentRuns() {
        IntegrationEntity integration = new IntegrationEntity();
        integration.setId("int-1");
        integration.setName("Gmail to CRM");
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(integration));

        when(integrationInsightsService.getUseCaseInsights("int-1", "wf-1")).thenReturn(
                UseCaseInsightsResponse.builder()
                        .integrationId("int-1")
                        .workflowDefinitionId("wf-1")
                        .useCaseTitle("Sync contacts")
                        .workflowName("sync-contacts")
                        .totalRuns(5)
                        .completedRuns(4)
                        .failedRuns(1)
                        .inProgressRuns(0)
                        .recentExecutions(List.of(
                                RecentExecutionInsightItem.builder()
                                        .executionId("exec-1")
                                        .status(WorkflowExecutionStatus.FAILED)
                                        .build()))
                        .build());

        byte[] csv = service.exportUseCaseInsightsCsv("int-1", "wf-1");
        String text = new String(csv, StandardCharsets.UTF_8);

        assertTrue(text.contains("USE_CASE_SUMMARY"));
        assertTrue(text.contains("RECENT_RUN"));
        assertTrue(text.contains("exec-1"));
    }

    @Test
    void retryFailedExecutions_noFailures_returnsEmptyResult() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition def = new WorkflowDefinition();
        def.setId("wf-1");
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of(def));
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED))).thenReturn(0L);

        IntegrationInsightsRetryResponse response =
                service.retryFailedExecutions("int-1", Optional.empty());

        assertEquals(0, response.getEligibleFailedExecutions());
        assertEquals(0, response.getQueuedCount());
        verify(workflowExecutionService, never()).triggerExecution(any(), any(), any(), any());
    }

    @Test
    void retryFailedExecutions_queuesNewExecutionsWithOriginalInputs() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition def = new WorkflowDefinition();
        def.setId("wf-1");
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of(def));
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED))).thenReturn(1L);

        WorkflowExecution failed = new WorkflowExecution();
        failed.setId("exec-failed");
        failed.setWorkflowDefinitionId("wf-1");
        failed.setExecutionType(ExecutionType.ASYNC);

        when(workflowExecutionRepository.findByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"),
                eq(WorkflowExecutionStatus.FAILED),
                any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(failed)));

        WorkflowExecution queued = new WorkflowExecution();
        queued.setId("exec-new");
        when(workflowExecutionService.triggerExecution(
                eq("wf-1"), any(), eq(ExecutionType.ASYNC), any()))
                .thenReturn(queued);

        IntegrationInsightsRetryResponse response =
                service.retryFailedExecutions("int-1", Optional.empty());

        assertEquals(1, response.getQueuedCount());
        assertEquals(0, response.getTriggerFailureCount());
        assertEquals("exec-new", response.getResults().get(0).getNewExecutionId());
    }

    @Test
    void retryBatchLogsOnlyOutcomeCountsWithoutIdentifiersOrExceptionText() {
        String integrationId = "private-integration\r\nforged-entry";
        String definitionId = "private-workflow\r\nforged-entry";
        when(integrationRepository.findByIdAndOrganizationId(integrationId, ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition def = new WorkflowDefinition();
        def.setId(definitionId);
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId(integrationId, ORG_ID)).thenReturn(List.of(def));
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq(definitionId), eq(WorkflowExecutionStatus.FAILED))).thenReturn(2L);
        WorkflowExecution sourceA = new WorkflowExecution();
        sourceA.setId("private-source-a\r\nforged-entry");
        sourceA.setWorkflowDefinitionId(definitionId);
        WorkflowExecution sourceB = new WorkflowExecution();
        sourceB.setId("private-source-b\r\nforged-entry");
        sourceB.setWorkflowDefinitionId(definitionId);
        when(workflowExecutionRepository.findByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq(definitionId), eq(WorkflowExecutionStatus.FAILED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(sourceA, sourceB)));
        WorkflowExecution queued = new WorkflowExecution();
        queued.setId("private-queued\r\nforged-entry");
        when(workflowExecutionService.triggerExecution(eq(definitionId), any(), eq(ExecutionType.ASYNC), any()))
                .thenReturn(queued).thenThrow(new IllegalStateException("private-error\r\nforged-entry"));

        Logger logger = (Logger) LoggerFactory.getLogger(IntegrationInsightsOperationsService.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        try {
            var response = service.retryFailedExecutions(integrationId, Optional.empty());
            assertEquals(1, response.getQueuedCount());
            assertEquals(1, response.getTriggerFailureCount());
            assertEquals(queued.getId(), response.getResults().get(0).getNewExecutionId());
            assertEquals(sourceB.getId(), response.getResults().get(1).getSourceExecutionId());
            assertEquals(List.of("Integration insights retry queued", "Integration insights retry failed",
                    "Integration insights retry completed: eligible=2, selected=2, queued=1, triggerFailures=1, batchLimitApplied=false"),
                    appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            assertTrue(appender.list.stream().allMatch(event -> event.getThrowableProxy() == null));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    @Test
    void retryFailedExecutions_preservesPinnedWorkflowVersion() {
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(new IntegrationEntity()));
        WorkflowDefinition def = new WorkflowDefinition();
        def.setId("wf-1");
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of(def));
        when(workflowExecutionRepository.countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED))).thenReturn(1L);

        WorkflowExecution failed = new WorkflowExecution();
        failed.setId("exec-failed-v1");
        failed.setWorkflowDefinitionId("wf-1");
        failed.setWorkflowVersion(1);
        failed.setExecutionType(ExecutionType.ASYNC);

        when(workflowExecutionRepository.findByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
                eq("wf-1"), eq(WorkflowExecutionStatus.FAILED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(failed)));

        WorkflowExecution queued = new WorkflowExecution();
        queued.setId("exec-retry-v1");
        queued.setWorkflowVersion(1);
        when(workflowExecutionService.triggerExecution(
                eq("wf-1"), any(), eq(ExecutionType.ASYNC), any(), eq(1)))
                .thenReturn(queued);

        IntegrationInsightsRetryResponse response =
                service.retryFailedExecutions("int-1", Optional.empty());

        assertEquals(1, response.getQueuedCount());
        assertEquals("exec-retry-v1", response.getResults().get(0).getNewExecutionId());
        verify(workflowExecutionService).triggerExecution(
                eq("wf-1"), any(), eq(ExecutionType.ASYNC), any(), eq(1));
    }
}
