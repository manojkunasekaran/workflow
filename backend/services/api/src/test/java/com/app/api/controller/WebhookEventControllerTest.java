package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import com.app.api.exception.WebhookInboundException;
import com.app.api.service.webhook.WebhookEventVerifier;
import com.app.api.service.webhook.WebhookInboundExecutionService;
import com.app.api.service.webhook.WebhookInboundResolver;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookInboundConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@WebMvcTest(WebhookEventController.class)
@ContextConfiguration(classes = {WebhookEventController.class, GlobalExceptionHandler.class})
@AutoConfigureMockMvc(addFilters = false)
class WebhookEventControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private WebhookInboundResolver inboundResolver;

    @MockBean
    private WebhookEventVerifier eventVerifier;

    @MockBean
    private WebhookInboundExecutionService inboundExecutionService;

    @Test
    void postWithValidToken_verifiesAndProcessesEvent() throws Exception {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolvedWebhook("wf-1");
        when(inboundResolver.resolve("tok-1")).thenReturn(resolved);

        mockMvc.perform(post("/webhook-events/tok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());

        verify(eventVerifier).verifyPost(any(), any(), eq(resolved));
        verify(inboundExecutionService).processInbound(eq(resolved), any());
    }

    @Test
    void postWithInvalidSignature_recordsFailureAndReturnsForbidden() throws Exception {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolvedWebhook("wf-1");
        when(inboundResolver.resolve("tok-1")).thenReturn(resolved);
        doThrow(new WebhookInboundException(HttpStatus.FORBIDDEN, "Webhook verification failed"))
                .when(eventVerifier).verifyPost(any(), any(), any());

        mockMvc.perform(post("/webhook-events/tok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        verify(inboundExecutionService).recordVerificationFailure(
                eq(resolved.getRegistration()), eq(HttpStatus.FORBIDDEN));
        verify(inboundExecutionService, never()).processInbound(any(), any());
    }

    @Test
    void postOverBodyLimit_recordsFailureAndReturns413() throws Exception {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolvedWebhook("wf-1");
        when(inboundResolver.resolve("tok-1")).thenReturn(resolved);
        when(eventVerifier.readBody(any()))
                .thenThrow(new WebhookInboundException(HttpStatus.PAYLOAD_TOO_LARGE, "Webhook payload too large"));

        mockMvc.perform(post("/webhook-events/tok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isPayloadTooLarge());

        verify(inboundExecutionService).recordVerificationFailure(
                eq(resolved.getRegistration()), eq(HttpStatus.PAYLOAD_TOO_LARGE));
        verify(inboundExecutionService, never()).processInbound(any(), any());
    }

    @Test
    void unknownToken_returnsNotFoundWithoutProcessing() throws Exception {
        when(inboundResolver.resolve("unknown"))
                .thenThrow(new WebhookInboundException(HttpStatus.NOT_FOUND, "Webhook not found"));

        mockMvc.perform(post("/webhook-events/unknown")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());

        verify(inboundExecutionService, never()).recordVerificationFailure(any(), any());
        verify(inboundExecutionService, never()).processInbound(any(), any());
    }

    @Test
    void unsignedResolverDenialNeverReadsBodyOrChangesRegistration() throws Exception {
        when(inboundResolver.resolve("synthetic-unsigned-token"))
                .thenThrow(new WebhookInboundException(HttpStatus.NOT_FOUND, "Webhook not found"));
        mockMvc.perform(post("/webhook-events/synthetic-unsigned-token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"private\":\"synthetic-secret\"}"))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.message").value("Webhook not found"));
        org.mockito.Mockito.verifyNoInteractions(eventVerifier, inboundExecutionService);
    }

    @Test
    void getChallengeUsesToken() throws Exception {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolvedWebhook("wf-1");
        when(inboundResolver.resolveChallenge("tok-1")).thenReturn(resolved);
        when(eventVerifier.handleChallengeGet(any(), eq(resolved.getInbound())))
                .thenReturn(org.springframework.http.ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body("echo"));

        mockMvc.perform(get("/webhook-events/tok-1")).andExpect(status().isOk());
    }

    @Test
    void actualChallengeRemainsPlainUtf8EvenWhenBrowserRequestsHtml() throws Exception {
        var resolved = resolvedWebhook("wf-1");
        resolved.getInbound().setVerificationMode(WebhookVerificationMode.CHALLENGE);
        resolved.getInbound().setChallengeQueryParam("challenge");
        var real = new WebhookEventVerifier(mock(EncryptionService.class),
                new WorkflowApiProperties());
        when(inboundResolver.resolveChallenge("tok-1")).thenReturn(resolved);
        when(eventVerifier.handleChallengeGet(any(), eq(resolved.getInbound())))
                .thenAnswer(call -> real.handleChallengeGet(call.getArgument(0), call.getArgument(1)));
        String echo = "<script>alert(1)</script> ©";
        mockMvc.perform(get("/webhook-events/tok-1").param("challenge", echo).accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(content().contentType(new MediaType("text", "plain", StandardCharsets.UTF_8)))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(echo.getBytes(StandardCharsets.UTF_8)));
        verify(inboundExecutionService, never()).processInbound(any(), any());
    }

    @Test
    void actualJsonChallengeIsEscapedAndTypedEvenWhenBrowserRequestsHtml() throws Exception {
        var resolved = resolvedWebhook("wf-1");
        resolved.getInbound().setVerificationMode(WebhookVerificationMode.CHALLENGE);
        resolved.getInbound().setChallengeQueryParam("challenge");
        resolved.getInbound().setChallengeResponseField("echo");
        var real = new WebhookEventVerifier(mock(EncryptionService.class),
                new WorkflowApiProperties());
        when(inboundResolver.resolveChallenge("tok-1")).thenReturn(resolved);
        when(eventVerifier.handleChallengeGet(any(), eq(resolved.getInbound())))
                .thenAnswer(call -> real.handleChallengeGet(call.getArgument(0), call.getArgument(1)));
        String echo = "<script>alert(1)</script>\"\\\n";
        mockMvc.perform(get("/webhook-events/tok-1").param("challenge", echo).accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(jsonPath("$.echo").value(echo));
        verify(inboundExecutionService, never()).processInbound(any(), any());
    }

    @Test
    void controllerRejectsUnexpectedHtmlVerifierResponseInsteadOfReflectingIt() throws Exception {
        var resolved = resolvedWebhook("wf-1");
        when(inboundResolver.resolveChallenge("tok-1")).thenReturn(resolved);
        when(eventVerifier.handleChallengeGet(any(), eq(resolved.getInbound())))
                .thenReturn(org.springframework.http.ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                        .body("<script>private</script>"));
        mockMvc.perform(get("/webhook-events/tok-1").accept(MediaType.TEXT_HTML))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentType(new MediaType("text", "plain", StandardCharsets.UTF_8)))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string("Webhook challenge unavailable."));
    }

    @Test
    void controllerDoesNotForwardUnexpectedRedirectOrServiceHeaders() throws Exception {
        var resolved = resolvedWebhook("wf-1");
        when(inboundResolver.resolveChallenge("tok-1")).thenReturn(resolved);
        when(eventVerifier.handleChallengeGet(any(), eq(resolved.getInbound())))
                .thenReturn(org.springframework.http.ResponseEntity.status(HttpStatus.FOUND)
                        .header("Location", "https://example.invalid/redirect")
                        .contentType(MediaType.TEXT_PLAIN).body("private"));
        mockMvc.perform(get("/webhook-events/tok-1").accept(MediaType.TEXT_HTML))
                .andExpect(status().isInternalServerError())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(header().string("Content-Security-Policy",
                        "default-src 'none'; sandbox; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string("Webhook challenge unavailable."));
        verify(inboundExecutionService, never()).processInbound(any(), any());
    }

    private WebhookInboundResolver.ResolvedWebhookInbound resolvedWebhook(String workflowId) {
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId(workflowId)
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId(workflowId);
        return WebhookInboundResolver.ResolvedWebhookInbound.builder()
                .registration(registration)
                .definition(definition)
                .triggerType(TriggerType.WEBHOOK)
                .inbound(WebhookInboundConfig.builder().build())
                .build();
    }
}
