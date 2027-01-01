package com.app.api.controller;

import com.app.api.exception.WebhookInboundException;
import com.app.api.service.webhook.WebhookEventVerifier;
import com.app.api.service.webhook.WebhookInboundExecutionService;
import com.app.api.service.webhook.WebhookInboundResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * Public inbound webhook entry point for passive receive and managed subscribe triggers.
 *
 * <p>The path segment is the unguessable callback token. Every request goes through the same
 * resolver and verifier, and every verification failure is recorded on the registration.
 */
@Slf4j
@RestController
@RequestMapping("/webhook-events")
@RequiredArgsConstructor
public class WebhookEventController {

    private final WebhookInboundResolver inboundResolver;
    private final WebhookEventVerifier eventVerifier;
    private final WebhookInboundExecutionService inboundExecutionService;

    @GetMapping("/{callbackToken}")
    public ResponseEntity<String> handleGet(@PathVariable String callbackToken, HttpServletRequest request) {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = inboundResolver.resolve(callbackToken);
        ResponseEntity<String> challenge = eventVerifier.handleChallengeGet(request, resolved.getInbound());
        MediaType type = challenge.getHeaders().getContentType();
        // Bind the final HTTP response at the controller boundary, independently from
        // service headers and the caller's Accept header. Only the two handshake
        // representations are supported; never forward an arbitrary media type.
        if (type != null && "text".equals(type.getType()) && "plain".equals(type.getSubtype())) {
            return ResponseEntity.status(challenge.getStatusCode())
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(challenge.getBody());
        }
        if (type != null && "application".equals(type.getType()) && "json".equals(type.getSubtype())) {
            return ResponseEntity.status(challenge.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(challenge.getBody());
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body("Webhook challenge unavailable.");
    }

    @PostMapping("/{callbackToken}")
    public ResponseEntity<Void> handlePost(@PathVariable String callbackToken, HttpServletRequest request) {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = inboundResolver.resolve(callbackToken);

        byte[] rawBody;
        try {
            rawBody = eventVerifier.readBody(request);
            eventVerifier.verifyPost(request, rawBody, resolved);
        } catch (WebhookInboundException ex) {
            inboundExecutionService.recordVerificationFailure(resolved.getRegistration(), ex.getStatus());
            throw ex;
        }

        inboundExecutionService.processInbound(resolved, rawBody);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).build();
    }
}
