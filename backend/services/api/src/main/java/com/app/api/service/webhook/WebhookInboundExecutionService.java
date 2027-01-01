package com.app.api.service.webhook;

import com.app.api.dto.WebhookStateResponse;
import com.app.api.exception.WebhookInboundException;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.constant.TriggerWebhookEventType;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.TriggerWebhookLog;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.common.model.variable.VariableValue;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.TriggerWebhookLogRepository;
import com.app.api.service.WorkflowExecutionService;
import com.app.api.util.PaginationUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Orchestrates inbound webhook verification outcomes, dedup, execution, and audit logging.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookInboundExecutionService {

    private static final Set<String> ALLOWED_WEBHOOK_LOG_SORT_FIELDS = Set.of(
            "timestamp", "durationMs", "success", "triggeredExecution", "eventType", "_id");

    private final WorkflowExecutionService executionService;
    private final WebhookEventDedupService dedupService;
    private final WebhookPayloadMapper payloadMapper;
    private final TriggerRegistrationRepository registrationRepository;
    private final TriggerWebhookLogRepository webhookLogRepository;
    private final WebhookUrlBuilder webhookUrlBuilder;

    public InboundProcessResult processInbound(
            WebhookInboundResolver.ResolvedWebhookInbound resolved,
            byte[] rawBody) {
        // Unsigned delivery and challenge-only handshakes cannot execute even
        // if a caller bypasses the public resolver/verifier.
        if (resolved.getInbound() == null
                || (resolved.getInbound().effectiveVerificationMode() != WebhookVerificationMode.HMAC_SHA256
                    && resolved.getInbound().effectiveVerificationMode() != WebhookVerificationMode.HEADER_SECRET)) {
            throw new WebhookInboundException(HttpStatus.FORBIDDEN, WebhookEventVerifier.VERIFICATION_FAILED);
        }
        // Verification failure audit remains independent; no verified event is consumed on denial.
        executionService.requireLegacyRootIngressAvailable();
        long start = System.currentTimeMillis();
        TriggerRegistration registration = resolved.getRegistration();
        WorkflowDefinition definition = resolved.getDefinition();

        Object parsedBody = payloadMapper.parseBody(rawBody);
        Optional<String> eventId = dedupService.extractEventId(parsedBody, resolved.getInbound());

        if (eventId.isPresent() && dedupService.isDuplicate(registration, eventId.get())) {
            log.info("Duplicate webhook event ignored");
            writeInboundLog(registration, definition.getId(), start, true, false, "Duplicate event ignored");
            recordInboundSuccess(registration);
            return InboundProcessResult.duplicate();
        }

        Map<String, VariableValue> inputs = payloadMapper.mapPayload(parsedBody, resolved.getInbound().getPayloadPath());

        executionService.triggerExecutionForOrganization(
                definition.getId(),
                definition.getOrganizationId(),
                inputs,
                ExecutionType.ASYNC,
                resolved.getTriggerType(),
                definition.getPublishedVersion());

        if (eventId.isPresent()) {
            dedupService.recordEvent(registration, eventId.get());
        }

        writeInboundLog(registration, definition.getId(), start, true, true, null);
        recordInboundSuccess(registration);
        return InboundProcessResult.triggered();
    }

    public void recordVerificationFailure(TriggerRegistration registration, HttpStatus status) {
        // Unauthenticated traffic must not disable a legitimate verified
        // registration or grow an unbounded diagnostic collection. Fixed
        // aggregate only, scoped to the same currently ACTIVE callback.
        String reason = status == HttpStatus.PAYLOAD_TOO_LARGE ? WebhookEventVerifier.PAYLOAD_TOO_LARGE
                : status == HttpStatus.BAD_REQUEST ? "Webhook request rejected"
                : WebhookEventVerifier.VERIFICATION_FAILED;
        registrationRepository.recordActiveWebhookVerificationFailure(registration.getId(),
                registration.getWorkflowDefinitionId(), registration.getCallbackTokenHash(), Instant.now(),
                reason, Long.MAX_VALUE);
    }

    public WebhookStateResponse getWebhookState(String workflowDefinitionId) {
        TriggerRegistration registration = registrationRepository.findByWorkflowDefinitionId(workflowDefinitionId)
                .orElseThrow(() -> new ResourceNotFoundException("TriggerRegistration", workflowDefinitionId));

        if (registration.getTriggerType() != TriggerType.WEBHOOK) {
            throw new WebhookInboundException(
                    HttpStatus.BAD_REQUEST, "Workflow does not have a passive WEBHOOK trigger configured");
        }

        return WebhookStateResponse.builder()
                .registrationId(registration.getId())
                .webhookUrl(webhookUrlBuilder.buildCallbackUrl(registration).orElse(null))
                .status(registration.getStatus().name())
                .lastInboundAt(registration.getLastInboundAt())
                .consecutiveFailures(registration.getConsecutiveFailures())
                .verificationFailureCount(registration.getVerificationFailureCount() != null
                        && registration.getVerificationFailureCount() >= 0 ? registration.getVerificationFailureCount() : null)
                .lastVerificationFailureAt(registration.getLastVerificationFailureAt())
                .lastVerificationFailureReason(closedFailureReason(registration.getLastVerificationFailureReason()))
                .build();
    }

    public Page<TriggerWebhookLog> getWebhookLogs(String workflowDefinitionId, Pageable pageable) {
        TriggerRegistration registration = registrationRepository.findByWorkflowDefinitionId(workflowDefinitionId)
                .orElseThrow(() -> new ResourceNotFoundException("TriggerRegistration", workflowDefinitionId));

        if (registration.getTriggerType() != TriggerType.WEBHOOK) {
            throw new WebhookInboundException(
                    HttpStatus.BAD_REQUEST, "Workflow does not have a passive WEBHOOK trigger configured");
        }

        Pageable clamped = PaginationUtils.clamp(
                pageable, ALLOWED_WEBHOOK_LOG_SORT_FIELDS, Sort.by(Sort.Direction.DESC, "timestamp"));
        return webhookLogRepository.findByWorkflowDefinitionIdAndEventTypeOrderByTimestampDesc(
                workflowDefinitionId, TriggerWebhookEventType.INBOUND, clamped);
    }

    private static String closedFailureReason(String stored) {
        if (stored == null) return null;
        if (WebhookEventVerifier.PAYLOAD_TOO_LARGE.equals(stored) || "Webhook request rejected".equals(stored))
            return stored;
        return WebhookEventVerifier.VERIFICATION_FAILED;
    }

    private void recordInboundSuccess(TriggerRegistration registration) {
        // Telemetry never restores registration status, tokens or signing secrets.
        // If rotated/deactivated between resolution and completion, the CAS
        // matches no record. Accepted dispatch cannot be undone by this update.
        registrationRepository.recordActiveWebhookInbound(registration.getId(),
                registration.getWorkflowDefinitionId(), registration.getCallbackTokenHash(), Instant.now());
    }

    private void writeInboundLog(
            TriggerRegistration registration,
            String workflowDefinitionId,
            long startMs,
            boolean success,
            boolean triggeredExecution,
            String error) {
        TriggerWebhookLog logEntry = TriggerWebhookLog.builder()
                .id(UUID.randomUUID().toString())
                .registrationId(registration.getId())
                .workflowDefinitionId(workflowDefinitionId)
                .eventType(TriggerWebhookEventType.INBOUND)
                .timestamp(Instant.now())
                .durationMs(System.currentTimeMillis() - startMs)
                .success(success)
                .error(error)
                .triggeredExecution(triggeredExecution)
                .build();
        webhookLogRepository.save(logEntry);
    }

    @Getter
    public static class InboundProcessResult {
        private final boolean duplicate;
        private final boolean triggered;

        private InboundProcessResult(boolean duplicate, boolean triggered) {
            this.duplicate = duplicate;
            this.triggered = triggered;
        }

        public static InboundProcessResult duplicate() {
            return new InboundProcessResult(true, false);
        }

        public static InboundProcessResult triggered() {
            return new InboundProcessResult(false, true);
        }
    }
}
