package com.app.api.service;

import com.app.api.context.AuthContext;
import com.app.api.dto.WorkflowAuditLogResponse;
import com.app.api.dto.WorkflowDtoMapper;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.util.PaginationUtils;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowAuditLog;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.audit.WorkflowAuditChange;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.persistence.repository.UserAccountRepository;
import com.app.persistence.repository.WorkflowAuditLogRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import lombok.RequiredArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Centralized audit service recording all workflow lifecycle, draft, integration,
 * and deletion mutations to {@code WorkflowAuditLogs}.
 *
 * <p>All audit diffs redact sensitive credentials (inbound webhook secrets and sensitive
 * HTTP headers) so secrets are never persisted into audit summaries or change details.
 */
@Service
@RequiredArgsConstructor
public class WorkflowAuditService {

    private static final String REDACTED = "[REDACTED]";
    private static final int MAX_DETAIL_TEXT = 120;
    private static final Set<String> ALLOWED_AUDIT_SORT_FIELDS = Set.of(
            "timestamp", "action", "version", "publishedVersion", "workflowName", "_id");

    private final WorkflowAuditLogRepository auditLogRepository;
    private final WorkflowDefinitionRepository workflowDefinitionRepository;
    private final UserAccountRepository userAccountRepository;
    private final OrganizationAccess organizationAccess;

    public record ActorInfo(String userId, String email) {
    }

    public ActorInfo resolveCurrentActor() {
        ObjectId userId = AuthContext.currentUserIdOrNull();
        if (userId == null) {
            return new ActorInfo(null, null);
        }
        String userIdHex = userId.toHexString();
        String email = resolveActorEmail(userIdHex);
        return new ActorInfo(userIdHex, email);
    }

    public String resolveActorEmail(String actorUserId) {
        if (actorUserId == null || actorUserId.isBlank()) {
            return null;
        }
        try {
            ObjectId objectId = new ObjectId(actorUserId);
            return userAccountRepository.findById(objectId)
                    .map(UserAccount::getEmail)
                    .orElse(null);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public WorkflowAuditLog recordCreated(WorkflowDefinition created) {
        List<WorkflowAuditChange> changes = new ArrayList<>();
        changes.add(WorkflowAuditChange.builder()
                .field("name")
                .changeType("ADDED")
                .detail("Created workflow '" + truncate(created.getName()) + "'")
                .build());
        if (created.getTasks() != null) {
            changes.add(WorkflowAuditChange.builder()
                    .field("tasks")
                    .changeType("ADDED")
                    .detail("Initialized " + created.getTasks().size() + " task(s)")
                    .build());
        }
        if (created.getTrigger() != null && created.getTrigger().getType() != null) {
            changes.add(WorkflowAuditChange.builder()
                    .field("trigger")
                    .changeType("ADDED")
                    .detail("Trigger type: " + created.getTrigger().getType())
                    .build());
        }

        return saveLog(
                created.getOrganizationId(),
                created.getId(),
                created.getName(),
                WorkflowAuditAction.CREATED,
                created.getDraftVersion(),
                created.getPublishedVersion(),
                null,
                "Created workflow draft '" + truncate(created.getName()) + "'",
                changes);
    }

    public WorkflowAuditLog recordDraftUpdated(WorkflowDefinition before, WorkflowDefinition after) {
        List<WorkflowAuditChange> changes = computeChanges(before, after);
        String summary = changes.isEmpty()
                ? "Saved draft v" + after.getDraftVersion() + " (no structural changes)"
                : "Updated draft v" + after.getDraftVersion() + " (" + changes.size() + " field(s) changed)";

        return saveLog(
                after.getOrganizationId(),
                after.getId(),
                after.getName(),
                WorkflowAuditAction.DRAFT_UPDATED,
                after.getDraftVersion(),
                after.getPublishedVersion(),
                null,
                summary,
                changes);
    }

    public WorkflowAuditLog recordPublished(
            WorkflowDefinition publishedDef,
            WorkflowVersion version,
            String changeNote) {
        List<WorkflowAuditChange> changes = new ArrayList<>();
        changes.add(WorkflowAuditChange.builder()
                .field("publishedVersion")
                .changeType("MODIFIED")
                .detail("Published version v" + version.getVersion())
                .build());
        if (changeNote != null && !changeNote.isBlank()) {
            changes.add(WorkflowAuditChange.builder()
                    .field("changeNote")
                    .changeType("ADDED")
                    .detail(truncate(changeNote.trim()))
                    .build());
        }

        String summary = "Published version v" + version.getVersion();
        if (changeNote != null && !changeNote.isBlank()) {
            summary += ": " + truncate(changeNote.trim());
        }

        return saveLog(
                publishedDef.getOrganizationId(),
                publishedDef.getId(),
                publishedDef.getName(),
                WorkflowAuditAction.PUBLISHED,
                version.getVersion(),
                version.getVersion(),
                version.getRestoredFromVersion(),
                summary,
                changes);
    }

    public WorkflowAuditLog recordUnpublished(
            WorkflowDefinition updatedDef,
            Integer previousPublishedVersion,
            String note) {
        List<WorkflowAuditChange> changes = new ArrayList<>();
        changes.add(WorkflowAuditChange.builder()
                .field("status")
                .changeType("MODIFIED")
                .detail("Status changed from PUBLISHED"
                        + (previousPublishedVersion != null ? " (v" + previousPublishedVersion + ")" : "")
                        + " to DRAFT")
                .build());
        if (note != null && !note.isBlank()) {
            changes.add(WorkflowAuditChange.builder()
                    .field("note")
                    .changeType("ADDED")
                    .detail(truncate(note.trim()))
                    .build());
        }

        String summary = "Unpublished workflow"
                + (previousPublishedVersion != null ? " (was v" + previousPublishedVersion + ")" : "");
        if (note != null && !note.isBlank()) {
            summary += ": " + truncate(note.trim());
        }

        return saveLog(
                updatedDef.getOrganizationId(),
                updatedDef.getId(),
                updatedDef.getName(),
                WorkflowAuditAction.UNPUBLISHED,
                updatedDef.getDraftVersion(),
                null,
                null,
                summary,
                changes);
    }

    public WorkflowAuditLog recordVersionRestored(
            WorkflowDefinition before,
            WorkflowDefinition after,
            int restoredFromVersion,
            boolean published,
            String changeNote) {
        List<WorkflowAuditChange> changes = computeChanges(before, after);
        if (changeNote != null && !changeNote.isBlank()) {
            changes.add(WorkflowAuditChange.builder()
                    .field("changeNote")
                    .changeType("ADDED")
                    .detail(truncate(changeNote.trim()))
                    .build());
        }

        String summary = published
                ? "Restored from v" + restoredFromVersion + " and published as v" + after.getPublishedVersion()
                : "Restored v" + restoredFromVersion + " into draft v" + after.getDraftVersion();

        return saveLog(
                after.getOrganizationId(),
                after.getId(),
                after.getName(),
                WorkflowAuditAction.VERSION_RESTORED,
                after.getDraftVersion(),
                after.getPublishedVersion(),
                restoredFromVersion,
                summary,
                changes);
    }

    public WorkflowAuditLog recordIntegrationAssigned(WorkflowDefinition before, WorkflowDefinition after) {
        List<WorkflowAuditChange> changes = computeChanges(before, after);
        String summary = "Assigned workflow to integration '" + after.getIntegrationId() + "'";
        return saveLog(
                after.getOrganizationId(),
                after.getId(),
                after.getName(),
                WorkflowAuditAction.INTEGRATION_ASSIGNED,
                after.getDraftVersion(),
                after.getPublishedVersion(),
                null,
                summary,
                changes);
    }

    public WorkflowAuditLog recordIntegrationRemoved(
            WorkflowDefinition before,
            WorkflowDefinition after,
            String previousIntegrationId) {
        List<WorkflowAuditChange> changes = computeChanges(before, after);
        String summary = "Removed workflow from integration '" + previousIntegrationId + "'";
        return saveLog(
                after.getOrganizationId(),
                after.getId(),
                after.getName(),
                WorkflowAuditAction.INTEGRATION_REMOVED,
                after.getDraftVersion(),
                after.getPublishedVersion(),
                null,
                summary,
                changes);
    }

    public WorkflowAuditLog recordDeleted(WorkflowDefinition existing) {
        List<WorkflowAuditChange> changes = List.of(
                WorkflowAuditChange.builder()
                        .field("workflow")
                        .changeType("REMOVED")
                        .detail("Deleted workflow '" + truncate(existing.getName()) + "'")
                        .build()
        );
        return saveLog(
                existing.getOrganizationId(),
                existing.getId(),
                existing.getName(),
                WorkflowAuditAction.DELETED,
                existing.getDraftVersion(),
                existing.getPublishedVersion(),
                null,
                "Deleted workflow '" + truncate(existing.getName()) + "'",
                changes);
    }

    public Page<WorkflowAuditLogResponse> getWorkflowAudits(
            String workflowId,
            WorkflowAuditAction action,
            Pageable pageable) {
        String orgId = organizationAccess.requireOrganizationId();

        workflowDefinitionRepository.findById(workflowId).ifPresentOrElse(
                def -> organizationAccess.assertSameOrganization(def.getOrganizationId()),
                () -> {
                    if (!auditLogRepository.existsByOrganizationIdAndWorkflowDefinitionId(orgId, workflowId)) {
                        throw new ResourceNotFoundException("WorkflowDefinition", workflowId);
                    }
                });

        Pageable clamped = PaginationUtils.clamp(
                pageable, ALLOWED_AUDIT_SORT_FIELDS, Sort.by(Sort.Direction.DESC, "timestamp"));
        Page<WorkflowAuditLog> logs = action != null
                ? auditLogRepository.findByOrganizationIdAndWorkflowDefinitionIdAndActionOrderByTimestampDesc(
                        orgId, workflowId, action, clamped)
                : auditLogRepository.findByOrganizationIdAndWorkflowDefinitionIdOrderByTimestampDesc(
                        orgId, workflowId, clamped);
        return logs.map(WorkflowDtoMapper::toAuditResponse);
    }

    public Page<WorkflowAuditLogResponse> getOrganizationAudits(
            String workflowDefinitionId,
            WorkflowAuditAction action,
            String actor,
            Instant from,
            Instant to,
            Pageable pageable) {
        String orgId = organizationAccess.requireOrganizationId();
        Pageable clamped = PaginationUtils.clamp(
                pageable, ALLOWED_AUDIT_SORT_FIELDS, Sort.by(Sort.Direction.DESC, "timestamp"));
        return auditLogRepository
                .searchByOrganizationId(orgId, workflowDefinitionId, action, actor, from, to, clamped)
                .map(WorkflowDtoMapper::toAuditResponse);
    }

    List<WorkflowAuditChange> computeChanges(WorkflowDefinition before, WorkflowDefinition after) {
        List<WorkflowAuditChange> changes = new ArrayList<>();
        if (before == null || after == null) {
            return changes;
        }

        if (!Objects.equals(before.getName(), after.getName())) {
            changes.add(WorkflowAuditChange.builder()
                    .field("name")
                    .changeType(resolveChangeType(before.getName(), after.getName()))
                    .detail("Changed from '" + truncate(before.getName()) + "' to '" + truncate(after.getName()) + "'")
                    .build());
        }

        if (!Objects.equals(before.getTasks(), after.getTasks())) {
            changes.add(WorkflowAuditChange.builder()
                    .field("tasks")
                    .changeType(resolveChangeType(before.getTasks(), after.getTasks()))
                    .detail(describeTaskDiff(before.getTasks(), after.getTasks()))
                    .build());
        }

        TriggerConfig beforeTrigger = before.getTrigger();
        TriggerConfig afterTrigger = after.getTrigger();
        TriggerConfig sanitizedBeforeTrigger = sanitizeTrigger(beforeTrigger);
        TriggerConfig sanitizedAfterTrigger = sanitizeTrigger(afterTrigger);
        if (!Objects.equals(sanitizedBeforeTrigger, sanitizedAfterTrigger)
                || hasTriggerSecretChanged(beforeTrigger, afterTrigger)) {
            changes.add(WorkflowAuditChange.builder()
                    .field("trigger")
                    .changeType(resolveChangeType(sanitizedBeforeTrigger, sanitizedAfterTrigger))
                    .detail(describeTriggerDiff(beforeTrigger, afterTrigger))
                    .build());
        }

        if (!Objects.equals(before.getLayout(), after.getLayout())) {
            int beforeCount = before.getLayout() != null ? before.getLayout().size() : 0;
            int afterCount = after.getLayout() != null ? after.getLayout().size() : 0;
            changes.add(WorkflowAuditChange.builder()
                    .field("layout")
                    .changeType(resolveChangeType(before.getLayout(), after.getLayout()))
                    .detail("Canvas layout updated (" + beforeCount + " -> " + afterCount + " node(s))")
                    .build());
        }

        if (!Objects.equals(before.getVariables(), after.getVariables())) {
            int beforeCount = before.getVariables() != null ? before.getVariables().size() : 0;
            int afterCount = after.getVariables() != null ? after.getVariables().size() : 0;
            changes.add(WorkflowAuditChange.builder()
                    .field("variables")
                    .changeType(resolveChangeType(before.getVariables(), after.getVariables()))
                    .detail("Variables updated (" + beforeCount + " -> " + afterCount + " entry/entries)")
                    .build());
        }

        if (!Objects.equals(before.getInputs(), after.getInputs())) {
            int beforeCount = before.getInputs() != null ? before.getInputs().size() : 0;
            int afterCount = after.getInputs() != null ? after.getInputs().size() : 0;
            changes.add(WorkflowAuditChange.builder()
                    .field("inputs")
                    .changeType(resolveChangeType(before.getInputs(), after.getInputs()))
                    .detail("Inputs updated (" + beforeCount + " -> " + afterCount + " input(s))")
                    .build());
        }

        if (!Objects.equals(before.getIntegrationId(), after.getIntegrationId())) {
            changes.add(WorkflowAuditChange.builder()
                    .field("integrationId")
                    .changeType(resolveChangeType(before.getIntegrationId(), after.getIntegrationId()))
                    .detail("Integration changed from '" + nullToNone(before.getIntegrationId())
                            + "' to '" + nullToNone(after.getIntegrationId()) + "'")
                    .build());
        }

        if (!Objects.equals(before.getUseCaseTitle(), after.getUseCaseTitle())) {
            changes.add(WorkflowAuditChange.builder()
                    .field("useCaseTitle")
                    .changeType(resolveChangeType(before.getUseCaseTitle(), after.getUseCaseTitle()))
                    .detail("Use case title changed from '" + truncate(before.getUseCaseTitle())
                            + "' to '" + truncate(after.getUseCaseTitle()) + "'")
                    .build());
        }

        if (!Objects.equals(before.getUseCaseDescription(), after.getUseCaseDescription())) {
            changes.add(WorkflowAuditChange.builder()
                    .field("useCaseDescription")
                    .changeType(resolveChangeType(before.getUseCaseDescription(), after.getUseCaseDescription()))
                    .detail("Use case description updated")
                    .build());
        }

        return changes;
    }

    private WorkflowAuditLog saveLog(
            String organizationId,
            String workflowDefinitionId,
            String workflowName,
            WorkflowAuditAction action,
            Integer version,
            Integer publishedVersion,
            Integer restoredFromVersion,
            String summary,
            List<WorkflowAuditChange> changes) {
        ActorInfo actor = resolveCurrentActor();
        WorkflowAuditLog entry = WorkflowAuditLog.builder()
                .id(UUID.randomUUID().toString())
                .organizationId(organizationId)
                .workflowDefinitionId(workflowDefinitionId)
                .workflowName(workflowName)
                .action(action)
                .actorUserId(actor.userId())
                .actorEmail(actor.email())
                .version(version)
                .publishedVersion(publishedVersion)
                .restoredFromVersion(restoredFromVersion)
                .summary(summary)
                .changes(changes)
                .timestamp(Instant.now())
                .build();
        return auditLogRepository.save(entry);
    }

    private static String resolveChangeType(Object before, Object after) {
        if (before == null && after != null) {
            return "ADDED";
        }
        if (before != null && after == null) {
            return "REMOVED";
        }
        return "MODIFIED";
    }

    private static String describeTaskDiff(List<WorkflowTask> beforeList, List<WorkflowTask> afterList) {
        Map<String, WorkflowTask> beforeMap = new LinkedHashMap<>();
        if (beforeList != null) {
            for (WorkflowTask task : beforeList) {
                if (task.getTaskId() != null) {
                    beforeMap.put(task.getTaskId(), task);
                }
            }
        }
        Map<String, WorkflowTask> afterMap = new LinkedHashMap<>();
        if (afterList != null) {
            for (WorkflowTask task : afterList) {
                if (task.getTaskId() != null) {
                    afterMap.put(task.getTaskId(), task);
                }
            }
        }

        Set<String> added = new LinkedHashSet<>();
        Set<String> removed = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();

        for (String id : afterMap.keySet()) {
            if (!beforeMap.containsKey(id)) {
                added.add(id);
            } else if (!Objects.equals(beforeMap.get(id), afterMap.get(id))) {
                modified.add(id);
            }
        }
        for (String id : beforeMap.keySet()) {
            if (!afterMap.containsKey(id)) {
                removed.add(id);
            }
        }

        List<String> parts = new ArrayList<>();
        if (!added.isEmpty()) {
            parts.add("added " + added);
        }
        if (!removed.isEmpty()) {
            parts.add("removed " + removed);
        }
        if (!modified.isEmpty()) {
            parts.add("modified " + modified);
        }
        if (parts.isEmpty()) {
            return "Reordered tasks (" + afterMap.size() + " task(s))";
        }
        return String.join("; ", parts);
    }

    private static String describeTriggerDiff(TriggerConfig before, TriggerConfig after) {
        String beforeType = before != null && before.getType() != null ? before.getType().name() : "NONE";
        String afterType = after != null && after.getType() != null ? after.getType().name() : "NONE";
        if (!beforeType.equals(afterType)) {
            return "Trigger type changed from " + beforeType + " to " + afterType;
        }
        boolean inboundSecretChanged = hasWebhookInboundSecretChanged(before, after);
        boolean httpHeaderChanged = hasSensitiveHttpHeaderChanged(before, after);
        if (inboundSecretChanged && httpHeaderChanged) {
            return "Updated " + afterType
                    + " trigger configuration (webhook inbound secret and sensitive HTTP header credentials updated)";
        }
        if (inboundSecretChanged) {
            return "Updated " + afterType + " trigger configuration (webhook inbound secret updated)";
        }
        if (httpHeaderChanged) {
            return "Updated " + afterType + " trigger configuration (sensitive HTTP header credentials updated)";
        }
        return "Updated " + afterType + " trigger configuration";
    }

    private static boolean hasTriggerSecretChanged(TriggerConfig before, TriggerConfig after) {
        return hasWebhookInboundSecretChanged(before, after)
                || hasSensitiveHttpHeaderChanged(before, after);
    }

    private static boolean hasWebhookInboundSecretChanged(TriggerConfig before, TriggerConfig after) {
        String beforeSecret = before != null && before.getWebhook() != null && before.getWebhook().getInbound() != null
                ? normalizeBlankToNull(before.getWebhook().getInbound().getSecret())
                : null;
        String afterSecret = after != null && after.getWebhook() != null && after.getWebhook().getInbound() != null
                ? normalizeBlankToNull(after.getWebhook().getInbound().getSecret())
                : null;
        return !Objects.equals(beforeSecret, afterSecret);
    }

    private static boolean hasSensitiveHttpHeaderChanged(TriggerConfig before, TriggerConfig after) {
        PollHttpConfig beforePollHttp = before != null && before.getPoll() != null ? before.getPoll().getHttp() : null;
        PollHttpConfig afterPollHttp = after != null && after.getPoll() != null ? after.getPoll().getHttp() : null;
        if (hasHttpConfigSensitiveHeaderChanged(beforePollHttp, afterPollHttp)) {
            return true;
        }
        PollHttpConfig beforeSubHttp = before != null && before.getWebhook() != null
                ? before.getWebhook().getSubscribeHttp()
                : null;
        PollHttpConfig afterSubHttp = after != null && after.getWebhook() != null
                ? after.getWebhook().getSubscribeHttp()
                : null;
        if (hasHttpConfigSensitiveHeaderChanged(beforeSubHttp, afterSubHttp)) {
            return true;
        }
        PollHttpConfig beforeUnsubHttp = before != null && before.getWebhook() != null
                ? before.getWebhook().getUnsubscribeHttp()
                : null;
        PollHttpConfig afterUnsubHttp = after != null && after.getWebhook() != null
                ? after.getWebhook().getUnsubscribeHttp()
                : null;
        return hasHttpConfigSensitiveHeaderChanged(beforeUnsubHttp, afterUnsubHttp);
    }

    private static boolean hasHttpConfigSensitiveHeaderChanged(PollHttpConfig beforeHttp, PollHttpConfig afterHttp) {
        Map<String, String> beforeHeaders = beforeHttp != null && beforeHttp.getHeaders() != null
                ? beforeHttp.getHeaders()
                : Map.of();
        Map<String, String> afterHeaders = afterHttp != null && afterHttp.getHeaders() != null
                ? afterHttp.getHeaders()
                : Map.of();

        Set<String> allKeys = new LinkedHashSet<>(beforeHeaders.keySet());
        allKeys.addAll(afterHeaders.keySet());
        for (String key : allKeys) {
            if (!isSensitiveHeader(key)) {
                continue;
            }
            String beforeValue = normalizeBlankToNull(beforeHeaders.get(key));
            String afterValue = normalizeBlankToNull(afterHeaders.get(key));
            if (!Objects.equals(beforeValue, afterValue)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeBlankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static TriggerConfig sanitizeTrigger(TriggerConfig trigger) {
        if (trigger == null) {
            return null;
        }
        WebhookConfig webhook = trigger.getWebhook();
        WebhookConfig sanitizedWebhook = null;
        if (webhook != null) {
            WebhookInboundConfig inbound = webhook.getInbound();
            WebhookInboundConfig sanitizedInbound = null;
            if (inbound != null) {
                sanitizedInbound = WebhookInboundConfig.builder()
                        .verificationMode(inbound.getVerificationMode())
                        .headerName(inbound.getHeaderName())
                        .timestampHeaderName(inbound.getTimestampHeaderName())
                        .secret(inbound.getSecret() != null && !inbound.getSecret().isBlank() ? REDACTED : null)
                        .eventIdPath(inbound.getEventIdPath())
                        .payloadPath(inbound.getPayloadPath())
                        .ignoreDuplicates(inbound.isIgnoreDuplicates())
                        .challengeQueryParam(inbound.getChallengeQueryParam())
                        .challengeResponseField(inbound.getChallengeResponseField())
                        .openAcceptedBy(inbound.getOpenAcceptedBy())
                        .openAcceptedAt(inbound.getOpenAcceptedAt())
                        .build();
            }
            sanitizedWebhook = WebhookConfig.builder()
                    .deliveryMode(webhook.getDeliveryMode())
                    .path(webhook.getPath())
                    .method(webhook.getMethod())
                    .active(webhook.isActive())
                    .inbound(sanitizedInbound)
                    .subscribeHttp(sanitizeHttpConfig(webhook.getSubscribeHttp()))
                    .unsubscribeHttp(sanitizeHttpConfig(webhook.getUnsubscribeHttp()))
                    .subscriptionIdPath(webhook.getSubscriptionIdPath())
                    .connectorId(webhook.getConnectorId())
                    .connectorTriggerId(webhook.getConnectorTriggerId())
                    .connectorInputs(webhook.getConnectorInputs())
                    .build();
        }
        var poll = trigger.getPoll();
        if (poll != null && poll.getHttp() != null) {
            poll = com.app.common.model.trigger.PollConfig.builder()
                    .active(poll.isActive())
                    .schedule(poll.getSchedule())
                    .semantics(poll.getSemantics())
                    .epoch(poll.getEpoch())
                    .epochDate(poll.getEpochDate())
                    .runMode(poll.getRunMode())
                    .http(sanitizeHttpConfig(poll.getHttp()))
                    .detection(poll.getDetection())
                    .filters(poll.getFilters())
                    .connectorId(poll.getConnectorId())
                    .connectorTriggerId(poll.getConnectorTriggerId())
                    .connectorInputs(poll.getConnectorInputs())
                    .build();
        }
        return TriggerConfig.builder()
                .type(trigger.getType())
                .webhook(sanitizedWebhook)
                .schedule(trigger.getSchedule())
                .poll(poll)
                .mcp(trigger.getMcp())
                .form(trigger.getForm())
                .build();
    }

    private static PollHttpConfig sanitizeHttpConfig(PollHttpConfig http) {
        if (http == null) {
            return null;
        }
        Map<String, String> sanitizedHeaders = null;
        if (http.getHeaders() != null) {
            sanitizedHeaders = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : http.getHeaders().entrySet()) {
                String key = entry.getKey();
                if (isSensitiveHeader(key) && entry.getValue() != null && !entry.getValue().isBlank()) {
                    sanitizedHeaders.put(key, REDACTED);
                } else {
                    sanitizedHeaders.put(key, entry.getValue());
                }
            }
        }
        return PollHttpConfig.builder()
                .url(http.getUrl())
                .method(http.getMethod())
                .headers(sanitizedHeaders)
                .body(http.getBody())
                .timeoutMs(http.getTimeoutMs())
                .credentialId(http.getCredentialId())
                .build();
    }

    private static boolean isSensitiveHeader(String headerName) {
        if (headerName == null) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        return lower.contains("auth")
                || lower.contains("secret")
                || lower.contains("token")
                || lower.contains("key")
                || lower.contains("password")
                || lower.contains("cookie");
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        if (value.length() <= MAX_DETAIL_TEXT) {
            return value;
        }
        return value.substring(0, MAX_DETAIL_TEXT - 3) + "...";
    }

    private static String nullToNone(String value) {
        return value != null && !value.isBlank() ? value : "none";
    }
}
