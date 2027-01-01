package com.app.api.service.webhook;

import com.app.api.service.WorkflowExecutionService;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.api.exception.WebhookInboundException;
import org.springframework.http.HttpStatus;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.junit.jupiter.api.Assertions.assertEquals;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.TriggerWebhookLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookInboundExecutionServiceTest {

    @Mock
    private WorkflowExecutionService executionService;
    @Mock
    private WebhookEventDedupService dedupService;
    @Mock
    private WebhookPayloadMapper payloadMapper;
    @Mock
    private TriggerRegistrationRepository registrationRepository;
    @Mock
    private TriggerWebhookLogRepository webhookLogRepository;
    @Mock
    private WebhookUrlBuilder webhookUrlBuilder;

    private WebhookInboundExecutionService inboundExecutionService;

    @BeforeEach
    void setUp() {
        inboundExecutionService = new WebhookInboundExecutionService(
                executionService,
                dedupService,
                payloadMapper,
                registrationRepository,
                webhookLogRepository,
                webhookUrlBuilder);
    }

    @Test
    void processInbound_triggersLatestDefinition() {
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-latest")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        WorkflowDefinition definition = WorkflowDefinition.builder()
                .id("def-latest")
                .organizationId("org-1")
                .publishedVersion(2)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder().active(true).build())
                        .build())
                .build();
        WebhookInboundConfig inbound = WebhookInboundConfig.builder().ignoreDuplicates(false).build();
        WebhookInboundResolver.ResolvedWebhookInbound resolved = WebhookInboundResolver.ResolvedWebhookInbound.builder()
                .registration(registration)
                .definition(definition)
                .triggerType(TriggerType.WEBHOOK)
                .inbound(inbound)
                .build();

        byte[] body = "{\"message\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> parsed = Map.of("message", "hello");

        when(payloadMapper.parseBody(body)).thenReturn(parsed);
        when(dedupService.extractEventId(parsed, inbound)).thenReturn(Optional.empty());
        when(payloadMapper.mapPayload(parsed, null)).thenReturn(Map.of());

        inboundExecutionService.processInbound(resolved, body);

        verify(executionService).triggerExecutionForOrganization(
                eq("def-latest"), eq("org-1"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.WEBHOOK), eq(2));
        verify(webhookLogRepository).save(any());
        verify(registrationRepository).recordActiveWebhookInbound(eq("reg-1"), eq("def-latest"),
                org.mockito.ArgumentMatchers.isNull(), any(java.time.Instant.class));
        verify(registrationRepository, never()).save(any());
    }

    @Test
    void processInbound_skipsExecutionForDuplicate() {
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-latest")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        WorkflowDefinition definition = WorkflowDefinition.builder()
                .id("def-latest")
                .organizationId("org-1")
                .build();
        WebhookInboundConfig inbound = WebhookInboundConfig.builder()
                .ignoreDuplicates(true)
                .eventIdPath("$.id")
                .build();
        WebhookInboundResolver.ResolvedWebhookInbound resolved = WebhookInboundResolver.ResolvedWebhookInbound.builder()
                .registration(registration)
                .definition(definition)
                .triggerType(TriggerType.WEBHOOK)
                .inbound(inbound)
                .build();

        byte[] body = "{\"id\":\"evt-dup\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> parsed = Map.of("id", "evt-dup");

        when(payloadMapper.parseBody(body)).thenReturn(parsed);
        when(dedupService.extractEventId(parsed, inbound)).thenReturn(Optional.of("evt-dup"));
        when(dedupService.isDuplicate(registration, "evt-dup")).thenReturn(true);

        inboundExecutionService.processInbound(resolved, body);

        verify(executionService, never()).triggerExecutionForOrganization(any(), any(), any(), any(), any(), any());
        verify(webhookLogRepository).save(any());
    }

    @Test
    void unsignedAndChallengeCannotProcessPayloadOrDispatchEvenIfCalledDirectly() {
        for (WebhookVerificationMode mode : new WebhookVerificationMode[]{WebhookVerificationMode.NONE, WebhookVerificationMode.CHALLENGE}) {
            var resolved = WebhookInboundResolver.ResolvedWebhookInbound.builder()
                    .registration(TriggerRegistration.builder().id("reg").build())
                    .definition(WorkflowDefinition.builder().id("wf").organizationId("org").build())
                    .triggerType(TriggerType.WEBHOOK)
                    .inbound(WebhookInboundConfig.builder().verificationMode(mode).build()).build();
            WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                    () -> inboundExecutionService.processInbound(resolved, new byte[0]));
            assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        }
        verifyNoInteractions(executionService, payloadMapper, dedupService, registrationRepository, webhookLogRepository);
    }

    @Test
    void invalidPublicRequestRecordsFixedDiagnosticWithoutDisablingRegistration() {
        TriggerRegistration registration = TriggerRegistration.builder().id("reg").workflowDefinitionId("wf")
                .status(TriggerRegistrationStatus.ACTIVE).consecutiveFailures(4).build();
        inboundExecutionService.recordVerificationFailure(registration, HttpStatus.FORBIDDEN);
        assertEquals(TriggerRegistrationStatus.ACTIVE, registration.getStatus());
        assertEquals(4, registration.getConsecutiveFailures());
        verify(registrationRepository).recordActiveWebhookVerificationFailure(eq("reg"), eq("wf"),
                org.mockito.ArgumentMatchers.isNull(), any(java.time.Instant.class),
                eq("Webhook verification failed"), eq(Long.MAX_VALUE));
        verify(registrationRepository, never()).save(any());
        verifyNoInteractions(webhookLogRepository, executionService);
    }

    @Test
    void getWebhookLogs_rejectsUnsupportedSortField() {
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        when(registrationRepository.findByWorkflowDefinitionId("def-1"))
                .thenReturn(Optional.of(registration));

        assertThrows(ValidationException.class, () -> inboundExecutionService.getWebhookLogs(
                "def-1", PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "$where"))));
    }
}
