package com.app.api.service;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.AuthProperties;
import com.app.api.service.auth.UserAuthService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.auth.SignInMethod;
import com.app.common.entity.UserAccount;
import com.app.persistence.repository.OrganizationRepository;
import com.app.persistence.repository.UserAccountRepository;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.HumanTaskResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.auth.OrganizationRole;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.AuthSession;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.task.HumanTaskAction;
import com.app.common.model.task.HumanTaskOutcome;
import com.app.common.model.task.execution.HumanTaskExecutionData;
import com.app.messaging.dispatch.ExecutionMessageDispatcherRegistry;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.AuthSessionRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WorkflowContinuationOwnershipTest {
    @Mock private WorkflowExecutionRepository roots;
    @Mock private WorkflowDefinitionRepository definitions;
    @Mock private WorkflowTaskExecutionRepository tasks;
    @Mock private WorkflowVersionRepository versions;
    @Mock private ExecutionMessageDispatcherRegistry dispatcher;
    @Mock private ExecutionSyncWaiter waiter;
    @Mock private OrganizationAccess organizationAccess;
    @Mock private AuthSessionRepository sessions;
    @Mock private OrganizationMembershipRepository memberships;
    @Mock private UserAccountRepository accounts;
    private static final String EPOCH = "00000000-0000-0000-0000-000000000001";

    private final ObjectId actor = new ObjectId();
    private static final String SESSION = "a".repeat(64);

    private WorkflowExecutionService service;

    @BeforeEach
    void setUp() {
        // Use the real response service and central current-grant validator.
        var auth = new AuthProperties();
        auth.getOauth().setClientId("synthetic-client");
        auth.getOauth().setClientSecret("synthetic-secret");
        var users = new UserAuthService(accounts, mock(OrganizationRepository.class),
                mock(OrganizationMembershipService.class), auth, mock(WorkflowSourceWriteGuard.class), sessions, java.util.Optional.empty());
        service = new WorkflowExecutionService(roots, definitions, tasks, versions,
                dispatcher, waiter, new HumanTaskResponseService(tasks, sessions, users, memberships),
                new WorkflowApiProperties(), organizationAccess);
    }

    @AfterEach
    void clearContext() {
        AuthContext.clear();
        OrganizationContext.clear();
    }

    private void prepareHumanAuthority() {
        AuthContext.set(actor, SESSION, false);
        OrganizationContext.setOrganizationId("org");
        when(organizationAccess.requireOrganizationId()).thenReturn("org");
        var session = new AuthSession();
        session.setId(SESSION);
        session.setUserId(actor);
        session.setActiveOrganizationId("org");
        session.setExpiresAt(Instant.now().plusSeconds(120));
        session.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        session.setAuthenticationGrantEpoch(EPOCH);
        var user = new UserAccount();
        user.setId(actor);
        user.setSignInMethod(SignInMethod.OAUTH);
        user.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        user.setAuthenticationGrantEpoch(EPOCH);
        when(accounts.findById(actor)).thenReturn(Optional.of(user));
        when(sessions.findById(SESSION)).thenReturn(Optional.of(session));
        var member = new OrganizationMembership();
        member.setUserId(actor);
        member.setOrganizationId("org");
        member.setRole(OrganizationRole.MEMBER);
        when(memberships.findByUserIdAndOrganizationId(actor, "org")).thenReturn(Optional.of(member));
    }

    @Test
    void formResumeRejectsCompletedTaskFromAnotherRootEvenWithSameNodeId() {
        when(organizationAccess.requireOrganizationId()).thenReturn("org");
        WorkflowExecution root = pausedRoot("form-node");
        WorkflowTaskExecution task = task("different-root", "form-node", "FORM", TaskExecutionStatus.COMPLETED);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));

        assertThrows(ResourceNotFoundException.class, () -> service.resumeAfterFormStep("root", "task"));
        assertNoWrites(root, WorkflowExecutionStatus.PAUSED);
    }

    @Test
    void formResumeRejectsForeignOrNonLegacyRootBeforeLookingUpTask() {
        when(organizationAccess.requireOrganizationId()).thenReturn("org");
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.resumeAfterFormStep("root", "task"));
        verifyNoInteractions(tasks, dispatcher);
        verify(roots, never()).findById(any());
        verify(roots, never()).queueLegacyContinuation(any(), any(), any());
    }

    @Test
    void formResumeDoesNotDispatchWhenScopedLegacyContinuationCompareAndSetLoses() {
        WorkflowExecution root = pausedRoot("form-node");
        WorkflowTaskExecution task = task("root", "form-node", "FORM", TaskExecutionStatus.COMPLETED);
        when(organizationAccess.requireOrganizationId()).thenReturn("org");
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));
        when(roots.queueLegacyContinuation("root", "org", "form-node")).thenReturn(0L);

        assertThrows(ValidationException.class, () -> service.resumeAfterFormStep("root", "task"));
        assertNoWrites(root, WorkflowExecutionStatus.PAUSED);
    }

    @Test
    void formResumeRejectsSameRootDifferentNode() {
        when(organizationAccess.requireOrganizationId()).thenReturn("org");
        WorkflowExecution root = pausedRoot("form-node");
        WorkflowTaskExecution task = task("root", "old-node", "FORM", TaskExecutionStatus.COMPLETED);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));

        assertThrows(ValidationException.class, () -> service.resumeAfterFormStep("root", "task"));
        assertNoWrites(root, WorkflowExecutionStatus.PAUSED);
    }

    @Test
    void formResumeQueuesOnlyCompletedCurrentTask() {
        when(organizationAccess.requireOrganizationId()).thenReturn("org");
        WorkflowExecution root = pausedRoot("form-node");
        WorkflowTaskExecution task = task("root", "form-node", "FORM", TaskExecutionStatus.COMPLETED);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));

        when(roots.queueLegacyContinuation("root", "org", "form-node")).thenReturn(1L);
        service.resumeAfterFormStep("root", "task");
        verify(organizationAccess).requireOrganizationId();
        verify(organizationAccess).assertSameOrganization("org");
        verify(roots).queueLegacyContinuation("root", "org", "form-node");
        verify(roots, never()).save(any());
        verify(dispatcher).dispatch(ExecutionType.ASYNC, "root");
        verify(tasks, never()).save(any());
        assertThat(root.getStatus()).isEqualTo(WorkflowExecutionStatus.QUEUED);
        assertThat(root.getEndTime()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = WorkflowExecutionStatus.class, names = "PAUSED", mode = EnumSource.Mode.EXCLUDE)
    void humanResponseRejectsNonPausedRootBeforeReadingOrWritingTask(WorkflowExecutionStatus status) {
        prepareHumanAuthority();
        WorkflowExecution root = pausedRoot("human-node");
        root.setStatus(status);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));

        assertThrows(ValidationException.class,
                () -> service.respondToHumanTask("root", "task", response()));
        verifyNoInteractions(tasks);
        assertNoWrites(root, status);
    }

    @ParameterizedTest
    @EnumSource(HumanTaskOutcome.class)
    void humanResponseRejectsSameRootWrongCurrentNodeWithoutMutatingData(HumanTaskOutcome outcome) {
        prepareHumanAuthority();
        WorkflowExecution root = pausedRoot("new-node");
        WorkflowTaskExecution task = humanTask("root", "old-node", outcome);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));

        assertThrows(ResourceNotFoundException.class,
                () -> service.respondToHumanTask("root", "task", response()));
        assertNoWrites(root, WorkflowExecutionStatus.PAUSED);
        assertUnanswered(task);
    }

    @Test
    void humanResponseRejectsForeignRootWithoutMutatingData() {
        prepareHumanAuthority();
        WorkflowExecution root = pausedRoot("human-node");
        WorkflowTaskExecution task = humanTask("other-root", "human-node", HumanTaskOutcome.APPROVED);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));

        assertThrows(ResourceNotFoundException.class,
                () -> service.respondToHumanTask("root", "task", response()));
        assertNoWrites(root, WorkflowExecutionStatus.PAUSED);
        assertUnanswered(task);
    }

    @Test
    void humanResponseRejectsMissingCurrentNodeWithoutMutatingData() {
        prepareHumanAuthority();
        WorkflowExecution root = pausedRoot(null);
        WorkflowTaskExecution task = humanTask("root", "human-node", HumanTaskOutcome.APPROVED);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));

        assertThrows(ValidationException.class,
                () -> service.respondToHumanTask("root", "task", response()));
        verifyNoInteractions(tasks);
        assertNoWrites(root, WorkflowExecutionStatus.PAUSED);
        assertUnanswered(task);
    }

    @ParameterizedTest
    @EnumSource(HumanTaskOutcome.class)
    void validHumanResponsePreservesPendingAndTerminalBehavior(HumanTaskOutcome outcome) {
        prepareHumanAuthority();
        WorkflowExecution root = pausedRoot("human-node");
        WorkflowTaskExecution task = humanTask("root", "human-node", outcome);
        when(roots.findLegacyByIdAndOrganizationId("root", "org")).thenReturn(Optional.of(root));
        when(tasks.findById("task")).thenReturn(Optional.of(task));
        when(tasks.save(task)).thenReturn(task);
        if (outcome != HumanTaskOutcome.PENDING) {
            when(roots.queueLegacyContinuation("root", "org", "human-node")).thenReturn(1L);
        }

        assertThat(service.respondToHumanTask("root", "task", response())).isSameAs(task);
        verify(organizationAccess).requireOrganizationId();
        verify(sessions).findById(SESSION);
        verify(memberships).findByUserIdAndOrganizationId(actor, "org");
        verify(tasks).save(task);
        HumanTaskExecutionData data = (HumanTaskExecutionData) task.getExecutionData();
        assertThat(data.getCurrentOutcome()).isEqualTo(outcome);
        assertThat(data.getActionTaken()).isEqualTo("action");
        assertThat(data.getFormData()).isEmpty();
        assertThat(data.getRespondedBy()).isEqualTo(actor.toHexString());
        assertThat(data.getRespondedAt()).isNotNull();
        if (outcome == HumanTaskOutcome.PENDING) {
            assertThat(task.getStatus()).isEqualTo(TaskExecutionStatus.PAUSED);
            assertThat(root.getStatus()).isEqualTo(WorkflowExecutionStatus.PAUSED);
            verify(roots, never()).save(any());
            verifyNoInteractions(dispatcher);
        } else {
            assertThat(task.getStatus()).isEqualTo(outcome == HumanTaskOutcome.APPROVED
                    ? TaskExecutionStatus.COMPLETED : TaskExecutionStatus.FAILED);
            assertThat(root.getStatus()).isEqualTo(WorkflowExecutionStatus.QUEUED);
            assertThat(root.getEndTime()).isNull();
            var order = inOrder(tasks, roots, dispatcher);
            order.verify(tasks).save(task);
            order.verify(roots).queueLegacyContinuation("root", "org", "human-node");
            verify(roots, never()).save(any());
            order.verify(dispatcher).dispatch(ExecutionType.ASYNC, "root");
        }
    }

    private void assertNoWrites(WorkflowExecution root, WorkflowExecutionStatus expected) {
        assertThat(root.getStatus()).isEqualTo(expected);
        verify(tasks, never()).save(any());
        verify(roots, never()).save(any());
        verifyNoInteractions(dispatcher);
    }

    private static void assertUnanswered(WorkflowTaskExecution task) {
        HumanTaskExecutionData data = (HumanTaskExecutionData) task.getExecutionData();
        assertThat(task.getStatus()).isEqualTo(TaskExecutionStatus.PAUSED);
        assertThat(data.getActionTaken()).isNull();
        assertThat(data.getCurrentOutcome()).isNull();
        assertThat(data.getFormData()).isEmpty();
        assertThat(data.getRespondedAt()).isNull();
        assertThat(data.getRespondedBy()).isNull();
    }

    private static WorkflowExecution pausedRoot(String nodeId) {
        WorkflowExecution root = new WorkflowExecution();
        root.setId("root");
        root.setOrganizationId("org");
        root.setWorkflowDefinitionId("workflow");
        root.setCurrentTaskId(nodeId);
        root.setExecutionType(ExecutionType.ASYNC);
        root.setStatus(WorkflowExecutionStatus.PAUSED);
        root.setEndTime(Instant.EPOCH);
        return root;
    }

    private static WorkflowTaskExecution task(String rootId, String nodeId, String type, TaskExecutionStatus status) {
        WorkflowTaskExecution task = new WorkflowTaskExecution();
        task.setId("task");
        task.setWorkflowExecutionId(rootId);
        task.setWorkflowDefinitionId("workflow");
        task.setTaskDefinitionId(nodeId);
        task.setTaskType(type);
        task.setStatus(status);
        return task;
    }

    private static WorkflowTaskExecution humanTask(String rootId, String nodeId, HumanTaskOutcome outcome) {
        WorkflowTaskExecution task = task(rootId, nodeId, "HUMAN_TASK", TaskExecutionStatus.PAUSED);
        HumanTaskAction action = new HumanTaskAction();
        action.setId("action");
        action.setOutcome(outcome);
        task.setExecutionData(HumanTaskExecutionData.builder().responsePolicyVersion(1).availableActions(List.of(action)).build());
        return task;
    }

    private static HumanTaskResponse response() {
        HumanTaskResponse response = new HumanTaskResponse();
        response.setActionId("action");
        return response;
    }
}
