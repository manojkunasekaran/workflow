package com.app.api.service.form;

import com.app.api.dto.form.FormPublicViewDto;
import com.app.api.dto.form.FormSubmitRequest;
import com.app.api.dto.form.FormSubmitResponse;
import com.app.api.service.WorkflowExecutionService;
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
import com.app.common.model.form.FormFieldDefinition;
import com.app.common.model.form.FormFieldType;
import com.app.common.model.form.FormPageDefinition;
import com.app.common.model.form.FormSchema;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.FormTaskParameters;
import com.app.common.model.form.FormSlugUtils;
import com.app.common.model.trigger.FormEnvironment;
import com.app.common.model.trigger.FormTriggerConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.entity.FormRegistrationEntity;
import com.app.persistence.entity.FormSubmissionEntity;
import com.app.persistence.repository.FormRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import jakarta.servlet.http.HttpServletRequest;
import com.app.common.exception.UnauthorizedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FormPublicOrchestrationServiceTest {

    @Mock private FormRegistrationRepository registrationRepository;
    @Mock private WorkflowDefinitionRepository definitionRepository;
    @Mock private WorkflowVersionRepository versionRepository;
    @Mock private WorkflowExecutionRepository executionRepository;
    @Mock private WorkflowTaskExecutionRepository taskExecutionRepository;
    @Mock private WorkflowExecutionService executionService;
    @Mock private FormSessionTokenService sessionTokenService;
    @Mock private FormStepResponseService formStepResponseService;
    @Mock private FormSubmissionStoreService submissionStoreService;

    @Mock private TestFormAccessGuard testFormAccessGuard;

    private FormPublicOrchestrationService service;

    @BeforeEach
    void setUp() {
        service = new FormPublicOrchestrationService(
                registrationRepository,
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                executionRepository,
                taskExecutionRepository,
                executionService,
                sessionTokenService,
                formStepResponseService,
                submissionStoreService,
                testFormAccessGuard);
    }

    @Test
    void prodForm_rejectsDraftWorkflowAndExecutesPublishedSnapshotWithPinnedVersion() {
        FormRegistrationEntity prodReg = new FormRegistrationEntity();
        prodReg.setOrganizationId("org-1");
        prodReg.setWorkflowDefinitionId("wf-1");
        prodReg.setSlug(FormSlugUtils.registrationSlug("intake", FormEnvironment.PROD));
        prodReg.setEnvironment(FormEnvironment.PROD);
        prodReg.setSessionSigningSecret("secret");
        prodReg.setActive(true);

        WorkflowDefinition draft = formWorkflow("wf-1", "Draft Name", "Draft Field", WorkflowStatus.DRAFT, null);
        when(registrationRepository.findByEnvironmentAndSlugAndActiveTrue(
                FormEnvironment.PROD, prodReg.getSlug())).thenReturn(Optional.of(prodReg));
        when(definitionRepository.findById("wf-1")).thenReturn(Optional.of(draft));

        assertThrows(ResourceNotFoundException.class,
                () -> service.getPublicForm("intake", FormEnvironment.PROD));

        // Now publish v1 while draft moves on to v2
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(1);
        WorkflowVersion v1 = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Published v1 Name")
                .trigger(formWorkflow("wf-1", "Published v1 Name", "email", WorkflowStatus.PUBLISHED, 1).getTrigger())
                .tasks(List.of())
                .build();
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 1))
                .thenReturn(Optional.of(v1));

        FormPublicViewDto view = service.getPublicForm("intake", FormEnvironment.PROD);
        assertThat(view.getWorkflowName()).isEqualTo("Published v1 Name");

        WorkflowExecution exec = new WorkflowExecution();
        exec.setId("exec-1");
        exec.setOrganizationId("org-1");
        exec.setWorkflowDefinitionId("wf-1");
        exec.setWorkflowVersion(1);
        exec.setStatus(WorkflowExecutionStatus.COMPLETED);

        when(executionService.triggerExecutionForOrganization(
                eq("wf-1"), eq("org-1"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.FORM), eq(1)))
                .thenReturn(exec);
        when(executionRepository.findLegacyById("exec-1")).thenReturn(Optional.of(exec));
        when(submissionStoreService.ensureSubmission(any(), any(), any(), any())).thenReturn(new FormSubmissionEntity());

        FormSubmitRequest req = new FormSubmitRequest();
        req.setAnswers(Map.of("email", "alice@example.com"));
        FormSubmitResponse resp = service.submitLanding("intake", FormEnvironment.PROD, req);

        assertThat(resp.getNext().getPhase()).isEqualTo(FormPublicViewDto.Phase.COMPLETE);
        verify(executionService).triggerExecutionForOrganization(
                eq("wf-1"), eq("org-1"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.FORM), eq(1));
    }

    @Test
    void testForm_runsDraftWithNullWorkflowVersion_andSubmitStepResolvesPinnedExecutionVersion() {
        FormRegistrationEntity testReg = new FormRegistrationEntity();
        testReg.setOrganizationId("org-1");
        testReg.setWorkflowDefinitionId("wf-1");
        testReg.setSlug(FormSlugUtils.registrationSlug("intake", FormEnvironment.TEST));
        testReg.setEnvironment(FormEnvironment.TEST);
        testReg.setSessionSigningSecret("secret");
        testReg.setActive(true);

        WorkflowDefinition draft = formWorkflow("wf-1", "Draft Name", "email", WorkflowStatus.DRAFT, null);
        when(registrationRepository.findByEnvironmentAndSlugAndActiveTrue(
                FormEnvironment.TEST, testReg.getSlug())).thenReturn(Optional.of(testReg));
        when(definitionRepository.findById("wf-1")).thenReturn(Optional.of(draft));

        WorkflowExecution testExec = new WorkflowExecution();
        testExec.setId("exec-test");
        testExec.setStatus(WorkflowExecutionStatus.COMPLETED);
        when(executionService.triggerExecutionForOrganization(
                eq("wf-1"), eq("org-1"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.FORM), isNull()))
                .thenReturn(testExec);
        when(executionRepository.findLegacyById("exec-test")).thenReturn(Optional.of(testExec));
        when(submissionStoreService.ensureSubmission(any(), any(), any(), any())).thenReturn(new FormSubmissionEntity());

        FormSubmitRequest req = new FormSubmitRequest();
        req.setAnswers(Map.of("email", "bob@example.com"));
        HttpServletRequest servletRequest = mock(HttpServletRequest.class);
        when(testFormAccessGuard.requireOrganization(servletRequest, true)).thenReturn("org-1");
        service.submitLanding("intake", FormEnvironment.TEST, req, servletRequest);

        verify(executionService).triggerExecutionForOrganization(
                eq("wf-1"), eq("org-1"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.FORM), isNull());

        // Now verify submitStep uses execution.getWorkflowVersion() (v1) even after v2 is published
        FormRegistrationEntity prodReg = new FormRegistrationEntity();
        prodReg.setOrganizationId("org-1");
        prodReg.setWorkflowDefinitionId("wf-1");
        prodReg.setSlug(FormSlugUtils.registrationSlug("intake", FormEnvironment.PROD));
        prodReg.setEnvironment(FormEnvironment.PROD);
        prodReg.setSessionSigningSecret("secret");
        prodReg.setActive(true);

        WorkflowExecution pausedV1 = new WorkflowExecution();
        pausedV1.setId("exec-prod-v1");
        pausedV1.setOrganizationId("org-1");
        pausedV1.setWorkflowDefinitionId("wf-1");
        pausedV1.setWorkflowVersion(1);
        pausedV1.setStatus(WorkflowExecutionStatus.PAUSED);
        pausedV1.setCurrentTaskId("form_step");

        WorkflowExecution completedV1 = new WorkflowExecution();
        completedV1.setId("exec-prod-v1");
        completedV1.setOrganizationId("org-1");
        completedV1.setWorkflowDefinitionId("wf-1");
        completedV1.setWorkflowVersion(1);
        completedV1.setStatus(WorkflowExecutionStatus.COMPLETED);

        WorkflowVersion v1 = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("V1")
                .trigger(draft.getTrigger())
                .tasks(List.of(formTask("form_step", "step_field_v1")))
                .build();

        WorkflowTaskExecution pausedTask = new WorkflowTaskExecution();
        pausedTask.setId("te-1");
        pausedTask.setTaskDefinitionId("form_step");
        pausedTask.setTaskType("FORM");
        pausedTask.setStatus(TaskExecutionStatus.PAUSED);

        when(registrationRepository.findByEnvironmentAndSlugAndActiveTrue(
                FormEnvironment.PROD, prodReg.getSlug())).thenReturn(Optional.of(prodReg));
        when(sessionTokenService.parseAndValidate("secret", "tok"))
                .thenReturn(new FormSessionTokenService.ParsedFormSession("exec-prod-v1", "form_step"));
        when(executionRepository.findLegacyByIdAndOrganizationId("exec-prod-v1", "org-1"))
                .thenReturn(Optional.of(pausedV1));
        when(executionRepository.findLegacyById("exec-prod-v1"))
                .thenReturn(Optional.of(completedV1));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 1))
                .thenReturn(Optional.of(v1));
        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-prod-v1")).thenReturn(List.of(pausedTask));

        FormSubmitRequest stepReq = new FormSubmitRequest();
        stepReq.setSessionToken("tok");
        stepReq.setAnswers(Map.of("step_field_v1", "answer"));
        FormSubmitResponse stepResp = service.submitStep("intake", FormEnvironment.PROD, stepReq);

        assertThat(stepResp.getNext().getWorkflowName()).isEqualTo("V1");
        verify(versionRepository).findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 1);
    }

    @Test
    void testRoutesDeniedBeforeLookupOrDispatchWithNoSignedInAuthority() {
        when(testFormAccessGuard.requireOrganization(null, false)).thenThrow(new UnauthorizedException("Sign in required."));
        when(testFormAccessGuard.requireOrganization(null, true)).thenThrow(new UnauthorizedException("Sign in required."));
        FormSubmitRequest request = new FormSubmitRequest();
        assertThrows(UnauthorizedException.class, () -> service.getPublicForm("intake", FormEnvironment.TEST));
        assertThrows(UnauthorizedException.class, () -> service.submitLanding("intake", FormEnvironment.TEST, request));
        assertThrows(UnauthorizedException.class, () -> service.submitStep("intake", FormEnvironment.TEST, request));
        verifyNoInteractions(registrationRepository, definitionRepository, executionService, executionRepository,
                sessionTokenService, submissionStoreService, formStepResponseService);
    }

    @Test
    void signedInMemberCannotReadOrSubmitForeignTestRegistration() {
        HttpServletRequest servletRequest = mock(HttpServletRequest.class);
        when(testFormAccessGuard.requireOrganization(servletRequest, false)).thenReturn("org-1");
        when(testFormAccessGuard.requireOrganization(servletRequest, true)).thenReturn("org-1");
        FormRegistrationEntity reg = new FormRegistrationEntity();
        reg.setOrganizationId("org-2");
        reg.setWorkflowDefinitionId("wf-2");
        reg.setEnvironment(FormEnvironment.TEST);
        reg.setActive(true);
        reg.setSlug(FormSlugUtils.registrationSlug("intake", FormEnvironment.TEST));
        when(registrationRepository.findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.TEST, reg.getSlug()))
                .thenReturn(Optional.of(reg));
        FormSubmitRequest request = new FormSubmitRequest();
        assertThrows(ResourceNotFoundException.class, () -> service.getPublicForm("intake", FormEnvironment.TEST, servletRequest));
        assertThrows(ResourceNotFoundException.class, () -> service.submitLanding("intake", FormEnvironment.TEST, request, servletRequest));
        assertThrows(ResourceNotFoundException.class, () -> service.submitStep("intake", FormEnvironment.TEST, request, servletRequest));
        verifyNoInteractions(definitionRepository, executionService, executionRepository, sessionTokenService,
                submissionStoreService, formStepResponseService);
    }

    private WorkflowDefinition formWorkflow(
            String id, String name, String fieldKey, WorkflowStatus status, Integer publishedVersion) {
        return WorkflowDefinition.builder()
                .id(id)
                .organizationId("org-1")
                .name(name)
                .status(status)
                .publishedVersion(publishedVersion)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.FORM)
                        .form(FormTriggerConfig.builder()
                                .slug("intake")
                                .active(true)
                                .landingPage(schema(fieldKey))
                                .build())
                        .build())
                .build();
    }

    private WorkflowTask formTask(String taskId, String fieldKey) {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId(taskId);
        task.setType(TaskType.FORM);
        task.setParameters(FormTaskParameters.builder().page(schema(fieldKey)).build());
        return task;
    }

    private FormSchema schema(String fieldKey) {
        FormFieldDefinition field = new FormFieldDefinition();
        field.setKey(fieldKey);
        field.setType(FormFieldType.TEXT);
        FormPageDefinition page = new FormPageDefinition();
        page.setPageId("p1");
        page.setFields(List.of(field));
        FormSchema schema = new FormSchema();
        schema.setPages(List.of(page));
        return schema;
    }
}
