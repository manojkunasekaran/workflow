package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.webhook.WebhookCallbackTokens;
import com.app.api.service.webhook.WebhookEventVerifier;
import com.app.api.service.webhook.WebhookInboundExecutionService;
import com.app.api.service.webhook.WebhookInboundResolver;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WebhookUnsignedIngressMvcTest {
    @Test
    void realResolverRejectsPublishedUnsignedBeforeDispatchYetVerifiedHeaderStillPasses() throws Exception {
        var registrations = mock(TriggerRegistrationRepository.class);
        var definitions = mock(WorkflowDefinitionRepository.class);
        var versions = mock(WorkflowVersionRepository.class);
        var encryption = mock(EncryptionService.class);
        var execution = mock(WebhookInboundExecutionService.class);
        var properties = new WorkflowApiProperties();
        var tokens = new WebhookCallbackTokens(encryption, properties);
        var resolver = new WebhookInboundResolver(registrations, definitions, versions,
                new WorkflowVersionSnapshotMapper(), tokens, properties);
        var verifier = new WebhookEventVerifier(encryption, properties);
        var mvc = MockMvcBuilders.standaloneSetup(new WebhookEventController(resolver, verifier, execution))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String token = "synthetic-known-token";
        TriggerRegistration registration = TriggerRegistration.builder().id("reg").workflowDefinitionId("wf")
                .status(TriggerRegistrationStatus.ACTIVE).triggerType(TriggerType.WEBHOOK).build();
        WorkflowDefinition draft = WorkflowDefinition.builder().id("wf").organizationId("org")
                .status(WorkflowStatus.PUBLISHED).publishedVersion(3).build();
        when(registrations.findByCallbackTokenHash(tokens.hash(token))).thenReturn(Optional.of(registration));
        when(definitions.findById("wf")).thenReturn(Optional.of(draft));
        var unsigned = WebhookInboundConfig.builder().verificationMode(WebhookVerificationMode.NONE)
                .openAcceptedBy("historical-admin").openAcceptedAt(Instant.now()).build();
        when(versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org", "wf", 3))
                .thenReturn(Optional.of(snapshot(unsigned)));
        mvc.perform(post("/webhook-events/" + token).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.message").value("Webhook not found"));
        verifyNoInteractions(execution, encryption);

        var verified = WebhookInboundConfig.builder().verificationMode(WebhookVerificationMode.HEADER_SECRET)
                .headerName("X-Secret").secret("synthetic-secret").build();
        when(versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org", "wf", 3))
                .thenReturn(Optional.of(snapshot(verified)));
        mvc.perform(post("/webhook-events/" + token).header("X-Secret", "synthetic-secret")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        verify(execution).processInbound(any(), any());
        verify(execution, never()).recordVerificationFailure(any(), any());
    }

    private static WorkflowVersion snapshot(WebhookInboundConfig inbound) {
        return WorkflowVersion.builder().organizationId("org").workflowDefinitionId("wf").version(3)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED).trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK).webhook(WebhookConfig.builder().active(true).inbound(inbound).build()).build())
                .build();
    }
}
