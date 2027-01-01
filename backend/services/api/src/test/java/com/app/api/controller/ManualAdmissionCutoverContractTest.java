package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.AuthProperties;
import com.app.api.config.properties.DemoRootAdmissionFixture;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.auth.AuthMode;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.TestNodeRequest;
import com.app.api.exception.ManualAdmissionUnavailableException;
import com.app.api.exception.RootAdmissionUnavailableException;
import com.app.api.dto.form.FormSubmitRequest;
import com.app.api.service.form.FormPublicOrchestrationService;
import com.app.api.service.form.FormSessionTokenService;
import com.app.api.service.form.FormStepResponseService;
import com.app.api.service.form.FormSubmissionStoreService;
import com.app.api.service.form.TestFormAccessGuard;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.UserAuthService;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.common.exception.UnauthorizedException;
import com.app.api.service.poll.*;
import com.app.api.service.webhook.*;
import com.app.common.model.trigger.FormEnvironment;
import com.app.api.schedule.PollScheduleNormalizer;
import com.app.api.schedule.TriggerScheduleRegistrar;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import com.app.api.service.*;
import com.app.api.service.form.FormRegistrationService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.webhook.WebhookOpenModeGuard;
import com.app.api.validation.WorkflowDefinitionValidator;
import com.app.common.constant.ExecutionType;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.AuthSession;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowDefinition;
import com.app.persistence.entity.FormRegistrationEntity;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.messaging.dispatch.ExecutionMessageDispatcherRegistry;
import com.app.persistence.repository.*;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static com.app.api.config.properties.WorkflowApiProperties.ManualAdmissionMode.DURABLE_REQUIRED;
import static com.app.api.config.properties.WorkflowApiProperties.ManualAdmissionMode.LEGACY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Real MVC controllers, advice, and services with isolated repository/transport
 * mocks. This standalone harness does not exercise the session/auth filters.
 */
class ManualAdmissionCutoverContractTest {

    private final WorkflowApiProperties properties = DemoRootAdmissionFixture.properties();
    private final WorkflowExecutionRepository executions = mock(WorkflowExecutionRepository.class);
    private final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);
    private final WorkflowTaskExecutionRepository tasks = mock(WorkflowTaskExecutionRepository.class);
    private final WorkflowVersionRepository versions = mock(WorkflowVersionRepository.class);
    private final ExecutionMessageDispatcherRegistry dispatcher = mock(ExecutionMessageDispatcherRegistry.class);
    private final ExecutionSyncWaiter waiter = mock(ExecutionSyncWaiter.class);
    private final HumanTaskResponseService humanTasks = mock(HumanTaskResponseService.class);
    private final OrganizationAccess organizations = mock(OrganizationAccess.class);
    private final IntegrationRepository integrations = mock(IntegrationRepository.class);
    private final IntegrationInsightsService insights = mock(IntegrationInsightsService.class);
    private final WorkflowVersionSnapshotMapper snapshotMapper = mock(WorkflowVersionSnapshotMapper.class);
    private final WorkflowDefinitionValidator validator = mock(WorkflowDefinitionValidator.class);
    private final TriggerActivationService triggers = mock(TriggerActivationService.class);
    private final FormRegistrationService forms = mock(FormRegistrationService.class);
    private final WebhookOpenModeGuard webhookGuard = mock(WebhookOpenModeGuard.class);
    private final WorkflowAuditService audit = mock(WorkflowAuditService.class);

    private WorkflowExecutionService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = new WorkflowExecutionService(executions, definitions, tasks, versions,
                dispatcher, waiter, humanTasks, properties, organizations);
        var workflowService = new WorkflowDefinitionService(definitions, versions, snapshotMapper,
                validator, triggers, service, executions, organizations, forms, webhookGuard, audit,
                new WorkflowSourceWriteGuard(properties));
        var insightsOperations = new IntegrationInsightsOperationsService(integrations, definitions,
                executions, insights, service, properties, organizations);
        mvc = MockMvcBuilders.standaloneSetup(
                        new WorkflowExecutionController(service, mock(ExecutionStreamService.class)),
                        new WorkflowDefinitionController(workflowService, audit, properties,
                                mock(com.app.api.service.GuardedManualUnpublishService.class)),
                        new IntegrationController(mock(IntegrationService.class), insights, insightsOperations))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearSyntheticContext() {
        AuthContext.clear();
        OrganizationContext.clear();
    }

    @Test
    void durableRequiredManualHttpFailsClosedBeforeLookupsOrDispatch() throws Exception {
        properties.getExecution().setManualAdmissionMode(DURABLE_REQUIRED);

        // No context at all: the denial does not depend on an actor, request
        // idempotency key, or tenant-owned resource accidentally being found.
        mvc.perform(post("/executions/wf-private")
                        .header("Idempotency-Key", "synthetic-request-key")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.errorCode").value("MANUAL_ADMISSION_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Manual execution admission is unavailable."))
                .andExpect(content().string(not(containsString("wf-private"))))
                .andExpect(content().string(not(containsString("synthetic-request-key"))));

        // A synthetic context is not a verified OAuth session. It still cannot
        // bypass the interlock and neither SYNC nor caller headers can select a fallback.
        AuthContext.set(new ObjectId(), "synthetic-session", true);
        OrganizationContext.setOrganizationId("org-a");
        mvc.perform(post("/executions/wf-other")
                        .param("executionType", "SYNC")
                        .header("X-Organization-Id", "org-other")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("MANUAL_ADMISSION_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("org-other"))));
        assertNoExecutionWork();
    }

    @Test
    void testNodeAndManualRetryHttpRefuseBeforeTemporaryDraftOrBatchReads() throws Exception {
        properties.getExecution().setManualAdmissionMode(DURABLE_REQUIRED);
        mvc.perform(post("/workflows/test-node")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetTaskId\":\"task1\",\"draftDefinition\":{}}")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("MANUAL_ADMISSION_UNAVAILABLE"));
        mvc.perform(post("/integrations/int1/insights/retry-failed")
                        .param("workflowDefinitionId", "wf1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("MANUAL_ADMISSION_UNAVAILABLE"));
        assertNoExecutionWork();
        verifyNoInteractions(integrations, insights, snapshotMapper, validator, triggers,
                forms, webhookGuard, audit);
    }

    @Test
    void everyManualOrCallerScopedRootServiceOverloadRefuses() {
        properties.getExecution().setManualAdmissionMode(DURABLE_REQUIRED);
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerExecution("wf", null, ExecutionType.ASYNC));
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerExecution("wf", null, ExecutionType.SYNC, TriggerType.MANUAL));
        // A caller-scoped overload with an explicit background label still refuses.
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerExecution("wf", null, ExecutionType.ASYNC, TriggerType.WEBHOOK, 3));
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerExecutionForOrganization("wf", "org", null,
                        ExecutionType.ASYNC, TriggerType.MANUAL));
        // The existing null source becomes MANUAL; it must not bypass the gate.
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerExecutionForOrganization("wf", "org", null,
                        ExecutionType.ASYNC, null, 3));
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerSyncExecutionWithTimeout("wf", null, TriggerType.WEBHOOK, 1L));
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerSyncExecutionWithTimeoutForOrganization("wf", "org", null,
                        TriggerType.MANUAL, 1L, 3));
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerSyncExecutionWithTimeoutForOrganization("wf", "org", null,
                        null, 1L, null));
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerTestExecution("wf", "task1", null));
        assertNoExecutionWork();
    }

    @Test
    void nullModeFailsClosedWithoutFallback() {
        properties.getExecution().setManualAdmissionMode(null);
        assertThrows(ManualAdmissionUnavailableException.class,
                () -> service.triggerExecution("wf", null, ExecutionType.ASYNC));
        assertNoExecutionWork();
    }

    @Test
    void explicitDemoPreservesExistingManualCreationPath() throws Exception {
        assertThat(properties.getExecution().getManualAdmissionMode()).isEqualTo(LEGACY);
        when(organizations.requireOrganizationId()).thenReturn("org-a");
        when(definitions.findByIdAndOrganizationId("wf", "org-a"))
                .thenReturn(Optional.of(WorkflowDefinition.builder().id("wf").organizationId("org-a").build()));
        when(executions.save(any())).thenAnswer(invocation -> {
            WorkflowExecution root = invocation.getArgument(0);
            root.setId("exec-1");
            return root;
        });
        mvc.perform(post("/executions/wf").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value("exec-1"));
        verify(definitions).findByIdAndOrganizationId("wf", "org-a");
        verify(executions).save(any(WorkflowExecution.class));
        verify(dispatcher).dispatch(ExecutionType.ASYNC, "exec-1");
        verifyNoInteractions(versions, waiter);
    }

    @Test
    void durableRequiredReadAndExplicitBackgroundPathsAreNotChangedByManualGate() throws Exception {
        properties.getExecution().setManualAdmissionMode(DURABLE_REQUIRED);
        WorkflowExecution root = new WorkflowExecution();
        root.setId("exec-read");
        root.setOrganizationId("org-a");
        // Combined QA includes #15 tenant-scoped execution reads.
        when(organizations.requireOrganizationId()).thenReturn("org-a");
        when(executions.findByIdAndOrganizationId("exec-read", "org-a")).thenReturn(Optional.of(root));
        mvc.perform(get("/executions/exec-read").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("exec-read"));
        verify(executions).findByIdAndOrganizationId("exec-read", "org-a");
        verify(executions, never()).findById("exec-read");

        when(definitions.findByIdAndOrganizationId("wf", "org-a"))
                .thenReturn(Optional.of(WorkflowDefinition.builder().id("wf").organizationId("org-a").build()));
        when(executions.save(any())).thenAnswer(invocation -> {
            WorkflowExecution accepted = invocation.getArgument(0);
            accepted.setId("background-1");
            return accepted;
        });
        // This explicitly trusted organization background call is UNCHANGED.
        // Its presence is why this setting is not a global quota enforcement switch.
        var accepted = service.triggerExecutionForOrganization(
                "wf", "org-a", null, ExecutionType.ASYNC, TriggerType.WEBHOOK);
        assertThat(accepted.getId()).isEqualTo("background-1");
        assertThat(accepted.getTriggeredBy()).isEqualTo(TriggerType.WEBHOOK);
        verify(dispatcher).dispatch(ExecutionType.ASYNC, "background-1");
    }

    @Test
    void unknownConfigFailsStartupRatherThanSelectingLegacy() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Binding.class);
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(WorkflowApiProperties.class).getExecution().getManualAdmissionMode())
                    .isEqualTo(LEGACY);
            assertThat(context.getBean(WorkflowApiProperties.class).getExecution().legacyRootIngressAvailable()).isFalse();
        });
        runner.withPropertyValues("workflow.auth.mode=demo", "workflow.api.execution.root-admission-mode=LEGACY")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(WorkflowApiProperties.class).getExecution().legacyRootIngressAvailable()).isTrue();
                });
        runner.withPropertyValues("workflow.auth.mode=oauth", "workflow.api.execution.root-admission-mode=LEGACY")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(WorkflowApiProperties.class).getExecution().legacyRootIngressAvailable()).isFalse();
                });
        assertThat(new WorkflowApiProperties().getExecution().legacyRootIngressAvailable()).isFalse();
        runner.withPropertyValues("workflow.api.execution.manual-admission-mode=DURABLE_REQUIRED")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(WorkflowApiProperties.class).getExecution().getManualAdmissionMode())
                            .isEqualTo(DURABLE_REQUIRED);
                });
        runner.withPropertyValues("workflow.api.execution.root-admission-mode=DURABLE_REQUIRED")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(WorkflowApiProperties.class).getExecution().legacyRootIngressAvailable())
                            .isFalse();
                });
        runner.withPropertyValues("workflow.api.execution.root-admission-mode=DURABLE_ENABLED")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("workflow.api.execution.manual-admission-mode=DURABLE_ENABLED")
                .run(context -> assertThat(context).hasFailed());
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void globalRequiredDeniesEveryApiRootOverloadBeforeWork(boolean oauth) {
        requireDurableAdmission(oauth);
        for (TriggerType source : TriggerType.values()) {
            for (ExecutionType type : ExecutionType.values()) {
                assertThrows(RootAdmissionUnavailableException.class,
                        () -> service.triggerExecutionForOrganization("wf", "org", null, type, source, 3));
            }
            assertThrows(RootAdmissionUnavailableException.class,
                    () -> service.triggerSyncExecutionWithTimeoutForOrganization("wf", "org", null, source, 1L, 3));
            assertThrows(RootAdmissionUnavailableException.class,
                    () -> service.triggerExecution("wf", null, ExecutionType.ASYNC, source, 3));
        }
        assertThrows(RootAdmissionUnavailableException.class,
                () -> service.triggerExecutionForOrganization("wf", "org", null, ExecutionType.ASYNC, null, 3));
        assertThrows(RootAdmissionUnavailableException.class,
                () -> service.triggerTestExecution("wf", "task", null));
        assertThrows(RootAdmissionUnavailableException.class,
                () -> service.triggerSyncExecutionWithTimeout("wf", null, TriggerType.WEBHOOK, 1L));
        assertNoExecutionWork();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void globalRequiredHttpAndTemporaryDraftRetryAreFixedAndNoStore(boolean oauth) throws Exception {
        requireDurableAdmission(oauth);
        mvc.perform(post("/executions/wf-private").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.errorCode").value("ROOT_ADMISSION_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("wf-private"))));
        mvc.perform(post("/workflows/test-node").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetTaskId\":\"task1\",\"draftDefinition\":{}}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("ROOT_ADMISSION_UNAVAILABLE"));
        mvc.perform(post("/integrations/int1/insights/retry-failed").param("workflowDefinitionId", "wf1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("ROOT_ADMISSION_UNAVAILABLE"));
        assertNoExecutionWork();
        verifyNoInteractions(integrations, insights, snapshotMapper, validator, triggers, forms, webhookGuard, audit);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void productionPollReprocessFormLandingAndVerifiedWebhookDenyBeforeConsumption(boolean oauth) {
        requireDurableAdmission(oauth);
        var registrations = mock(TriggerRegistrationService.class);
        var http = mock(PollHttpExecutor.class);
        var parser = mock(PollResponseParser.class);
        var evaluator = mock(PollFilterEvaluator.class);
        var detection = mock(ChangeDetectionEngine.class);
        var metrics = mock(PollMetrics.class);
        var poll = new PollExecutionService(definitions, versions, snapshotMapper,
                registrations, http, parser, evaluator, detection, service, properties, metrics);
        assertThrows(RootAdmissionUnavailableException.class, () -> poll.executePoll("wf"));
        assertThrows(RootAdmissionUnavailableException.class, () -> poll.reprocessItems("wf", null));
        verifyNoInteractions(registrations, http, parser, evaluator, detection, metrics, snapshotMapper);

        var formRegistrations = mock(FormRegistrationRepository.class);
        var tokens = mock(FormSessionTokenService.class);
        var responseService = mock(FormStepResponseService.class);
        var submissions = mock(FormSubmissionStoreService.class);
        var authSessions = mock(AuthSessionService.class);
        var users = mock(UserAuthService.class);
        var memberships = mock(OrganizationMembershipRepository.class);
        var organizationRepository = mock(OrganizationRepository.class);
        var security = new WorkflowSecurityProperties();
        security.setAllowedOrigins(java.util.List.of("https://forms.example.test"));
        var testFormGuard = new TestFormAccessGuard(authSessions, users, memberships, organizationRepository, security);
        var publicForm = new FormPublicOrchestrationService(formRegistrations, definitions, versions,
                snapshotMapper, executions, tasks, service, tokens, responseService, submissions, testFormGuard);
        assertThrows(RootAdmissionUnavailableException.class,
                () -> publicForm.submitLanding("slug", FormEnvironment.PROD, new FormSubmitRequest()));
        // TEST now authenticates before exposing runtime availability; no session cannot resolve a form.
        assertThrows(UnauthorizedException.class,
                () -> publicForm.submitLanding("slug", FormEnvironment.TEST, new FormSubmitRequest()));
        verifyNoInteractions(formRegistrations, tokens, responseService, submissions);

        // A currently authorized TEST actor is also denied before graph or answer processing.
        var request = new MockHttpServletRequest("POST", "/forms/public/test/slug/submit");
        request.addHeader("Origin", "https://forms.example.test");
        var userId = new ObjectId();
        var session = new AuthSession();
        session.setUserId(userId);
        session.setActiveOrganizationId("org");
        var user = new UserAccount();
        user.setId(userId);
        var membership = new OrganizationMembership();
        membership.setUserId(userId);
        membership.setOrganizationId("org");
        membership.setRole(OrganizationRole.MEMBER);
        var testRegistration = new FormRegistrationEntity();
        testRegistration.setSlug("slug-test");
        testRegistration.setOrganizationId("org");
        testRegistration.setWorkflowDefinitionId("wf");
        testRegistration.setEnvironment(FormEnvironment.TEST);
        testRegistration.setActive(true);
        when(authSessions.readSessionTokenFromCookie(request)).thenReturn(Optional.of("fixture"));
        when(authSessions.requireValidSession("fixture")).thenReturn(session);
        when(users.requireUser(session)).thenReturn(user);
        when(organizationRepository.existsById("org")).thenReturn(true);
        when(memberships.findByUserIdAndOrganizationId(userId, "org")).thenReturn(Optional.of(membership));
        when(formRegistrations.findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.TEST, "slug-test"))
                .thenReturn(Optional.of(testRegistration));
        assertThrows(RootAdmissionUnavailableException.class,
                () -> publicForm.submitLanding("slug", FormEnvironment.TEST, new FormSubmitRequest(), request));
        verify(formRegistrations).findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.TEST, "slug-test");
        verifyNoMoreInteractions(formRegistrations);
        verifyNoInteractions(tokens, responseService, submissions);

        var dedup = mock(WebhookEventDedupService.class);
        var mapper = mock(WebhookPayloadMapper.class);
        var webhookRegistrations = mock(TriggerRegistrationRepository.class);
        var webhookLogs = mock(TriggerWebhookLogRepository.class);
        var urlBuilder = mock(WebhookUrlBuilder.class);
        var webhook = new WebhookInboundExecutionService(service, dedup, mapper, webhookRegistrations,
                webhookLogs, urlBuilder);
        var verified = WebhookInboundResolver.ResolvedWebhookInbound.builder()
                .triggerType(TriggerType.WEBHOOK)
                .inbound(WebhookInboundConfig.builder().verificationMode(WebhookVerificationMode.HMAC_SHA256).build())
                .build();
        assertThrows(RootAdmissionUnavailableException.class, () -> webhook.processInbound(verified, new byte[0]));
        verifyNoInteractions(dedup, mapper, webhookRegistrations, webhookLogs, urlBuilder);
        assertNoExecutionWork();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void globalRequiredSchedulerTicksSkipBeforeLookupsLocksOrPollFetch(boolean oauth) {
        requireDurableAdmission(oauth);
        var lock = mock(LockingTaskExecutor.class);
        var registrar = mock(TriggerScheduleRegistrar.class);
        var normalizer = mock(PollScheduleNormalizer.class);
        var registrations = mock(TriggerRegistrationService.class);
        var poll = mock(PollExecutionService.class);
        var scheduler = new WorkflowSchedulerService(definitions, versions, snapshotMapper, service,
                lock, properties, registrar, normalizer, registrations, poll);
        try {
            ReflectionTestUtils.invokeMethod(scheduler, "triggerWorkflow", "wf");
            ReflectionTestUtils.invokeMethod(scheduler, "executePollTick", "wf");
        } finally {
            scheduler.shutdown();
        }
        verifyNoInteractions(lock, registrar, normalizer, registrations, poll, snapshotMapper);
        assertNoExecutionWork();
    }

    private void requireDurableAdmission(boolean oauth) {
        if (oauth) {
            DemoRootAdmissionFixture.useMode(properties, AuthMode.OAUTH);
            // Even an explicit legacy setting cannot authorize a secure deployment.
            properties.getExecution().setRootAdmissionMode(WorkflowApiProperties.RootAdmissionMode.LEGACY);
        } else {
            properties.getExecution().setRootAdmissionMode(WorkflowApiProperties.RootAdmissionMode.DURABLE_REQUIRED);
        }
        assertThat(properties.getExecution().legacyRootIngressAvailable()).isFalse();
    }

    @Test
    void nullAndUnknownAuthenticationModeCannotAuthorizeLegacyAdmission() {
        DemoRootAdmissionFixture.useMode(properties, null);
        assertThat(properties.getExecution().legacyRootIngressAvailable()).isFalse();
        assertThrows(RootAdmissionUnavailableException.class,
                () -> service.triggerExecution("wf", null, ExecutionType.ASYNC));
        assertNoExecutionWork();
    }

    @Test
    void mcpInvocationRefusesBeforeArgumentConversionForOAuth() {
        requireDurableAdmission(true);
        var invocation = new com.app.api.service.mcp.McpToolInvocationService(service, properties);
        assertThrows(RootAdmissionUnavailableException.class, () -> invocation.invoke(null, null));
        assertNoExecutionWork();
    }

    @Test
    void globalRequiredPreservesReadAndExistingContinuationAndNullModeDenies() throws Exception {
        properties.getExecution().setRootAdmissionMode(null);
        assertThrows(RootAdmissionUnavailableException.class,
                () -> service.triggerExecutionForOrganization("wf", "org", null, ExecutionType.ASYNC, TriggerType.POLL));
        assertNoExecutionWork();
        properties.getExecution().setRootAdmissionMode(WorkflowApiProperties.RootAdmissionMode.DURABLE_REQUIRED);
        WorkflowExecution root = new WorkflowExecution();
        root.setId("exec-read");
        root.setOrganizationId("org-a");
        root.setStatus(com.app.common.constant.WorkflowExecutionStatus.PAUSED);
        root.setCurrentTaskId("task");
        root.setExecutionType(ExecutionType.ASYNC);
        when(organizations.requireOrganizationId()).thenReturn("org-a");
        when(executions.findByIdAndOrganizationId("exec-read", "org-a")).thenReturn(Optional.of(root));
        mvc.perform(get("/executions/exec-read")).andExpect(status().isOk());
        when(executions.findLegacyByIdAndOrganizationId("exec-read", "org-a")).thenReturn(Optional.of(root));
        when(executions.queueLegacyContinuation("exec-read", "org-a", "task")).thenReturn(1L);
        var task = new com.app.common.entity.WorkflowTaskExecution();
        task.setId("attempt");
        task.setWorkflowExecutionId("exec-read");
        task.setTaskDefinitionId("task");
        task.setTaskType("FORM");
        task.setStatus(com.app.common.constant.TaskExecutionStatus.COMPLETED);
        when(tasks.findById("attempt")).thenReturn(Optional.of(task));
        service.resumeAfterFormStep("exec-read", "attempt");
        verify(executions).queueLegacyContinuation("exec-read", "org-a", "task");
        verify(executions, never()).save(any());
        verify(dispatcher).dispatch(ExecutionType.ASYNC, "exec-read");
    }

    private void assertNoExecutionWork() {
        verifyNoInteractions(organizations, definitions, versions, executions, tasks, dispatcher, waiter, humanTasks);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({WorkflowApiProperties.class, AuthProperties.class})
    static class Binding {
    }
}
