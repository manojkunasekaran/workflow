package com.app.api.service.poll;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.dto.PollReprocessRequest;
import com.app.api.dto.PollReprocessResult;
import com.app.api.dto.PollTestResult;
import com.app.api.service.WorkflowExecutionService;
import com.app.common.constant.ExecutionType;
import com.app.common.entity.TriggerPollState;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ValidationException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.trigger.ChangeDetectionConfig;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollEpoch;
import com.app.common.model.trigger.PollEventSemantics;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.PollScheduleConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PollExecutionServiceTest {

    @Mock
    private WorkflowDefinitionRepository definitionRepository;
    @Mock
    private WorkflowVersionRepository versionRepository;
    @Mock
    private TriggerRegistrationService registrationService;
    @Mock
    private PollHttpExecutor httpExecutor;
    @Mock
    private WorkflowExecutionService executionService;
    @Mock
    private PollMetrics pollMetrics;

    private PollExecutionService pollExecutionService;

    @BeforeEach
    void setUp() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        pollExecutionService = new PollExecutionService(
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                registrationService,
                httpExecutor,
                new PollResponseParser(new com.fasterxml.jackson.databind.ObjectMapper()),
                new PollFilterEvaluator(),
                new ChangeDetectionEngine(
                        new NewItemsStrategy(),
                        new UpdatedItemsStrategy(),
                        new NewOrUpdatedStrategy(),
                        new ResponseChangedStrategy(new com.fasterxml.jackson.databind.ObjectMapper()),
                        new PollResponseParser(new com.fasterxml.jackson.databind.ObjectMapper())),
                executionService,
                properties,
                pollMetrics);
    }

    @Test
    void testPoll_returnsPreviewWithoutTriggeringExecution() {
        String workflowId = "wf-poll-1";
        WorkflowDefinition definition = buildDefinition(workflowId);
        definition.setStatus(WorkflowStatus.DRAFT);
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId(workflowId)
                .build();
        TriggerPollState state = TriggerPollState.builder()
                .seenKeys(new ArrayList<>())
                .baselineEstablished(true)
                .build();

        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(definition));
        when(registrationService.findByWorkflowDefinitionId(workflowId)).thenReturn(Optional.of(registration));
        when(registrationService.loadOrCreateState(registration, definition.getTrigger().getPoll())).thenReturn(state);
        when(httpExecutor.execute(any(PollHttpConfig.class), any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(50)
                .rawBody("[{\"id\":\"1\"},{\"id\":\"2\"}]")
                .body(List.of(Map.of("id", "1"), Map.of("id", "2")))
                .build());
        PollTestResult result = pollExecutionService.testPoll(workflowId);

        assertTrue(result.isSuccess());
        assertEquals(2, result.getItemsFetched());
        assertEquals(2, result.getItemsNew());
        verify(executionService, never()).triggerExecutionForOrganization(anyString(), any(), any(), any(), any(), any());
        verify(registrationService, never()).saveState(any());
        verify(registrationService, never()).writePollLog(any(), anyLong(), anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any());
        verify(pollMetrics, never()).recordPoll(anyLong(), anyInt(), anyBoolean());
    }

    @Test
    void executePoll_triggersPublishedSnapshotForOrganizationWithPinnedVersion() {
        String workflowId = "wf-poll-2";
        WorkflowDefinition draft = buildDefinition(workflowId);
        draft.setOrganizationId("org-poll");
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(2);

        WorkflowVersion v2 = WorkflowVersion.builder()
                .organizationId("org-poll")
                .workflowDefinitionId(workflowId)
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(draft.getTrigger())
                .build();

        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-2")
                .workflowDefinitionId(workflowId)
                .build();
        TriggerPollState state = TriggerPollState.builder()
                .seenKeys(new ArrayList<>())
                .baselineEstablished(true)
                .build();

        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(draft));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-poll", workflowId, 2))
                .thenReturn(Optional.of(v2));
        when(registrationService.findByWorkflowDefinitionId(workflowId)).thenReturn(Optional.of(registration));
        when(registrationService.loadOrCreateState(eq(registration), any())).thenReturn(state);
        when(httpExecutor.execute(any(PollHttpConfig.class), eq("org-poll"), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(30)
                .rawBody("[{\"id\":\"99\"}]")
                .body(List.of(Map.of("id", "99")))
                .build());
        when(registrationService.writePollLog(any(), anyLong(), anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any()))
                .thenReturn(null);

        pollExecutionService.executePoll(workflowId);

        verify(executionService).triggerExecutionForOrganization(
                eq(workflowId), eq("org-poll"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.POLL), eq(2));
        verify(registrationService).saveState(any());
        verify(registrationService).recordPollSuccess(registration);
        verify(registrationService).writePollLog(any(), anyLong(), anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any());
        verify(pollMetrics).recordPoll(anyLong(), anyInt(), eq(false));
    }

    @Test
    void executePoll_rejectsUnpublishedDraftWorkflow() {
        String workflowId = "wf-poll-draft";
        WorkflowDefinition draft = buildDefinition(workflowId);
        draft.setOrganizationId("org-poll");
        draft.setStatus(WorkflowStatus.DRAFT);

        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(draft));

        assertThrows(ValidationException.class, () -> pollExecutionService.executePoll(workflowId));
    }

    @Test
    void executePoll_writesLogForCheckRunWithZeroNewItems() {
        String workflowId = "wf-poll-3";
        WorkflowDefinition definition = buildDefinition(workflowId);
        definition.setOrganizationId("org-poll");
        definition.getTrigger().getPoll().setEpoch(PollEpoch.NOW);
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-3")
                .workflowDefinitionId(workflowId)
                .build();
        TriggerPollState state = TriggerPollState.builder()
                .seenKeys(new ArrayList<>(List.of(
                        TriggerPollState.SeenKey.builder().key("1").build())))
                .baselineEstablished(true)
                .build();

        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(definition));
        when(registrationService.findByWorkflowDefinitionId(workflowId)).thenReturn(Optional.of(registration));
        when(registrationService.loadOrCreateState(registration, definition.getTrigger().getPoll())).thenReturn(state);
        when(httpExecutor.execute(any(PollHttpConfig.class), any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(40)
                .rawBody("[{\"id\":\"1\"}]")
                .body(List.of(Map.of("id", "1")))
                .build());
        when(registrationService.writePollLog(any(), anyLong(), anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any()))
                .thenReturn(null);

        pollExecutionService.executePoll(workflowId);

        verify(executionService, never()).triggerExecutionForOrganization(anyString(), any(), any(), any(), any(), any());
        verify(registrationService).writePollLog(
                eq(registration), eq(40L), eq(1), eq(0), eq(1), eq(0), eq(false), eq(null));
    }

    @Test
    void reprocessItems_triggersMatchedKeysWithPinnedVersion() {
        String workflowId = "wf-poll-reprocess";
        WorkflowDefinition draft = buildDefinition(workflowId);
        draft.setOrganizationId("org-poll");
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(1);
        WorkflowVersion v1 = WorkflowVersion.builder()
                .organizationId("org-poll")
                .workflowDefinitionId(workflowId)
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(draft.getTrigger())
                .build();
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-reprocess")
                .workflowDefinitionId(workflowId)
                .build();

        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(draft));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-poll", workflowId, 1))
                .thenReturn(Optional.of(v1));
        when(registrationService.findByWorkflowDefinitionId(workflowId)).thenReturn(Optional.of(registration));
        when(httpExecutor.execute(any(PollHttpConfig.class), eq("org-poll"))).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(25)
                .rawBody("[{\"id\":\"1\"},{\"id\":\"2\"}]")
                .body(List.of(Map.of("id", "1"), Map.of("id", "2")))
                .build());
        when(registrationService.writePollLog(any(), anyLong(), anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any(), anyBoolean(), any()))
                .thenReturn(null);

        PollReprocessResult result = pollExecutionService.reprocessItems(
                workflowId, PollReprocessRequest.builder().itemKeys(List.of("1", "missing")).build());

        assertTrue(result.isSuccess());
        assertEquals(1, result.getItemsMatched());
        assertEquals(1, result.getUnmatchedKeys().size());
        verify(executionService).triggerExecutionForOrganization(
                eq(workflowId), eq("org-poll"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.POLL), eq(1));
    }

    @Test
    void failedTransportWritesOnlyClassifiedDiagnosticAndPreviewDoesNotPersist() {
        String workflowId = "wf-poll-failure";
        WorkflowDefinition definition = buildDefinition(workflowId);
        definition.setOrganizationId("org-poll");
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-failure").workflowDefinitionId(workflowId).build();
        TriggerPollState state = TriggerPollState.builder()
                .seenKeys(new ArrayList<>()).build();
        // Actual producer rejects malformed destination syntax before opening a connection.
        PollHttpExecutor actual = new PollHttpExecutor(
                org.mockito.Mockito.mock(com.app.api.service.auth.CredentialAuthResolver.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), new WorkflowSecurityProperties());
        PollHttpResult failed = actual.execute(PollHttpConfig.builder()
                .url("http://127.0.0.1:1/{synthetic-secret-query}").method("GET").build(), "org-poll");
        assertFalse(failed.isSuccess());
        assertEquals("Outbound destination is not allowed", failed.getError());

        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(definition));
        when(registrationService.findByWorkflowDefinitionId(workflowId)).thenReturn(Optional.of(registration));
        when(registrationService.loadOrCreateState(registration, definition.getTrigger().getPoll())).thenReturn(state);
        when(httpExecutor.execute(any(PollHttpConfig.class), eq("org-poll"), any())).thenReturn(failed);

        PollTestResult preview = pollExecutionService.testPoll(workflowId);
        assertFalse(preview.isSuccess());
        assertEquals("Outbound destination is not allowed", preview.getError());
        verify(registrationService, never()).recordPollFailure(any(), any());
        verify(registrationService, never()).writePollLog(any(), anyLong(), anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any());

        pollExecutionService.executePoll(workflowId);
        verify(registrationService).recordPollFailure(registration, "Outbound destination is not allowed");
        verify(registrationService).writePollLog(eq(registration), anyLong(), eq(0), eq(0),
                eq(0), eq(0), eq(false), eq("Outbound destination is not allowed"));
        verify(executionService, never()).triggerExecutionForOrganization(anyString(), any(), any(), any(), any(), any());
    }

    @Test
    void invalidPublishedPinIsRejectedBeforePollHttpOrReprocess() {
        String workflowId = "wf-poll";
        WorkflowDefinition draft = buildDefinition(workflowId);
        draft.setOrganizationId("org-poll");
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(2);
        WorkflowVersion backup = WorkflowVersion.builder()
                .organizationId("org-poll").workflowDefinitionId(workflowId).version(2)
                .snapshotType(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP)
                .trigger(draft.getTrigger()).build();
        WorkflowVersion foreign = WorkflowVersion.builder()
                .organizationId("org-other").workflowDefinitionId(workflowId).version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(draft.getTrigger()).build();
        when(definitionRepository.findById(workflowId)).thenReturn(Optional.of(draft));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-poll", workflowId, 2))
                .thenReturn(Optional.of(backup), Optional.of(foreign));

        assertThrows(ResourceNotFoundException.class, () -> pollExecutionService.executePoll(workflowId));
        assertThrows(ResourceNotFoundException.class, () -> pollExecutionService.reprocessItems(workflowId,
                PollReprocessRequest.builder().itemKeys(List.of("item")).build()));
        verify(executionService, times(2)).requireLegacyRootIngressAvailable();
        verifyNoMoreInteractions(executionService);
        verifyNoInteractions(httpExecutor, registrationService, pollMetrics);
    }

    private WorkflowDefinition buildDefinition(String id) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId(id);
        definition.setTrigger(TriggerConfig.builder()
                .type(TriggerType.POLL)
                .poll(PollConfig.builder()
                        .active(true)
                        .semantics(PollEventSemantics.NEW_ITEMS)
                        .epoch(PollEpoch.NOW)
                        .schedule(PollScheduleConfig.builder().intervalSeconds(300L).build())
                        .http(PollHttpConfig.builder()
                                .url("https://api.example.com/data")
                                .method("GET")
                                .build())
                        .detection(ChangeDetectionConfig.builder().build())
                        .build())
                .build());
        return definition;
    }
}
