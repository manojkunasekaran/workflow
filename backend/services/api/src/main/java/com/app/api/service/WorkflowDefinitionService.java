package com.app.api.service;

import com.app.api.service.form.FormRegistrationService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.webhook.WebhookOpenModeGuard;
import com.app.api.validation.WorkflowDefinitionValidator;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.entity.WorkflowDefinition;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.app.common.entity.WorkflowExecution;
import com.app.common.constant.ExecutionType;
import com.app.persistence.repository.WorkflowExecutionRepository;

@Slf4j
@Service
@RequiredArgsConstructor
public class WorkflowDefinitionService {

    private final WorkflowDefinitionRepository repository;
    private final WorkflowDefinitionValidator validator;
    private final TriggerActivationService triggerActivationService;
    private final WorkflowExecutionService executionService;
    private final WorkflowExecutionRepository executionRepository;
    private final OrganizationAccess organizationAccess;
    private final FormRegistrationService formRegistrationService;
    private final WebhookOpenModeGuard webhookOpenModeGuard;

    /**
     * Create a new workflow. The id is always generated on the server: a client-supplied id is ignored,
     * so a create can never upsert over an existing workflow (C-2). Triggers are activated on save.
     */
    @org.springframework.transaction.annotation.Transactional
    public WorkflowDefinition createWorkflowDefinition(@NonNull WorkflowDefinition definition) {
        validator.validate(definition);
        definition.setId(UUID.randomUUID().toString());
        definition.setOrganizationId(organizationAccess.requireOrganizationId());
        webhookOpenModeGuard.apply(definition.getOrganizationId(), null, definition.getTrigger());
        WorkflowDefinition saved = repository.save(definition);
        syncTriggersAfterSave(saved, true);
        return saved;
    }

    /**
     * Update the workflow in place. The id never changes.
     */
    @org.springframework.transaction.annotation.Transactional
    public WorkflowDefinition updateWorkflowDefinition(@NonNull String id, @NonNull WorkflowDefinition definition) {
        validator.validate(definition);

        WorkflowDefinition existing = requireWorkflowInOrganization(id);
        webhookOpenModeGuard.apply(existing.getOrganizationId(), existing.getTrigger(), definition.getTrigger());

        existing.setName(definition.getName());
        existing.setTasks(definition.getTasks());
        existing.setTrigger(definition.getTrigger());
        existing.setLayout(definition.getLayout());
        existing.setVariables(definition.getVariables());
        existing.setInputs(definition.getInputs());

        WorkflowDefinition saved = repository.save(existing);
        syncTriggersAfterSave(saved, false);
        return saved;
    }

    /**
     * Activates runtime triggers after persist. On create, removes the definition if sync fails so
     * clients do not see "save failed" while orphaned rows remain (e.g. encryption misconfiguration).
     * The rollback only deletes a record in the caller's organization (C-2).
     */
    private void syncTriggersAfterSave(WorkflowDefinition saved, boolean isCreate) {
        try {
            triggerActivationService.sync(saved);
            formRegistrationService.syncFromWorkflowDefinition(saved);
        } catch (RuntimeException ex) {
            log.error("Trigger sync failed for workflow {}", saved.getId(), ex);
            if (isCreate) {
                try {
                    triggerActivationService.deactivate(saved.getId());
                } catch (RuntimeException deactivateEx) {
                    log.warn("Failed to deactivate triggers while rolling back workflow {}", saved.getId(), deactivateEx);
                }
                repository.findByIdAndOrganizationId(saved.getId(), saved.getOrganizationId())
                        .ifPresent(repository::delete);
            }
            throw ex;
        }
    }

    public List<WorkflowDefinition> getAllWorkflowDefinitions() {
        return repository.findByOrganizationId(organizationAccess.requireOrganizationId());
    }

    public Optional<WorkflowDefinition> getWorkflowDefinitionById(@NonNull String id) {
        return repository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId());
    }

    public void deleteWorkflowDefinition(@NonNull String id) {
        requireWorkflowInOrganization(id);
        triggerActivationService.deactivate(id);
        formRegistrationService.deleteForWorkflowDefinition(id);
        repository.deleteById(id);
    }

    private WorkflowDefinition requireWorkflowInOrganization(String id) {
        return repository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", id));
    }

    public com.app.api.dto.TestNodeResponse testNode(com.app.api.dto.TestNodeRequest request) {
        WorkflowDefinition draft = request.getDraftDefinition();
        draft.setId("draft_" + UUID.randomUUID().toString());
        draft.setOrganizationId(organizationAccess.requireOrganizationId());
        repository.save(draft);

        try {
            WorkflowExecution result = executionService.triggerTestExecution(
                draft.getId(), 
                request.getTargetTaskId(), 
                request.getCachedSampleData()
            );

            com.app.api.dto.TestNodeResponse response = new com.app.api.dto.TestNodeResponse();
            response.setNewSampleData(result.getTaskOutputs());
            
            if (com.app.common.constant.WorkflowExecutionStatus.FAILED.equals(result.getStatus())) {
                response.setSuccess(false);
                response.setError("Execution failed.");
                
                List<com.app.common.entity.WorkflowTaskExecution> taskExecutions = executionService.getTaskExecutions(result.getId());
                for (com.app.common.entity.WorkflowTaskExecution te : taskExecutions) {
                    if (com.app.common.constant.TaskExecutionStatus.FAILED.equals(te.getStatus())) {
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
