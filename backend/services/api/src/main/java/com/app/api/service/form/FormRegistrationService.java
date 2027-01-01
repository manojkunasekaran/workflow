package com.app.api.service.form;

import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.exception.ValidationException;
import com.app.common.model.form.FormSlugUtils;
import com.app.common.model.trigger.FormEnvironment;
import com.app.common.model.trigger.FormTriggerConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.entity.FormRegistrationEntity;
import com.app.persistence.repository.FormRegistrationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FormRegistrationService {

    private final FormRegistrationRepository registrationRepository;
    private final WorkflowSourceWriteGuard sourceWriteGuard;

    public void deleteForWorkflowDefinition(String workflowDefinitionId) {
        sourceWriteGuard.requireLegacyWrites();
        registrationRepository.findByWorkflowDefinitionId(workflowDefinitionId).forEach(registrationRepository::delete);
    }

    public void syncFromWorkflowDefinition(WorkflowDefinition definition) {
        syncProdFromWorkflowDefinition(definition);
        syncTestFromWorkflowDefinition(definition);
    }

    public void syncTestFromWorkflowDefinition(WorkflowDefinition definition) {
        syncForEnvironment(definition, FormEnvironment.TEST, true);
    }

    public void syncProdFromWorkflowDefinition(WorkflowDefinition definition) {
        syncForEnvironment(definition, FormEnvironment.PROD, true);
    }

    public void deactivateProd(String workflowDefinitionId) {
        sourceWriteGuard.requireLegacyWrites();
        registrationRepository.findByWorkflowDefinitionIdAndEnvironment(workflowDefinitionId, FormEnvironment.PROD)
                .ifPresent(reg -> {
                    reg.setActive(false);
                    reg.setSourceDraftVersion(null);
                    reg.setUpdatedAt(Instant.now().truncatedTo(ChronoUnit.MILLIS));
                    registrationRepository.save(reg);
                });
    }

    private void syncForEnvironment(WorkflowDefinition definition, FormEnvironment environment, boolean allowActive) {
        sourceWriteGuard.requireLegacyWrites();
        TriggerConfig trigger = definition.getTrigger();
        if (trigger == null || trigger.getType() != TriggerType.FORM || trigger.getForm() == null) {
            registrationRepository.findByWorkflowDefinitionIdAndEnvironment(definition.getId(), environment)
                    .ifPresent(registrationRepository::delete);
            return;
        }
        FormTriggerConfig form = trigger.getForm();
        if (form.getSlug() == null || form.getSlug().isBlank()) {
            throw new ValidationException("Form trigger requires a slug");
        }
        upsertRegistration(definition, environment, allowActive && form.isActive());
    }

    private void upsertRegistration(WorkflowDefinition definition, FormEnvironment environment, boolean active) {
        FormRegistrationEntity entity = registrationRepository
                .findByWorkflowDefinitionIdAndEnvironment(definition.getId(), environment)
                .orElseGet(() -> {
                    FormRegistrationEntity created = new FormRegistrationEntity();
                    created.setId(UUID.randomUUID().toString());
                    created.setSessionSigningSecret(UUID.randomUUID().toString());
                    return created;
                });
        entity.setOrganizationId(definition.getOrganizationId());
        entity.setWorkflowDefinitionId(definition.getId());
        entity.setEnvironment(environment);
        String registrationSlug =
                FormSlugUtils.registrationSlug(definition.getTrigger().getForm().getSlug(), environment);
        registrationRepository
                .findByEnvironmentAndSlug(environment, registrationSlug)
                .filter(existing -> !existing.getWorkflowDefinitionId().equals(definition.getId()))
                .ifPresent(existing -> {
                    throw new ValidationException(
                            "Form slug '"
                                    + definition.getTrigger().getForm().getSlug()
                                    + "' is already used by another workflow");
                });
        entity.setSlug(registrationSlug);
        entity.setActive(active && definition.getTrigger().getForm().isActive());
        // Record the exact candidate revision from the saved draft, not a client-supplied field.
        // This is provenance metadata only; it cannot provision sharing readiness or a snapshot.
        Integer draftVersion = definition.getDraftVersion();
        entity.setSourceDraftVersion(environment == FormEnvironment.TEST && entity.isActive()
                && draftVersion != null && draftVersion > 0 ? draftVersion : null);
        entity.setUpdatedAt(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        registrationRepository.save(entity);
    }
}
