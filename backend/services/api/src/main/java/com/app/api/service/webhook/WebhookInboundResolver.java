package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WebhookInboundException;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Resolves the callback token from a public URL to an active registration and workflow definition.
 *
 * <p>The token is the only addressing key on the public path. A workflow id is accepted only when
 * {@code workflow.api.webhook.allow-legacy-workflow-id-urls} is enabled, for a registration that has
 * no token yet, and never for open (NONE) or challenge-only webhooks. Unsigned execution is unavailable regardless of stored preference.
 * Every miss returns the same generic 404.
 */
@Component
@RequiredArgsConstructor
public class WebhookInboundResolver {

    private static final String NOT_FOUND_MESSAGE = "Webhook not found";

    private final TriggerRegistrationRepository registrationRepository;
    private final WorkflowDefinitionRepository definitionRepository;
    private final WorkflowVersionRepository versionRepository;
    private final WorkflowVersionSnapshotMapper snapshotMapper;
    private final WebhookCallbackTokens callbackTokens;
    private final WorkflowApiProperties apiProperties;

    public ResolvedWebhookInbound resolve(String presentedToken) {
        return resolveInternal(presentedToken, true);
    }

    /** GET is bearer-only: never even look up a legacy workflow identifier. */
    public ResolvedWebhookInbound resolveChallenge(String presentedToken) {
        return resolveInternal(presentedToken, false);
    }

    private ResolvedWebhookInbound resolveInternal(String presentedToken, boolean allowLegacy) {
        if (presentedToken == null || presentedToken.isBlank()) {
            throw notFound();
        }

        String presentedHash = callbackTokens.hash(presentedToken);
        Optional<TriggerRegistration> byToken = registrationRepository.findByCallbackTokenHash(presentedHash);
        TriggerRegistration registration = byToken.orElseGet(() -> {
            if (!allowLegacy) {
                throw notFound();
            }
            return resolveLegacy(presentedToken);
        });

        if (!allowLegacy && !presentedHash.equals(registration.getCallbackTokenHash())) {
            throw notFound();
        }
        if (registration.getStatus() == TriggerRegistrationStatus.ERROR) {
            throw new WebhookInboundException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Webhook registration is in error state");
        }
        if (registration.getStatus() != TriggerRegistrationStatus.ACTIVE) {
            throw notFound();
        }

        WorkflowDefinition rawDefinition = definitionRepository
                .findById(registration.getWorkflowDefinitionId())
                .orElseThrow(this::notFound);
        WorkflowDefinition definition = resolvePublishedOrLegacyDefinition(rawDefinition);

        TriggerConfig trigger = definition.getTrigger();
        if (trigger == null || trigger.getType() != TriggerType.WEBHOOK) {
            throw notFound();
        }
        if (trigger.getType() != registration.getTriggerType()) {
            throw notFound();
        }
        if (!isTriggerActive(trigger)) {
            throw notFound();
        }

        WebhookInboundConfig inbound = resolveInboundConfig(trigger);
        WebhookInboundConfig effective = inbound != null ? inbound : WebhookInboundConfig.builder().build();
        // Historical acceptance/organization flag is not current audited
        // admission, quota or replay authority. Reject before reading a body
        // or writing verification-failure lifecycle state.
        if (effective.effectiveVerificationMode() == WebhookVerificationMode.NONE) {
            throw notFound();
        }
        // Challenge GET has no header-signature check. Its only capability is
        // the randomly issued callback URL; a legacy workflow identifier is
        // not a bearer credential, even when legacy signed callbacks are enabled.
        if (effective.effectiveVerificationMode() == WebhookVerificationMode.CHALLENGE
                && (byToken.isEmpty() || !presentedHash.equals(registration.getCallbackTokenHash()))) {
            throw notFound();
        }

        return ResolvedWebhookInbound.builder()
                .registration(registration)
                .definition(definition)
                .triggerType(trigger.getType())
                .inbound(effective)
                .build();
    }

    /** Legacy lookup by workflow id. Only for unmigrated registrations, and only when enabled. */
    private TriggerRegistration resolveLegacy(String presentedId) {
        if (!apiProperties.getWebhook().isAllowLegacyWorkflowIdUrls()) {
            throw notFound();
        }
        return registrationRepository.findByWorkflowDefinitionId(presentedId)
                .filter(registration -> registration.getCallbackTokenHash() == null)
                .orElseThrow(this::notFound);
    }

    private WorkflowDefinition resolvePublishedOrLegacyDefinition(WorkflowDefinition raw) {
        if (raw.getStatus() == WorkflowStatus.DRAFT) {
            throw notFound();
        }
        if (raw.getStatus() == WorkflowStatus.PUBLISHED) {
            if (raw.getPublishedVersion() == null) {
                throw notFound();
            }
            return versionRepository
                    .findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                            raw.getOrganizationId(), raw.getId(), raw.getPublishedVersion())
                    .filter(snapshot -> WorkflowVersionSnapshotMapper.matchesPublishedPin(
                            snapshot, raw.getOrganizationId(), raw.getId(), raw.getPublishedVersion()))
                    .map(snapshotMapper::toReadOnlyDefinition)
                    .orElseThrow(this::notFound);
        }
        return raw;
    }

    private WebhookInboundException notFound() {
        return new WebhookInboundException(HttpStatus.NOT_FOUND, NOT_FOUND_MESSAGE);
    }

    private boolean isTriggerActive(TriggerConfig trigger) {
        WebhookConfig webhook = trigger.getWebhook();
        return webhook == null || webhook.isActive();
    }

    private WebhookInboundConfig resolveInboundConfig(TriggerConfig trigger) {
        return trigger.getWebhook() != null ? trigger.getWebhook().getInbound() : null;
    }

    @Getter
    @Builder
    public static class ResolvedWebhookInbound {
        private final TriggerRegistration registration;
        private final WorkflowDefinition definition;
        private final TriggerType triggerType;
        private final WebhookInboundConfig inbound;
    }
}
