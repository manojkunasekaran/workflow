package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.webhook.WebhookEventVerifier;
import com.app.api.service.webhook.WebhookInboundExecutionService;
import com.app.api.service.webhook.WebhookInboundResolver;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WebhookChallengeContentTypeTest {

    private final WebhookInboundResolver resolver = mock(WebhookInboundResolver.class);
    private final WebhookInboundExecutionService execution = mock(WebhookInboundExecutionService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        WebhookEventVerifier verifier = new WebhookEventVerifier(mock(EncryptionService.class), new WorkflowApiProperties());
        mvc = MockMvcBuilders.standaloneSetup(new WebhookEventController(resolver, verifier, execution))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void reflectedMarkupIsAlwaysPlainTextEvenWithHtmlAccept() throws Exception {
        String challenge = "<svg onload=alert(1)> challenge";
        when(resolver.resolveChallenge("token")).thenReturn(resolved(null));
        mvc.perform(get("/webhook-events/token").param("challenge", challenge)
                        .accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Content-Security-Policy",
                        "default-src 'none'; sandbox; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(content().string(challenge));
        verifyNoInteractions(execution);
    }

    @Test
    void jsonChallengePreservesKeyAndValueWithControlCharactersAndHtmlAccept() throws Exception {
        String field = "result\"\n";
        String challenge = "<script>alert(1)</script>\"\\\n\t";
        when(resolver.resolveChallenge("token")).thenReturn(resolved(field));
        String body = mvc.perform(get("/webhook-events/token").param("challenge", challenge)
                        .accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Content-Security-Policy",
                        "default-src 'none'; sandbox; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andReturn().getResponse().getContentAsString();
        assertEquals(challenge, new ObjectMapper().readTree(body).get(field).asText());
        verifyNoInteractions(execution);
    }

    @Test
    void duplicateChallengeParametersNeverReflectEitherValue() throws Exception {
        when(resolver.resolveChallenge("token")).thenReturn(resolved(null));
        mvc.perform(get("/webhook-events/token").param("challenge", "<script>private</script>", "second")
                        .accept(MediaType.TEXT_HTML))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(jsonPath("$.message").value("Webhook request rejected"));
        verifyNoInteractions(execution);
    }

    @Test
    void exactUtf8LimitAcceptedButOneExtraByteRejected() throws Exception {
        String boundary = "é".repeat(2048);
        when(resolver.resolveChallenge("token")).thenReturn(resolved(null));
        mvc.perform(get("/webhook-events/token").param("challenge", boundary))
                .andExpect(status().isOk())
                .andExpect(content().bytes(boundary.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        mvc.perform(get("/webhook-events/token").param("challenge", boundary + "a"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Webhook request rejected"));
        verifyNoInteractions(execution);
    }

    @Test
    void oversizedConfiguredJsonFieldFailsClosedWithoutReflection() throws Exception {
        when(resolver.resolveChallenge("token")).thenReturn(resolved("é".repeat(128) + "a"));
        mvc.perform(get("/webhook-events/token").param("challenge", "normal-provider-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Webhook request rejected"));
        verifyNoInteractions(execution);
    }

    @Test
    void actualGetResolverDeniesLegacyWorkflowIdentifierBeforeReadingDefinition() throws Exception {
        var registrations = mock(com.app.persistence.repository.TriggerRegistrationRepository.class);
        var definitions = mock(com.app.persistence.repository.WorkflowDefinitionRepository.class);
        var versions = mock(com.app.persistence.repository.WorkflowVersionRepository.class);
        var properties = new WorkflowApiProperties();
        properties.getWebhook().setAllowLegacyWorkflowIdUrls(true);
        var encryption = mock(EncryptionService.class);
        var tokens = new com.app.api.service.webhook.WebhookCallbackTokens(encryption, properties);
        var actualResolver = new WebhookInboundResolver(registrations, definitions, versions,
                new com.app.persistence.service.WorkflowVersionSnapshotMapper(), tokens, properties);
        var actualMvc = MockMvcBuilders.standaloneSetup(new WebhookEventController(actualResolver,
                        new WebhookEventVerifier(encryption, properties), execution))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(registrations.findByCallbackTokenHash(tokens.hash("wf-legacy"))).thenReturn(java.util.Optional.empty());
        actualMvc.perform(get("/webhook-events/wf-legacy").param("challenge", "private-challenge"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Webhook not found"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"));
        verify(registrations, never()).findByWorkflowDefinitionId(anyString());
        verifyNoInteractions(definitions, versions, encryption, execution);
    }

    private WebhookInboundResolver.ResolvedWebhookInbound resolved(String responseField) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId("wf-1");
        return WebhookInboundResolver.ResolvedWebhookInbound.builder()
                .registration(TriggerRegistration.builder().id("reg-1").build())
                .definition(definition)
                .triggerType(TriggerType.WEBHOOK)
                .inbound(WebhookInboundConfig.builder()
                        .verificationMode(WebhookVerificationMode.CHALLENGE)
                        .challengeQueryParam("challenge")
                        .challengeResponseField(responseField).build())
                .build();
    }
}
