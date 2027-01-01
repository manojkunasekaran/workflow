package com.app.api.audit;

import com.app.api.config.AuthProperties;
import com.app.api.context.SessionOrganizationContextFilter;
import com.app.api.controller.WorkflowAuditController;
import com.app.api.controller.WorkflowExecutionController;
import com.app.api.service.ExecutionStreamService;
import com.app.api.service.WorkflowAuditService;
import com.app.api.service.WorkflowExecutionService;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.api.service.auth.UserAuthService;
import com.app.common.auth.AuthMode;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowExecution;
import com.app.persistence.admission.CanonicalRequestAuditStore.Result;
import com.app.persistence.admission.CanonicalRequestAuditStore.Route;
import com.app.persistence.repository.OrganizationRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SensitiveRequestAuditInterceptorMvcTest {
    private static final ObjectId ACTOR = new ObjectId();
    private static final String ORG = "tenant-alpha";
    private static final String DIGEST = "a".repeat(64);
    private final AuthProperties auth = new AuthProperties();
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final UserAuthService users = mock(UserAuthService.class);
    private final OrganizationMembershipService membership = mock(OrganizationMembershipService.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final WorkflowExecutionService executions = mock(WorkflowExecutionService.class);
    private final ExecutionStreamService streams = mock(ExecutionStreamService.class);
    private final WorkflowAuditService audits = mock(WorkflowAuditService.class);
    private final SensitiveRequestAuditInterceptor.Writer writer = mock(SensitiveRequestAuditInterceptor.Writer.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var session = new AuthSession();
        session.setId(DIGEST);
        session.setUserId(ACTOR);
        session.setActiveOrganizationId(ORG);
        var user = new UserAccount();
        user.setId(ACTOR);
        when(sessions.readSessionTokenFromCookie(any())).thenReturn(Optional.of("fixture-cookie-token"));
        when(sessions.requireValidSession("fixture-cookie-token")).thenReturn(session);
        when(users.requireUser(session)).thenReturn(user);
        when(organizations.existsById(ORG)).thenReturn(true);
        when(writer.record(any(), any(), anyString(), anyString())).thenReturn(Result.COMMITTED);
        when(executions.getAllExecutions(any())).thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));
        when(executions.getExecutionById(anyString())).thenReturn(new WorkflowExecution());
        when(executions.getTaskExecutions(anyString())).thenReturn(List.of());
        when(audits.getOrganizationAudits(any(), any(), any(), any(), any(), any())).thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));
        mvc = MockMvcBuilders.standaloneSetup(new WorkflowExecutionController(executions, streams),
                        new WorkflowAuditController(audits))
                .addFilters(new SessionOrganizationContextFilter(sessions, users, membership, organizations))
                .addInterceptors(new SensitiveRequestAuditInterceptor(auth, writer))
                .setCustomArgumentResolvers(new PageableHandlerMethodArgumentResolver()).build();
    }

    @Test
    void actualMatchedDetailHandlerOnlyRunsAfterJournalAndDoesNotPassPathOrQueryToWriter() throws Exception {
        AtomicBoolean persisted = new AtomicBoolean();
        when(writer.record(Route.EXECUTION_DETAIL, ACTOR, ORG, DIGEST)).thenAnswer(invocation -> {
            persisted.set(true);
            return Result.COMMITTED;
        });
        when(executions.getExecutionById("foreign-looking")).thenAnswer(invocation -> {
            assertTrue(persisted.get());
            return new WorkflowExecution();
        });
        mvc.perform(get("/executions/foreign-looking?secret=do-not-record"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        verify(writer).record(Route.EXECUTION_DETAIL, ACTOR, ORG, DIGEST);
        verify(executions).getExecutionById("foreign-looking");
        verifyNoMoreInteractions(writer);
    }

    @Test
    void matrixPathAndHeadCannotBypassMatchedMethodAndFailuresDoNotRead() throws Exception {
        when(writer.record(Route.EXECUTION_DETAIL, ACTOR, ORG, DIGEST)).thenReturn(Result.RECONCILIATION_REQUIRED);
        mvc.perform(get("/executions/id;credential=do-not-record"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"message\":\"Request temporarily unavailable.\"}"));
        mvc.perform(head("/executions/id"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
        verify(writer, times(2)).record(Route.EXECUTION_DETAIL, ACTOR, ORG, DIGEST);
        verifyNoInteractions(executions, streams);
    }

    @Test
    void streamCannotSubscribeBeforeCanonicalCommitAndUnavailableAuditDoesNotReadHistory() throws Exception {
        when(writer.record(Route.EXECUTION_STREAM, ACTOR, ORG, DIGEST)).thenReturn(Result.UNAVAILABLE);
        when(writer.record(Route.EXECUTION_HISTORY, ACTOR, ORG, DIGEST)).thenReturn(Result.UNAVAILABLE);
        mvc.perform(get("/executions/id/stream")).andExpect(status().isServiceUnavailable());
        mvc.perform(get("/executions")).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(executions, streams);
        verify(writer).record(Route.EXECUTION_STREAM, ACTOR, ORG, DIGEST);
        verify(writer).record(Route.EXECUTION_HISTORY, ACTOR, ORG, DIGEST);
    }

    @Test
    void taskDetailsAndOrganizationAuditListHaveDistinctClosedRouteIdentities() throws Exception {
        mvc.perform(get("/executions/sample/tasks")).andExpect(status().isOk());
        mvc.perform(get("/audits?actor=not-an-audit-field")).andExpect(status().isOk());
        verify(writer).record(Route.EXECUTION_TASKS, ACTOR, ORG, DIGEST);
        verify(writer).record(Route.ORGANIZATION_AUDIT_LIST, ACTOR, ORG, DIGEST);
        verifyNoMoreInteractions(writer);
    }

    @Test
    void recheckedSessionDenialStopsHandlerAndExplicitDemoModeHasNoProductionAuditClaim() throws Exception {
        when(writer.record(Route.EXECUTION_DETAIL, ACTOR, ORG, DIGEST)).thenReturn(Result.DENIED);
        mvc.perform(get("/executions/id")).andExpect(status().isUnauthorized());
        verifyNoInteractions(executions);
        auth.setMode(AuthMode.DEMO);
        mvc.perform(get("/executions/id")).andExpect(status().isOk());
        verify(writer).record(Route.EXECUTION_DETAIL, ACTOR, ORG, DIGEST);
        verifyNoMoreInteractions(writer);
        verify(executions).getExecutionById("id");
    }

    @Test
    void oneCommittedHandoffCoversOnlyItsOwnInternalSseRedispatch() throws Exception {
        var emitter = new SseEmitter(5_000L);
        var run = new WorkflowExecution();
        run.setId("id");
        when(executions.getExecutionById("id")).thenReturn(run);
        when(streams.subscribe("id")).thenReturn(emitter);
        var started = mvc.perform(get("/executions/id/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
        emitter.complete();
        mvc.perform(asyncDispatch(started)).andExpect(status().isOk());
        verify(writer).record(Route.EXECUTION_STREAM, ACTOR, ORG, DIGEST);
        verifyNoMoreInteractions(writer);
        verify(streams).subscribe("id");
    }

    @Test
    void humanResponseDoesNotInvokeHandlerWithoutCommittedAudit() throws Exception {
        when(writer.record(Route.HUMAN_TASK_RESPONSE, ACTOR, ORG, DIGEST)).thenReturn(Result.UNAVAILABLE);
        mvc.perform(post("/executions/id/tasks/task/respond").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actionId\":\"approve\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
        verify(writer).record(Route.HUMAN_TASK_RESPONSE, ACTOR, ORG, DIGEST);
        verifyNoInteractions(executions, streams);
    }

    @Test
    void missingSessionCannotReachAuditOrHandler() throws Exception {
        when(sessions.readSessionTokenFromCookie(any())).thenReturn(Optional.empty());
        mvc.perform(get("/executions/id")).andExpect(status().isUnauthorized());
        verifyNoInteractions(writer, executions, streams);
    }
}
