package com.app.api.service.form;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.FormEnvironment;
import com.app.common.model.trigger.FormTriggerConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.entity.FormRegistrationEntity;
import com.app.persistence.repository.FormRegistrationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FormRegistrationServiceTest {

    @Mock
    private FormRegistrationRepository registrationRepository;

    private FormRegistrationService service;
    private final WorkflowApiProperties sourceProperties = new WorkflowApiProperties();

    @BeforeEach
    void setUp() {
        service = new FormRegistrationService(registrationRepository, new WorkflowSourceWriteGuard(sourceProperties));
    }

    @Test
    void durableRequiredBlocksAllRegistrationMutationPathsBeforeRepositoryWork() {
        sourceProperties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        WorkflowDefinition definition = formWorkflow("wf-1", "intake", true);
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.syncFromWorkflowDefinition(definition));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.syncTestFromWorkflowDefinition(definition));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.syncProdFromWorkflowDefinition(definition));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.deleteForWorkflowDefinition("wf-1"));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.deactivateProd("wf-1"));
        sourceProperties.setSourceWriterMode(null);
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.syncTestFromWorkflowDefinition(definition));
        verifyNoInteractions(registrationRepository);
    }

    @Test
    void syncTestFromWorkflowDefinition_onlyUpsertsTestEnvironment() {
        WorkflowDefinition def = formWorkflow("wf-1", "intake", true);
        def.setDraftVersion(7);
        when(registrationRepository.findByWorkflowDefinitionIdAndEnvironment("wf-1", FormEnvironment.TEST))
                .thenReturn(Optional.empty());
        when(registrationRepository.findByEnvironmentAndSlug(eq(FormEnvironment.TEST), any()))
                .thenReturn(Optional.empty());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.syncTestFromWorkflowDefinition(def);

        ArgumentCaptor<FormRegistrationEntity> captor = ArgumentCaptor.forClass(FormRegistrationEntity.class);
        verify(registrationRepository).save(captor.capture());
        assertThat(captor.getValue().getEnvironment()).isEqualTo(FormEnvironment.TEST);
        assertThat(captor.getValue().isActive()).isTrue();
        assertThat(captor.getValue().getSourceDraftVersion()).isEqualTo(7);
        assertThat(captor.getValue().getUpdatedAt().getNano() % 1_000_000).isZero();
        verify(registrationRepository, never()).findByWorkflowDefinitionIdAndEnvironment("wf-1", FormEnvironment.PROD);
    }

    @Test
    void legacyAndInactiveTestRegistrationsCannotClaimCandidateDraftRevision() {
        WorkflowDefinition def = formWorkflow("wf-1", "intake", true);
        FormRegistrationEntity existing = new FormRegistrationEntity();
        existing.setId("reg-test");
        existing.setWorkflowDefinitionId("wf-1");
        existing.setSourceDraftVersion(2);
        when(registrationRepository.findByWorkflowDefinitionIdAndEnvironment("wf-1", FormEnvironment.TEST))
                .thenReturn(Optional.of(existing));
        when(registrationRepository.findByEnvironmentAndSlug(eq(FormEnvironment.TEST), any()))
                .thenReturn(Optional.empty());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.syncTestFromWorkflowDefinition(def);
        assertThat(existing.getSourceDraftVersion()).isNull();

        def.setDraftVersion(8);
        def.getTrigger().getForm().setActive(false);
        service.syncTestFromWorkflowDefinition(def);
        assertThat(existing.getSourceDraftVersion()).isNull();
        assertThat(existing.isActive()).isFalse();
    }

    @Test
    void prodRegistrationNeverClaimsCandidateDraftRevision() {
        WorkflowDefinition def = formWorkflow("wf-1", "intake", true);
        def.setDraftVersion(9);
        FormRegistrationEntity existing = new FormRegistrationEntity();
        existing.setId("reg-prod");
        existing.setWorkflowDefinitionId("wf-1");
        existing.setSourceDraftVersion(2);
        when(registrationRepository.findByWorkflowDefinitionIdAndEnvironment("wf-1", FormEnvironment.PROD))
                .thenReturn(Optional.of(existing));
        when(registrationRepository.findByEnvironmentAndSlug(eq(FormEnvironment.PROD), any()))
                .thenReturn(Optional.empty());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.syncProdFromWorkflowDefinition(def);
        assertThat(existing.getSourceDraftVersion()).isNull();
    }

    @Test
    void deactivateProd_disablesProdWithoutTouchingTest() {
        FormRegistrationEntity prod = new FormRegistrationEntity();
        prod.setId("reg-prod");
        prod.setWorkflowDefinitionId("wf-1");
        prod.setEnvironment(FormEnvironment.PROD);
        prod.setActive(true);

        when(registrationRepository.findByWorkflowDefinitionIdAndEnvironment("wf-1", FormEnvironment.PROD))
                .thenReturn(Optional.of(prod));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.deactivateProd("wf-1");

        assertThat(prod.isActive()).isFalse();
        verify(registrationRepository).save(prod);
        verify(registrationRepository, never()).findByWorkflowDefinitionIdAndEnvironment("wf-1", FormEnvironment.TEST);
    }

    private WorkflowDefinition formWorkflow(String id, String slug, boolean active) {
        return WorkflowDefinition.builder()
                .id(id)
                .organizationId("org-1")
                .name("Form WF")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.FORM)
                        .form(FormTriggerConfig.builder().slug(slug).active(active).build())
                        .build())
                .build();
    }
}
