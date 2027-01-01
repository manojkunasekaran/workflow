package com.app.api.service;

import com.app.api.dto.PublishWorkflowRequest;
import com.app.api.dto.PublishWorkflowResponse;
import com.app.api.dto.RestoreWorkflowVersionRequest;
import com.app.api.dto.RestoreWorkflowVersionResponse;
import com.app.api.dto.UnpublishWorkflowRequest;
import com.app.api.dto.WorkflowDefinitionResponse;
import com.app.api.dto.WorkflowDtoMapper;
import com.app.api.dto.WorkflowVersionResponse;
import com.app.api.dto.WorkflowVersionSummaryResponse;
import com.app.api.service.form.FormRegistrationService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.webhook.WebhookOpenModeGuard;
import com.app.api.util.PaginationUtils;
import com.app.api.validation.WorkflowDefinitionValidator;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class WorkflowDefinitionService {

    private static final int MAX_NOTE_LENGTH = 500;
    private static final int MAX_VERSION_ALLOCATION_ATTEMPTS = 5;
    private static final Set<String> ALLOWED_VERSION_SORT_FIELDS = Set.of(
            "version", "publishedAt", "createdAt", "updatedAt", "name", "snapshotType", "_id");
    private static final ObjectMapper AUDIT_COPY_MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final WorkflowDefinitionRepository repository;
    private final WorkflowVersionRepository versionRepository;
    private final WorkflowVersionSnapshotMapper snapshotMapper;
    private final WorkflowDefinitionValidator validator;
    private final TriggerActivationService triggerActivationService;
    private final WorkflowExecutionService executionService;
    private final WorkflowExecutionRepository executionRepository;
    private final OrganizationAccess organizationAccess;
    private final FormRegistrationService formRegistrationService;
    private final WebhookOpenModeGuard webhookOpenModeGuard;
    private final WorkflowAuditService workflowAuditService;
    private final WorkflowSourceWriteGuard sourceWriteGuard;

    /**
     * Create a new workflow draft. The id is always generated on the server: a client-supplied id is ignored,
     * so a create can never upsert over an existing workflow (C-2). Live triggers are NOT activated until publish;
     * only TEST form registration is synced for draft testing.
     */
    @Transactional
    public WorkflowDefinition createWorkflowDefinition(@NonNull WorkflowDefinition definition) {
        return createWorkflowDefinition(definition, null);
    }

    @Transactional
    public WorkflowDefinition createWorkflowDefinition(
            @NonNull WorkflowDefinition definition,
            Boolean hasInboundSecret) {
        sourceWriteGuard.requireLegacyWrites();
        String orgId = organizationAccess.requireOrganizationId();
        definition.setId(UUID.randomUUID().toString());
        definition.setOrganizationId(orgId);
        definition.setIntegrationId(null);
        definition.setUseCaseTitle(null);
        definition.setUseCaseDescription(null);
        definition.setDraftVersion(1);
        definition.setPublishedVersion(null);
        definition.setStatus(WorkflowStatus.DRAFT);
        definition.setHasUnpublishedChanges(true);

        preserveTriggerSecrets(null, definition.getTrigger(), hasInboundSecret);

        validator.validate(definition);
        webhookOpenModeGuard.apply(orgId, null, definition.getTrigger());

        WorkflowDefinition saved = repository.save(definition);
        syncTestFormsAfterDraftSave(saved, true);
        workflowAuditService.recordCreated(saved);
        return saved;
    }

    /**
     * Update the workflow draft in place. Increments {@code draftVersion}, sets {@code hasUnpublishedChanges=true},
     * preserves {@code publishedVersion} and {@code status}, and syncs TEST forms only (not live triggers).
     */
    @Transactional
    public WorkflowDefinition updateWorkflowDefinition(
            @NonNull String id,
            @NonNull WorkflowDefinition definition) {
        return updateWorkflowDefinition(id, definition, null);
    }

    @Transactional
    public WorkflowDefinition updateWorkflowDefinition(
            @NonNull String id,
            @NonNull WorkflowDefinition definition,
            Boolean hasInboundSecret) {
        sourceWriteGuard.requireLegacyWrites();
        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        WorkflowDefinition before = copyForAudit(existing);

        preserveTriggerSecrets(existing.getTrigger(), definition.getTrigger(), hasInboundSecret);

        definition.setId(existing.getId());
        definition.setOrganizationId(existing.getOrganizationId());
        validator.validate(definition);
        webhookOpenModeGuard.apply(existing.getOrganizationId(), existing.getTrigger(), definition.getTrigger());

        existing.setName(definition.getName());
        existing.setTasks(definition.getTasks());
        existing.setTrigger(definition.getTrigger());
        existing.setLayout(definition.getLayout());
        existing.setVariables(definition.getVariables());
        existing.setInputs(definition.getInputs());
        int currentDraft = existing.getDraftVersion() != null ? existing.getDraftVersion() : 0;
        existing.setDraftVersion(currentDraft + 1);
        if (existing.getStatus() == null) {
            existing.setStatus(WorkflowStatus.DRAFT);
        }
        existing.setHasUnpublishedChanges(true);

        WorkflowDefinition saved = repository.save(existing);
        syncTestFormsAfterDraftSave(saved, false);
        workflowAuditService.recordDraftUpdated(before, saved);
        return saved;
    }

    @Transactional
    public PublishWorkflowResponse publishWorkflow(@NonNull String id, PublishWorkflowRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        String note = validateOptionalNote(request != null ? request.getChangeNote() : null, "changeNote");
        WorkflowDefinition existing = requireWorkflowInOrganization(id);

        validator.validate(existing);
        webhookOpenModeGuard.apply(existing.getOrganizationId(), existing.getTrigger(), existing.getTrigger());

        WorkflowVersion savedVersion = saveVersionWithRetry(
                existing, WorkflowVersionSnapshotType.PUBLISHED, note, null);

        if (existing.getDraftVersion() == null) {
            existing.setDraftVersion(1);
        }
        existing.setPublishedVersion(savedVersion.getVersion());
        existing.setStatus(WorkflowStatus.PUBLISHED);
        existing.setHasUnpublishedChanges(false);
        WorkflowDefinition saved = repository.save(existing);

        WorkflowDefinition publishedDefinition = snapshotMapper.toReadOnlyDefinition(savedVersion);
        triggerActivationService.sync(publishedDefinition);
        formRegistrationService.syncProdFromWorkflowDefinition(publishedDefinition);
        formRegistrationService.syncTestFromWorkflowDefinition(saved);

        workflowAuditService.recordPublished(saved, savedVersion, note);

        return PublishWorkflowResponse.builder()
                .workflow(WorkflowDtoMapper.toResponse(saved))
                .version(WorkflowDtoMapper.toVersionResponse(savedVersion))
                .build();
    }

    @Transactional
    public WorkflowDefinitionResponse unpublishWorkflow(@NonNull String id, UnpublishWorkflowRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        String note = validateOptionalNote(request != null ? request.getNote() : null, "note");
        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        Integer previousPublishedVersion = existing.getPublishedVersion();

        triggerActivationService.deactivate(id);
        formRegistrationService.deactivateProd(id);

        existing.setStatus(WorkflowStatus.DRAFT);
        existing.setPublishedVersion(null);
        existing.setHasUnpublishedChanges(true);

        WorkflowDefinition saved = repository.save(existing);
        workflowAuditService.recordUnpublished(saved, previousPublishedVersion, note);
        return WorkflowDtoMapper.toResponse(saved);
    }

    public Page<WorkflowVersionSummaryResponse> listVersions(
            @NonNull String id,
            boolean includeBackups,
            Pageable pageable) {
        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        Pageable clamped = PaginationUtils.clamp(
                pageable, ALLOWED_VERSION_SORT_FIELDS, Sort.by(Sort.Direction.DESC, "version"));
        Page<WorkflowVersion> page = includeBackups
                ? versionRepository.findByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                        existing.getOrganizationId(), id, clamped)
                : versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
                        existing.getOrganizationId(), id, WorkflowVersionSnapshotType.PUBLISHED, clamped);
        return page.map(WorkflowDtoMapper::toVersionSummaryResponse);
    }

    public WorkflowVersionResponse getVersion(@NonNull String id, int version) {
        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        WorkflowVersion found = versionRepository
                .findByOrganizationIdAndWorkflowDefinitionIdAndVersion(existing.getOrganizationId(), id, version)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowVersion", id + "@v" + version));
        return WorkflowDtoMapper.toVersionResponse(found);
    }

    @Transactional
    public RestoreWorkflowVersionResponse restoreVersion(
            @NonNull String id,
            int version,
            RestoreWorkflowVersionRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        String note = validateOptionalNote(request != null ? request.getChangeNote() : null, "changeNote");
        boolean publish = request != null && Boolean.TRUE.equals(request.getPublish());

        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        WorkflowVersion target = versionRepository
                .findByOrganizationIdAndWorkflowDefinitionIdAndVersion(existing.getOrganizationId(), id, version)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowVersion", id + "@v" + version));

        WorkflowDefinition before = copyForAudit(existing);

        // Validate restored candidate BEFORE writing a backup snapshot or mutating the draft.
        WorkflowDefinition candidate = copyForAudit(existing);
        snapshotMapper.applySnapshotToDraft(target, candidate);
        validator.validate(candidate);
        webhookOpenModeGuard.apply(existing.getOrganizationId(), existing.getTrigger(), candidate.getTrigger());

        WorkflowVersionSummaryResponse backupSummary = null;
        if (existing.isHasUnpublishedChanges()) {
            WorkflowVersion backup = saveVersionWithRetry(
                    before,
                    WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP,
                    "Pre-restore backup before restoring v" + version,
                    null);
            backupSummary = WorkflowDtoMapper.toVersionSummaryResponse(backup);
        }

        snapshotMapper.applySnapshotToDraft(target, existing);
        existing.setTrigger(candidate.getTrigger());
        int currentDraft = existing.getDraftVersion() != null ? existing.getDraftVersion() : 0;
        existing.setDraftVersion(currentDraft + 1);

        if (publish) {
            WorkflowVersion publishedSnapshot = saveVersionWithRetry(
                    existing,
                    WorkflowVersionSnapshotType.PUBLISHED,
                    note,
                    version);
            existing.setPublishedVersion(publishedSnapshot.getVersion());
            existing.setStatus(WorkflowStatus.PUBLISHED);
            existing.setHasUnpublishedChanges(false);
            WorkflowDefinition saved = repository.save(existing);

            WorkflowDefinition publishedDef = snapshotMapper.toReadOnlyDefinition(publishedSnapshot);
            triggerActivationService.sync(publishedDef);
            formRegistrationService.syncProdFromWorkflowDefinition(publishedDef);
            formRegistrationService.syncTestFromWorkflowDefinition(saved);

            workflowAuditService.recordVersionRestored(before, saved, version, true, note);
            workflowAuditService.recordPublished(saved, publishedSnapshot, note);

            return RestoreWorkflowVersionResponse.builder()
                    .workflow(WorkflowDtoMapper.toResponse(saved))
                    .restoredFromVersion(version)
                    .published(true)
                    .publishedVersion(WorkflowDtoMapper.toVersionResponse(publishedSnapshot))
                    .backupVersion(backupSummary)
                    .build();
        }

        if (existing.getStatus() == null) {
            existing.setStatus(WorkflowStatus.DRAFT);
        }
        existing.setHasUnpublishedChanges(true);
        WorkflowDefinition saved = repository.save(existing);
        formRegistrationService.syncTestFromWorkflowDefinition(saved);
        workflowAuditService.recordVersionRestored(before, saved, version, false, note);

        return RestoreWorkflowVersionResponse.builder()
                .workflow(WorkflowDtoMapper.toResponse(saved))
                .restoredFromVersion(version)
                .published(false)
                .publishedVersion(null)
                .backupVersion(backupSummary)
                .build();
    }

    private void syncTestFormsAfterDraftSave(WorkflowDefinition saved, boolean isCreate) {
        try {
            formRegistrationService.syncTestFromWorkflowDefinition(saved);
        } catch (RuntimeException ex) {
            log.error("Test form sync failed for workflow {}", saved.getId(), ex);
            if (isCreate) {
                try {
                    formRegistrationService.deleteForWorkflowDefinition(saved.getId());
                } catch (RuntimeException cleanupEx) {
                    log.warn("Failed to clean up test form registrations while rolling back workflow {}",
                            saved.getId(), cleanupEx);
                }
                repository.findByIdAndOrganizationId(saved.getId(), saved.getOrganizationId())
                        .ifPresent(repository::delete);
            }
            throw ex;
        }
    }

    private WorkflowVersion saveVersionWithRetry(
            WorkflowDefinition source,
            WorkflowVersionSnapshotType snapshotType,
            String changeNote,
            Integer restoredFromVersion) {
        WorkflowAuditService.ActorInfo actor = workflowAuditService.resolveCurrentActor();
        for (int attempt = 1; attempt <= MAX_VERSION_ALLOCATION_ATTEMPTS; attempt++) {
            int nextVersion = versionRepository
                    .findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                            source.getOrganizationId(), source.getId())
                    .map(v -> v.getVersion() != null ? v.getVersion() + 1 : 1)
                    .orElse(1);
            WorkflowVersion snapshot = snapshotMapper.toSnapshot(
                    source,
                    nextVersion,
                    snapshotType,
                    actor.userId(),
                    actor.email(),
                    changeNote,
                    restoredFromVersion);
            if (snapshot.getId() == null) {
                snapshot.setId(UUID.randomUUID().toString());
            }
            try {
                return versionRepository.save(snapshot);
            } catch (DuplicateKeyException ex) {
                if (attempt == MAX_VERSION_ALLOCATION_ATTEMPTS) {
                    throw ex;
                }
                log.warn("Concurrent version allocation conflict for workflow {} (attempt {}/{}), retrying",
                        source.getId(), attempt, MAX_VERSION_ALLOCATION_ATTEMPTS);
            }
        }
        throw new IllegalStateException("Failed to allocate version for workflow " + source.getId());
    }

    private String validateOptionalNote(String rawNote, String fieldName) {
        if (rawNote == null) {
            return null;
        }
        if (rawNote.length() > MAX_NOTE_LENGTH) {
            throw new ValidationException(fieldName + " must not exceed " + MAX_NOTE_LENGTH + " characters");
        }
        String trimmed = rawNote.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void preserveTriggerSecrets(
            TriggerConfig existingTrigger,
            TriggerConfig incomingTrigger,
            Boolean hasInboundSecret) {
        if (incomingTrigger == null) {
            return;
        }
        if (incomingTrigger.getWebhook() != null) {
            WebhookConfig incomingWebhook = incomingTrigger.getWebhook();
            WebhookConfig existingWebhook = existingTrigger != null ? existingTrigger.getWebhook() : null;

            WebhookInboundConfig incomingInbound = incomingWebhook.getInbound();
            if (incomingInbound != null) {
                String existingSecret = existingWebhook != null && existingWebhook.getInbound() != null
                        ? existingWebhook.getInbound().getSecret()
                        : null;
                String incomingSecret = incomingInbound.getSecret();
                if (WorkflowDtoMapper.isMaskedSecret(incomingSecret)) {
                    incomingInbound.setSecret(existingSecret);
                } else if ((incomingSecret == null || incomingSecret.isBlank())
                        && Boolean.TRUE.equals(hasInboundSecret)) {
                    incomingInbound.setSecret(existingSecret);
                } else if ((incomingSecret == null || incomingSecret.isBlank())
                        && Boolean.FALSE.equals(hasInboundSecret)) {
                    incomingInbound.setSecret(null);
                }
            }

            preserveHttpHeaders(
                    existingWebhook != null ? existingWebhook.getSubscribeHttp() : null,
                    incomingWebhook.getSubscribeHttp());
            preserveHttpHeaders(
                    existingWebhook != null ? existingWebhook.getUnsubscribeHttp() : null,
                    incomingWebhook.getUnsubscribeHttp());
        }

        if (incomingTrigger.getPoll() != null && incomingTrigger.getPoll().getHttp() != null) {
            PollHttpConfig existingPollHttp = existingTrigger != null && existingTrigger.getPoll() != null
                    ? existingTrigger.getPoll().getHttp()
                    : null;
            preserveHttpHeaders(existingPollHttp, incomingTrigger.getPoll().getHttp());
        }
    }

    private void preserveHttpHeaders(PollHttpConfig existingHttp, PollHttpConfig incomingHttp) {
        if (incomingHttp == null || incomingHttp.getHeaders() == null) {
            return;
        }
        Map<String, String> existingHeaders = existingHttp != null ? existingHttp.getHeaders() : null;
        Map<String, String> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : incomingHttp.getHeaders().entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (WorkflowDtoMapper.isSensitiveHeader(key) && WorkflowDtoMapper.isMaskedSecret(val)) {
                if (existingHeaders != null && existingHeaders.containsKey(key)) {
                    resolved.put(key, existingHeaders.get(key));
                }
            } else {
                resolved.put(key, val);
            }
        }
        incomingHttp.setHeaders(resolved);
    }

    private WorkflowDefinition copyForAudit(WorkflowDefinition source) {
        try {
            byte[] json = AUDIT_COPY_MAPPER.writeValueAsBytes(source);
            return AUDIT_COPY_MAPPER.readValue(json, WorkflowDefinition.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to snapshot workflow definition for audit", ex);
        }
    }

    public List<WorkflowDefinition> getAllWorkflowDefinitions() {
        return repository.findByOrganizationId(organizationAccess.requireOrganizationId());
    }

    public Optional<WorkflowDefinition> getWorkflowDefinitionById(@NonNull String id) {
        return repository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId());
    }

    @Transactional
    public void deleteWorkflowDefinition(@NonNull String id) {
        sourceWriteGuard.requireLegacyWrites();
        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        triggerActivationService.deactivate(id);
        formRegistrationService.deleteForWorkflowDefinition(id);
        repository.delete(existing);
        workflowAuditService.recordDeleted(existing);
    }

    private WorkflowDefinition requireWorkflowInOrganization(String id) {
        return repository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", id));
    }

    public com.app.api.dto.TestNodeResponse testNode(com.app.api.dto.TestNodeRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        // Reject before storing even a temporary editable draft.
        executionService.requireLegacyManualIngressAvailable();
        WorkflowDefinition draft = request.getDraftDefinition();
        draft.setId("draft_" + UUID.randomUUID());
        draft.setOrganizationId(organizationAccess.requireOrganizationId());
        repository.save(draft);

        try {
            WorkflowExecution result = executionService.triggerTestExecution(
                    draft.getId(),
                    request.getTargetTaskId(),
                    request.getCachedSampleData());

            com.app.api.dto.TestNodeResponse response = new com.app.api.dto.TestNodeResponse();
            response.setNewSampleData(result.getTaskOutputs());

            if (WorkflowExecutionStatus.FAILED.equals(result.getStatus())) {
                response.setSuccess(false);
                response.setError("Execution failed.");

                List<WorkflowTaskExecution> taskExecutions = executionService.getTaskExecutions(result.getId());
                for (WorkflowTaskExecution te : taskExecutions) {
                    if (TaskExecutionStatus.FAILED.equals(te.getStatus())) {
                        response.setFailedTaskId(te.getTaskDefinitionId());
                        if (te.getErrorMessage() != null) {
                            response.setError(te.getErrorMessage());
                        }
                        break;
                    }
                }
            } else {
                response.setSuccess(true);
                if (result.getTaskOutputs() != null) {
                    response.setTargetResult(result.getTaskOutputs().get(request.getTargetTaskId()));
                }
            }
            return response;
        } finally {
            repository.deleteById(draft.getId());
        }
    }
}
