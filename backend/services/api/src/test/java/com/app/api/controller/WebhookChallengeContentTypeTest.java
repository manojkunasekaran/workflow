package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.settings.OrgWebhookSettingsService;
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
        WebhookEventVerifier verifier = new WebhookEventVerifier(mock(EncryptionService.class),
                mock(OrgWebhookSettingsService.class), new WorkflowApiProperties());
        mvc = MockMvcBuilders.standaloneSetup(new WebhookEventController(resolver, verifier, execution))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void reflectedMarkupIsAlwaysPlainTextEvenWithHtmlAccept() throws Exception {
        String challenge = "<svg onload=alert(1)> challenge";
        when(resolver.resolve("token")).thenReturn(resolved(null));
        mvc.perform(get("/webhook-events/token").param("challenge", challenge)
                        .accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(challenge));
        verifyNoInteractions(execution);
    }

    @Test
    void jsonChallengePreservesKeyAndValueWithControlCharactersAndHtmlAccept() throws Exception {
        String field = "result\"\n";
        String challenge = "<script>alert(1)</script>\"\\\n\t";
        when(resolver.resolve("token")).thenReturn(resolved(field));
        String body = mvc.perform(get("/webhook-events/token").param("challenge", challenge)
                        .accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertEquals(challenge, new ObjectMapper().readTree(body).get(field).asText());
        verifyNoInteractions(execution);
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
