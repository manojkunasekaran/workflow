package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WebhookInboundException;
import com.app.api.service.settings.OrgWebhookSettingsService;
import com.app.common.entity.TriggerRegistration;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;

/**
 * Verifies inbound webhook requests for every entry point, using the configured mode.
 *
 * <p>All failures raise a {@link WebhookInboundException} with a generic message. The controller
 * records each one through the same verification-failure path.
 *
 * <p>HMAC: the signature is {@code HMAC-SHA256(secret, body)} in hex. With a timestamp header
 * configured, it is {@code HMAC-SHA256(secret, timestamp + "." + body)} and the timestamp must be
 * within {@code workflow.api.webhook.replay-tolerance-seconds} of the server clock.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookEventVerifier {

    static final String VERIFICATION_FAILED = "Webhook verification failed";
    static final String PAYLOAD_TOO_LARGE = "Webhook payload too large";

    private static final String HMAC_PREFIX = "sha256=";
    private static final int MAX_TIMESTAMP_LENGTH = 32;

    private final EncryptionService encryptionService;
    private final OrgWebhookSettingsService orgWebhookSettingsService;
    private final WorkflowApiProperties apiProperties;

    /**
     * Reads the raw request body, refusing bodies larger than {@code workflow.api.webhook.max-body-bytes}.
     * The read is bounded, so an oversized body is never buffered in full.
     */
    public byte[] readBody(HttpServletRequest request) {
        long maxBytes = apiProperties.getWebhook().getMaxBodyBytes();
        if (request.getContentLengthLong() > maxBytes) {
            throw new WebhookInboundException(HttpStatus.PAYLOAD_TOO_LARGE, PAYLOAD_TOO_LARGE);
        }
        int limit = (int) Math.min(maxBytes, Integer.MAX_VALUE - 8L) + 1;
        try (InputStream in = request.getInputStream()) {
            byte[] body = in.readNBytes(limit);
            if (body.length > maxBytes) {
                throw new WebhookInboundException(HttpStatus.PAYLOAD_TOO_LARGE, PAYLOAD_TOO_LARGE);
            }
            return body;
        } catch (IOException ex) {
            throw new WebhookInboundException(HttpStatus.BAD_REQUEST, "Webhook body could not be read");
        }
    }

    public void verifyPost(
            HttpServletRequest request,
            byte[] rawBody,
            WebhookInboundResolver.ResolvedWebhookInbound resolved) {
        TriggerRegistration registration = resolved.getRegistration();
        WebhookInboundConfig inbound = resolved.getInbound();
        WebhookVerificationMode mode = inbound.effectiveVerificationMode();
        byte[] body = rawBody != null ? rawBody : new byte[0];

        if (mode == WebhookVerificationMode.NONE) {
            verifyOpenDelivery(resolved);
            return;
        }
        if (mode == WebhookVerificationMode.CHALLENGE) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }

        String secret = resolveSecret(registration, inbound);
        if (secret == null || secret.isBlank()) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }

        String headerName = inbound.getHeaderName();
        if (headerName == null || headerName.isBlank()) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }

        String headerValue = request.getHeader(headerName);
        if (headerValue == null || headerValue.isBlank()) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }

        if (mode == WebhookVerificationMode.HEADER_SECRET) {
            if (!constantTimeEquals(headerValue, secret)) {
                throw verificationFailed(HttpStatus.UNAUTHORIZED);
            }
            return;
        }

        if (mode == WebhookVerificationMode.HMAC_SHA256) {
            byte[] signedPayload = buildSignedPayload(request, body, inbound);
            String expected = computeHmacSha256Hex(signedPayload, secret);
            if (!matchesHmacHeader(headerValue, expected)) {
                throw verificationFailed(HttpStatus.FORBIDDEN);
            }
        }
    }

    public ResponseEntity<String> handleChallengeGet(HttpServletRequest request, WebhookInboundConfig inbound) {
        if (inbound.effectiveVerificationMode() != WebhookVerificationMode.CHALLENGE) {
            throw new WebhookInboundException(HttpStatus.METHOD_NOT_ALLOWED, "GET is not supported for this webhook");
        }

        String queryParam = inbound.getChallengeQueryParam();
        if (queryParam == null || queryParam.isBlank()) {
            throw new WebhookInboundException(HttpStatus.BAD_REQUEST, "Challenge query parameter is not configured");
        }

        String challengeValue = request.getParameter(queryParam);
        if (challengeValue == null || challengeValue.isBlank()) {
            throw new WebhookInboundException(HttpStatus.BAD_REQUEST, "Challenge query parameter is missing");
        }

        String responseField = inbound.getChallengeResponseField();
        if (responseField == null || responseField.isBlank()) {
            // A challenge is untrusted reflected text, never browser-interpretable HTML.
            return ResponseEntity.ok()
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(challengeValue);
        }

        String json = "{\""
                + escapeJson(responseField)
                + "\":\""
                + escapeJson(challengeValue)
                + "\"}";
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(json);
    }

    /**
     * Open delivery is accepted only when the organization allows it AND the workflow records who
     * accepted it. Otherwise it fails closed, so turning the org setting off stops open webhooks at once.
     */
    private void verifyOpenDelivery(WebhookInboundResolver.ResolvedWebhookInbound resolved) {
        WebhookInboundConfig inbound = resolved.getInbound();
        if (inbound.getOpenAcceptedAt() == null || inbound.getOpenAcceptedBy() == null) {
            throw verificationFailed(HttpStatus.FORBIDDEN);
        }
        String organizationId = resolved.getDefinition().getOrganizationId();
        if (!orgWebhookSettingsService.isOpenWebhooksAllowed(organizationId)) {
            throw verificationFailed(HttpStatus.FORBIDDEN);
        }
        log.warn(
                "Accepting unverified webhook event (open delivery): workflowId={}",
                resolved.getRegistration().getWorkflowDefinitionId());
    }

    private byte[] buildSignedPayload(HttpServletRequest request, byte[] body, WebhookInboundConfig inbound) {
        String timestampHeader = inbound.getTimestampHeaderName();
        if (timestampHeader == null || timestampHeader.isBlank()) {
            return body;
        }

        String timestamp = request.getHeader(timestampHeader);
        if (timestamp == null || timestamp.isBlank()) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }
        String trimmed = timestamp.trim();
        if (trimmed.length() > MAX_TIMESTAMP_LENGTH) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }
        long epochSeconds;
        try {
            epochSeconds = Long.parseLong(trimmed);
        } catch (NumberFormatException ex) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }
        long skewSeconds = Math.abs(Instant.now().getEpochSecond() - epochSeconds);
        if (skewSeconds > apiProperties.getWebhook().getReplayToleranceSeconds()) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }

        byte[] timestampBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(timestampBytes);
        out.write('.');
        out.writeBytes(body);
        return out.toByteArray();
    }

    private WebhookInboundException verificationFailed(HttpStatus status) {
        return new WebhookInboundException(status, VERIFICATION_FAILED);
    }

    private String resolveSecret(TriggerRegistration registration, WebhookInboundConfig inbound) {
        if (inbound.getSecret() != null && !inbound.getSecret().isBlank()) {
            return inbound.getSecret();
        }
        if (registration.getSigningSecret() == null || registration.getSigningSecret().isBlank()) {
            return null;
        }
        return encryptionService.decrypt(registration.getSigningSecret());
    }

    private boolean matchesHmacHeader(String headerValue, String expectedHex) {
        String normalizedHeader = headerValue.trim();
        if (normalizedHeader.toLowerCase(Locale.ROOT).startsWith(HMAC_PREFIX)) {
            normalizedHeader = normalizedHeader.substring(HMAC_PREFIX.length());
        }
        return constantTimeEquals(normalizedHeader.toLowerCase(Locale.ROOT), expectedHex.toLowerCase(Locale.ROOT));
    }

    private String computeHmacSha256Hex(byte[] payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(payload);
            StringBuilder hex = new StringBuilder(2 * hash.length);
            for (byte value : hash) {
                String part = Integer.toHexString(0xff & value);
                if (part.length() == 1) {
                    hex.append('0');
                }
                hex.append(part);
            }
            return hex.toString();
        } catch (Exception e) {
            throw verificationFailed(HttpStatus.UNAUTHORIZED);
        }
    }

    private boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }

    private String escapeJson(String value) {
        // Correctly escape all JSON control characters (not only quotes/backslashes).
        return new String(JsonStringEncoder.getInstance().quoteAsString(value));
    }
}
