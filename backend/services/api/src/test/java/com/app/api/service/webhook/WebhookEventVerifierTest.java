package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WebhookInboundException;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookEventVerifierTest {

    private static final String SECRET = "test-secret";
    private static final String ORG_ID = "org-1";
    private static final byte[] BODY = "{\"id\":\"evt-1\"}".getBytes(StandardCharsets.UTF_8);

    @Mock
    private EncryptionService encryptionService;

    private WorkflowApiProperties properties;
    private WebhookEventVerifier verifier;

    @BeforeEach
    void setUp() {
        properties = new WorkflowApiProperties();
        verifier = new WebhookEventVerifier(encryptionService, properties);
    }

    @Test
    void headerSecret_acceptsMatchingHeader() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Webhook-Secret", SECRET);
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HEADER_SECRET)
                .headerName("X-Webhook-Secret").secret(SECRET).build();

        verifier.verifyPost(request, BODY, resolved(inbound));
    }

    @Test
    void headerSecret_rejectsMismatchWithGenericMessage() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Webhook-Secret", "wrong");
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HEADER_SECRET)
                .headerName("X-Webhook-Secret").secret(SECRET).build();

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.verifyPost(request, BODY, resolved(inbound)));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals(WebhookEventVerifier.VERIFICATION_FAILED, ex.getMessage());
    }

    @Test
    void hmac_acceptsValidSignatureWithoutTimestampHeader() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Signature", "sha256=" + hmac(SECRET, BODY));
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                .headerName("X-Signature").secret(SECRET).build();

        verifier.verifyPost(request, BODY, resolved(inbound));
    }

    @Test
    void hmac_rejectsInvalidSignature() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Signature", "sha256=" + hmac("other", BODY));
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                .headerName("X-Signature").secret(SECRET).build();

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.verifyPost(request, BODY, resolved(inbound)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void hmac_withTimestamp_acceptsFreshSignedTimestamp() {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Timestamp", timestamp);
        request.addHeader("X-Signature", hmac(SECRET, (timestamp + ".").getBytes(StandardCharsets.UTF_8), BODY));
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                .headerName("X-Signature").timestampHeaderName("X-Timestamp").secret(SECRET).build();

        verifier.verifyPost(request, BODY, resolved(inbound));
    }

    @Test
    void hmac_withTimestamp_rejectsTimestampOutsideReplayWindow() {
        String stale = String.valueOf(Instant.now().getEpochSecond() - 301);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Timestamp", stale);
        request.addHeader("X-Signature", hmac(SECRET, (stale + ".").getBytes(StandardCharsets.UTF_8), BODY));
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                .headerName("X-Signature").timestampHeaderName("X-Timestamp").secret(SECRET).build();

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.verifyPost(request, BODY, resolved(inbound)));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals(WebhookEventVerifier.VERIFICATION_FAILED, ex.getMessage());
    }

    @Test
    void hmac_withTimestamp_rejectsSignatureOverBodyOnly() {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Timestamp", timestamp);
        request.addHeader("X-Signature", "sha256=" + hmac(SECRET, BODY));
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                .headerName("X-Signature").timestampHeaderName("X-Timestamp").secret(SECRET).build();

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.verifyPost(request, BODY, resolved(inbound)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void hmac_withTimestamp_rejectsOversizedTimestampHeader() {
        String paddedTimestamp = "0".repeat(33) + Instant.now().getEpochSecond();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Timestamp", paddedTimestamp);
        request.addHeader("X-Signature", hmac(SECRET, (paddedTimestamp + ".").getBytes(StandardCharsets.UTF_8), BODY));
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                .headerName("X-Signature").timestampHeaderName("X-Timestamp").secret(SECRET).build();

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.verifyPost(request, BODY, resolved(inbound)));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals(WebhookEventVerifier.VERIFICATION_FAILED, ex.getMessage());
    }

    @Test
    void noneDeniedEvenWithHistoricalAcceptanceAndWithoutReadingSecret() {
        for (WebhookInboundConfig inbound : new WebhookInboundConfig[]{
                inbound(WebhookVerificationMode.NONE).openAcceptedBy("historical").openAcceptedAt(Instant.now()).build(),
                inbound(WebhookVerificationMode.NONE).build()}) {
            WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                    () -> verifier.verifyPost(new MockHttpServletRequest(), BODY, resolved(inbound)));
            assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
            assertEquals(WebhookEventVerifier.VERIFICATION_FAILED, ex.getMessage());
        }
        verifyNoInteractions(encryptionService);
    }

    @Test
    void extremeSignedTimestampsCannotBypassReplayArithmetic() {
        for (String timestamp : new String[]{Long.toString(Long.MIN_VALUE), Long.toString(Long.MAX_VALUE),
                Long.toString(Instant.now().getEpochSecond() ^ Long.MIN_VALUE)}) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Timestamp", timestamp);
            request.addHeader("X-Signature", hmac(SECRET, (timestamp + ".").getBytes(StandardCharsets.UTF_8), BODY));
            WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256)
                    .headerName("X-Signature").timestampHeaderName("X-Timestamp").secret(SECRET).build();
            WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                    () -> verifier.verifyPost(request, BODY, resolved(inbound)));
            assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        }
    }

    @Test
    void challenge_isNotAcceptedOnPost() {
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.CHALLENGE).build();

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.verifyPost(new MockHttpServletRequest(), BODY, resolved(inbound)));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void readBody_returnsBodyWithinLimit() {
        properties.getWebhook().setMaxBodyBytes(16);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(BODY);

        assertArrayEquals(BODY, verifier.readBody(request));
    }

    @Test
    void readBody_rejectsBodyOverLimitWith413() {
        properties.getWebhook().setMaxBodyBytes(4);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(BODY);

        WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                () -> verifier.readBody(request));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, ex.getStatus());
    }

    @Test
    void defaultsMatchConfigurationKeys() {
        assertEquals(1_048_576L, properties.getWebhook().getMaxBodyBytes());
        assertEquals(300L, properties.getWebhook().getReplayToleranceSeconds());
        assertEquals(false, properties.getWebhook().isAllowLegacyWorkflowIdUrls());
    }

    private WebhookInboundConfig.WebhookInboundConfigBuilder inbound(WebhookVerificationMode mode) {
        return WebhookInboundConfig.builder().verificationMode(mode);
    }

    private WebhookInboundResolver.ResolvedWebhookInbound resolved(WebhookInboundConfig inbound) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId("wf-1");
        definition.setOrganizationId(ORG_ID);
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("wf-1")
                .build();
        return WebhookInboundResolver.ResolvedWebhookInbound.builder()
                .registration(registration)
                .definition(definition)
                .inbound(inbound)
                .build();
    }

    private static String hmac(String secret, byte[] body) {
        return hmac(secret, new byte[0], body);
    }

    private static String hmac(String secret, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(prefix);
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
