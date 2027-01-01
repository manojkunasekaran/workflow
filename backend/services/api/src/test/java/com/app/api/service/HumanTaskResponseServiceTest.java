package com.app.api.service;

import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.HumanTaskResponse;
import com.app.api.dto.HumanTaskResponseReceipt;
import com.app.common.auth.OrganizationRole;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.AuthSession;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import com.app.common.model.task.HumanTaskAction;
import com.app.common.model.task.HumanTaskOutcome;
import com.app.common.model.task.execution.HumanTaskExecutionData;
import com.app.persistence.repository.AuthSessionRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class HumanTaskResponseServiceTest {
    private final ObjectId actor = new ObjectId();
    private final String digest = "a".repeat(64);
    private final String org = "tenant-a";
    private final WorkflowTaskExecutionRepository tasks = mock(WorkflowTaskExecutionRepository.class);
    private final AuthSessionRepository sessions = mock(AuthSessionRepository.class);
    private final OrganizationMembershipRepository members = mock(OrganizationMembershipRepository.class);
    private final HumanTaskResponseService service = new HumanTaskResponseService(tasks, sessions, members);
    private final WorkflowExecution run = new WorkflowExecution();
    private final WorkflowTaskExecution task = new WorkflowTaskExecution();
    private final AuthSession session = new AuthSession();
    private HumanTaskExecutionData data;

    @BeforeEach void setup() {
        AuthContext.set(actor, digest, true); // platform operator flag is deliberately not authority
        OrganizationContext.setOrganizationId(org);
        session.setId(digest);
        session.setUserId(actor);
        session.setActiveOrganizationId(org);
        session.setExpiresAt(Instant.now().plusSeconds(60));
        when(sessions.findById(digest)).thenReturn(Optional.of(session));
        var membership = new OrganizationMembership();
        membership.setUserId(actor);
        membership.setOrganizationId(org);
        membership.setRole(OrganizationRole.MEMBER);
        when(members.findByUserIdAndOrganizationId(actor, org)).thenReturn(Optional.of(membership));
        run.setId("run"); run.setOrganizationId(org); run.setWorkflowDefinitionId("wf");
        run.setCurrentTaskId("approval"); run.setStatus(WorkflowExecutionStatus.PAUSED);
        task.setId("attempt"); task.setWorkflowExecutionId("run"); task.setWorkflowDefinitionId("wf");
        task.setTaskDefinitionId("approval"); task.setTaskType("HUMAN_TASK"); task.setStatus(TaskExecutionStatus.PAUSED);
        var action = new HumanTaskAction();
        action.setId("approve"); action.setOutcome(HumanTaskOutcome.APPROVED);
        data = HumanTaskExecutionData.builder().responsePolicyVersion(1).assignee(actor.toHexString())
                .availableActions(List.of(action)).build();
        task.setExecutionData(data);
        when(tasks.findById("attempt")).thenReturn(Optional.of(task));
        when(tasks.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @AfterEach void clear() { AuthContext.clear(); OrganizationContext.clear(); }

    private static HumanTaskResponse decision() {
        var request = new HumanTaskResponse();
        request.setActionId("approve");
        return request;
    }

    @Test void onlyVerifiedActorIsPersistedAndReceiptIsBounded() {
        var result = service.recordResponse(service.requireActor(org), run, "attempt", decision());
        assertEquals(actor.toHexString(), data.getRespondedBy());
        assertEquals(TaskExecutionStatus.COMPLETED, result.getStatus());
        assertEquals(HumanTaskOutcome.APPROVED, data.getCurrentOutcome());
        assertTrue(data.getFormData().isEmpty());
        var receipt = HumanTaskResponseReceipt.from(result);
        assertEquals("approve", receipt.actionId());
        assertEquals(actor.toHexString(), receipt.respondedBy());
        assertNotNull(receipt.respondedAt());
        verify(tasks).save(task);
    }

    @Test void staleSessionAndPlatformWithoutMembershipCannotReachTasks() {
        session.setActiveOrganizationId("tenant-b");
        assertThrows(UnauthorizedException.class, () -> service.requireActor(org));
        session.setActiveOrganizationId(org);
        when(members.findByUserIdAndOrganizationId(actor, org)).thenReturn(Optional.empty());
        assertThrows(AccessDeniedException.class, () -> service.requireActor(org));
        verifyNoInteractions(tasks);
    }

    @Test void foreignTaskAndDifferentAssignedMemberAreDeniedWithoutSave() {
        var verified = service.requireActor(org);
        task.setWorkflowExecutionId("foreign-run");
        assertThrows(ResourceNotFoundException.class, () -> service.recordResponse(verified, run, "attempt", decision()));
        task.setWorkflowExecutionId("run");
        data.setAssignee(new ObjectId().toHexString());
        assertThrows(AccessDeniedException.class, () -> service.recordResponse(verified, run, "attempt", decision()));
        verify(tasks, never()).save(any());
        assertNull(data.getRespondedBy());
    }

    @Test void nonemptyPayloadAndHistoricalPauseFailClosed() {
        var verified = service.requireActor(org);
        var submitted = decision();
        submitted.setFormData(Map.of("secret", "do-not-store"));
        assertThrows(ValidationException.class, () -> service.recordResponse(verified, run, "attempt", submitted));
        verify(tasks, never()).findById(any());
        data.setResponsePolicyVersion(null);
        assertThrows(ValidationException.class, () -> service.recordResponse(verified, run, "attempt", decision()));
        verify(tasks, never()).save(any());
        assertNull(data.getRespondedBy());
    }
}
