package com.app.api.service.webhook;

import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;

/**
 * Ensures webhook trigger registrations exist for each workflow.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookRegistrationService {

    private static final EnumSet<TriggerType> WEBHOOK_TYPES = EnumSet.of(TriggerType.WEBHOOK);
    private static final ObjectMapper FINGERPRINT_MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final TriggerRegistrationRepository registrationRepository;
    private final WorkflowDefinitionRepository definitionRepository;
    private final WorkflowVersionRepository versionRepository;
    private final WorkflowVersionSnapshotMapper snapshotMapper;
    private final EncryptionService encryptionService;
    private final WebhookCallbackTokens callbackTokens;
    private final WebhookSubscribeLifecycle subscribeLifecycle;
    private final SecureRandom secureRandom = new SecureRandom();

    public void sync(WorkflowDefinition definition) {
        TriggerConfig trigger = definition.getTrigger();
        if (trigger == null || trigger.getType() == null || !WEBHOOK_TYPES.contains(trigger.getType())) {
            deactivate(definition.getId());
            return;
        }

        boolean active = isActive(trigger);
        TriggerRegistration registration = upsertRegistration(definition, trigger.getType(), active);

        if (trigger.getType() == TriggerType.WEBHOOK && active && isSubscribeMode(trigger)) {
            subscribeLifecycle.onSync(definition, registration);
        } else if (hasSubscriptionState(registration)) {
            subscribeLifecycle.onDeactivate(registration);
            if (hasSubscriptionState(registration)) {
                registration.setExternalSubscriptionId(null);
                registration.setConfigFingerprint(null);
                registrationRepository.save(registration);
            }
        }
    }

    public void deactivate(String workflowDefinitionId) {
        registrationRepository.findByWorkflowDefinitionId(workflowDefinitionId).ifPresent(reg -> {
            if (reg.getTriggerType() == TriggerType.WEBHOOK) {
                boolean hasSubState = hasSubscriptionState(reg);
                if (reg.getStatus() != TriggerRegistrationStatus.DISABLED || hasSubState) {
                    Optional<WorkflowDefinition> subscribeDef = resolveSubscribeDefinition(workflowDefinitionId, reg);
                    if (subscribeDef.isPresent() || hasSubState) {
                        subscribeLifecycle.onDeactivate(reg);
                    }
                }
                reg.setStatus(TriggerRegistrationStatus.DISABLED);
                reg.setExternalSubscriptionId(null);
                reg.setConfigFingerprint(null);
                registrationRepository.save(reg);
            }
        });
    }

    private Optional<WorkflowDefinition> resolveSubscribeDefinition(
            String workflowDefinitionId,
            TriggerRegistration registration) {
        Optional<WorkflowDefinition> draftOpt = definitionRepository.findById(workflowDefinitionId);
        if (draftOpt.isEmpty()) {
            return Optional.empty();
        }
        WorkflowDefinition draft = draftOpt.get();
        if (draft.getPublishedVersion() != null) {
            Optional<WorkflowDefinition> published = versionRepository
                    .findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                            draft.getOrganizationId(), workflowDefinitionId, draft.getPublishedVersion())
                    .map(snapshotMapper::toReadOnlyDefinition)
                    .filter(def -> isSubscribeMode(def.getTrigger()));
            if (published.isPresent()) {
                return published;
            }
        }
        if (isSubscribeMode(draft.getTrigger())) {
            return Optional.of(draft);
        }

        String expectedFingerprint = registration != null ? registration.getConfigFingerprint() : null;
        boolean hasExpectedFingerprint = hasNonBlank(expectedFingerprint);
        WorkflowDefinition firstSubscribeMatch = null;
        boolean pagedQueryUnsupported = false;

        for (int page = 0; ; page++) {
            Page<WorkflowVersion> versions = versionRepository
                    .findByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
                            draft.getOrganizationId(),
                            workflowDefinitionId,
                            WorkflowVersionSnapshotType.PUBLISHED,
                            PageRequest.of(page, 20));
            if (versions == null) {
                pagedQueryUnsupported = true;
                break;
            }
            for (WorkflowVersion version : versions.getContent()) {
                WorkflowDefinition candidate = snapshotMapper.toReadOnlyDefinition(version);
                if (!isSubscribeMode(candidate.getTrigger())) {
                    continue;
                }
                if (hasExpectedFingerprint) {
                    String candidateFingerprint = WebhookSubscribeService.computeFingerprint(
                            candidate.getTrigger().getWebhook(), FINGERPRINT_MAPPER);
                    if (expectedFingerprint.equals(candidateFingerprint)) {
                        return Optional.of(candidate);
                    }
                    if (firstSubscribeMatch == null) {
                        firstSubscribeMatch = candidate;
                    }
                } else {
                    return Optional.of(candidate);
                }
            }
            if (!versions.hasNext()) {
                break;
            }
        }

        if (firstSubscribeMatch != null) {
            return Optional.of(firstSubscribeMatch);
        }
        if (pagedQueryUnsupported) {
            Optional<WorkflowVersion> top = versionRepository
                    .findTopByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
                            draft.getOrganizationId(), workflowDefinitionId, WorkflowVersionSnapshotType.PUBLISHED);
            if (top != null) {
                return top.map(snapshotMapper::toReadOnlyDefinition)
                        .filter(def -> isSubscribeMode(def.getTrigger()));
            }
        }
        return Optional.empty();
    }

    private boolean hasSubscriptionState(TriggerRegistration registration) {
        return registration != null
                && (hasNonBlank(registration.getExternalSubscriptionId())
                        || hasNonBlank(registration.getConfigFingerprint()));
    }

    private boolean hasNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private TriggerRegistration upsertRegistration(
            WorkflowDefinition definition, TriggerType triggerType, boolean active) {
        Optional<TriggerRegistration> existing =
                registrationRepository.findByWorkflowDefinitionId(definition.getId());

        TriggerRegistration registration = existing.orElseGet(() -> TriggerRegistration.builder()
                .id(UUID.randomUUID().toString())
                .workflowDefinitionId(definition.getId())
                .triggerType(triggerType)
                .activatedAt(Instant.now())
                .build());

        registration.setWorkflowDefinitionId(definition.getId());
        registration.setTriggerType(triggerType);
        registration.setMcpToolName(null);
        registration.setStatus(active ? TriggerRegistrationStatus.ACTIVE : TriggerRegistrationStatus.PAUSED);

        if (registration.getActivatedAt() == null) {
            registration.setActivatedAt(Instant.now());
        }

        ensureSigningSecret(registration);
        callbackTokens.ensureToken(registration);

        return registrationRepository.save(registration);
    }

    private void ensureSigningSecret(TriggerRegistration registration) {
        if (registration.getSigningSecret() != null && !registration.getSigningSecret().isBlank()) {
            return;
        }
        registration.setSigningSecret(encryptionService.encrypt(generateSigningSecret()));
    }

    private String generateSigningSecret() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private boolean isActive(TriggerConfig trigger) {
        if (trigger == null || trigger.getType() != TriggerType.WEBHOOK) {
            return false;
        }
        WebhookConfig webhook = trigger.getWebhook();
        return webhook == null || webhook.isActive();
    }

    private boolean isSubscribeMode(TriggerConfig trigger) {
        return trigger != null
                && trigger.getType() == TriggerType.WEBHOOK
                && trigger.getWebhook() != null
                && trigger.getWebhook().isSubscribeMode();
    }
}
