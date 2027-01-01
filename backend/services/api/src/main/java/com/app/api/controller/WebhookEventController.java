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

    private static final MediaType PLAIN_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);
    // This endpoint emits protocol data, never an active document. A restrictive
    // policy remains useful against content-type rewriting or browser embedding.
    private static final String CHALLENGE_CSP =
            "default-src 'none'; sandbox; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";

    private final WebhookInboundResolver inboundResolver;
    private final WebhookEventVerifier eventVerifier;
    private final WebhookInboundExecutionService inboundExecutionService;

    @GetMapping("/{callbackToken}")
    public ResponseEntity<String> handleGet(@PathVariable String callbackToken, HttpServletRequest request) {
        WebhookInboundResolver.ResolvedWebhookInbound resolved = inboundResolver.resolveChallenge(callbackToken);
        ResponseEntity<String> challenge = eventVerifier.handleChallengeGet(request, resolved.getInbound());
        // Bind the HTTP representation at the boundary; never forward arbitrary
        // service status/headers or accept negotiation. Successful handshakes
        // only use 200 and the two inert media types below.
        if (challenge != null && challenge.getStatusCode().value() == HttpStatus.OK.value()
                && challenge.getBody() != null) {
            MediaType type = challenge.getHeaders().getContentType();
            if (type != null && "text".equals(type.getType()) && "plain".equals(type.getSubtype())) {
                return challengeResponse(HttpStatus.OK, PLAIN_UTF8).body(challenge.getBody());
            }
            if (type != null && "application".equals(type.getType()) && "json".equals(type.getSubtype())) {
                return challengeResponse(HttpStatus.OK, MediaType.APPLICATION_JSON).body(challenge.getBody());
            }
        }
        return challengeResponse(HttpStatus.INTERNAL_SERVER_ERROR, PLAIN_UTF8)
                .body("Webhook challenge unavailable.");
    }

    private ResponseEntity.BodyBuilder challengeResponse(HttpStatus status, MediaType type) {
        return ResponseEntity.status(status)
                .contentType(type)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", CHALLENGE_CSP)
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .header("X-Frame-Options", "DENY")
                .header("Referrer-Policy", "no-referrer");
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
