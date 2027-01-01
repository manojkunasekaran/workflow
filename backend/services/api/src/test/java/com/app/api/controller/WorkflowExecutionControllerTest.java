package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.service.ExecutionStreamService;
import com.app.api.service.WorkflowExecutionService;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.ExecutionListSummary;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.execution.events.ExecutionEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.MediaType;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;

import java.util.List;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WorkflowExecutionControllerTest {

    private WorkflowExecutionService executionService;
    private ExecutionStreamService streamService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        executionService = mock(WorkflowExecutionService.class);
        streamService = mock(ExecutionStreamService.class);
        mvc = MockMvcBuilders.standaloneSetup(new WorkflowExecutionController(executionService, streamService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new PageableHandlerMethodArgumentResolver())
                .build();
    }

    @Test
    void historySerializesOnlySummaryWithoutRawExecutionFields() throws Exception {
        var row = new ExecutionListSummary("exec-summary", "workflow-1", "workflow-1", 1, null,
                WorkflowExecutionStatus.QUEUED, null, null, null, null, List.of());
        when(executionService.getAllExecutions(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));
        mvc.perform(get("/executions").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.content[0].id").value("exec-summary"))
                .andExpect(jsonPath("$.content[0].status").value("QUEUED"))
                .andExpect(jsonPath("$.content[0].triggerInputs").doesNotExist())
                .andExpect(jsonPath("$.content[0].taskOutputs").doesNotExist())
                .andExpect(jsonPath("$.content[0].organizationId").doesNotExist());
        verifyNoInteractions(streamService);
    }

    @Test
    void stream_missingOrForeignExecutionDoesNotSubscribe() throws Exception {
        when(executionService.getExecutionById("missing"))
                .thenThrow(new ResourceNotFoundException("WorkflowExecution", "missing"));
        when(executionService.getExecutionById("foreign"))
                .thenThrow(new ResourceNotFoundException("WorkflowExecution", "foreign"));

        for (String id : new String[]{"missing", "foreign"}) {
            mvc.perform(get("/executions/{id}/stream", id).accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isNotFound())
                    .andExpect(request().asyncNotStarted())
                    .andExpect(content().string(""));
        }
        verifyNoInteractions(streamService);
    }

    @Test
    void stream_rejectedAuthorizationDoesNotSubscribe() {
        when(executionService.getExecutionById("private"))
                .thenThrow(new UnauthorizedException("Sign in required"));
        // The production authentication filter rejects missing/invalid sessions before the controller.
        // This direct invocation verifies the controller also never attaches a listener if the service rejects access.
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        new WorkflowExecutionController(executionService, streamService).stream("private"))
                .isInstanceOf(UnauthorizedException.class);
        verifyNoInteractions(streamService);
    }

    @Test
    void stream_authorizesBeforeSubscriptionAndUsesFreshSnapshot() throws Exception {
        WorkflowExecution initial = execution("exec", WorkflowExecutionStatus.QUEUED);
        WorkflowExecution latest = execution("exec", WorkflowExecutionStatus.RUNNING);
        latest.setCurrentTaskId("task-1");
        SseEmitter emitter = new SseEmitter();
        when(executionService.getExecutionById("exec")).thenReturn(initial, latest);
        when(streamService.subscribe("exec")).thenReturn(emitter);

        mvc.perform(get("/executions/exec/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted());

        InOrder inOrder = inOrder(executionService, streamService);
        inOrder.verify(executionService).getExecutionById("exec");
        inOrder.verify(streamService).subscribe("exec");
        inOrder.verify(executionService).getExecutionById("exec");
        ArgumentCaptor<ExecutionEvent> event = ArgumentCaptor.forClass(ExecutionEvent.class);
        inOrder.verify(streamService).sendSnapshot(eq(emitter), event.capture());
        assertThat(event.getValue().status()).isEqualTo("RUNNING");
        assertThat(event.getValue().currentTaskId()).isEqualTo("task-1");
        emitter.complete();
    }

    @Test
    void stream_disappearingExecutionDiscardsSubscription() throws Exception {
        SseEmitter emitter = new SseEmitter();
        when(executionService.getExecutionById("exec"))
                .thenReturn(execution("exec", WorkflowExecutionStatus.QUEUED))
                .thenThrow(new ResourceNotFoundException("WorkflowExecution", "exec"));
        when(streamService.subscribe("exec")).thenReturn(emitter);

        mvc.perform(get("/executions/exec/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound())
                .andExpect(request().asyncNotStarted());
        verify(streamService).unsubscribe(emitter);
        verify(streamService, never()).sendSnapshot(any(), any());
    }

    private static WorkflowExecution execution(String id, WorkflowExecutionStatus status) {
        WorkflowExecution execution = new WorkflowExecution();
        execution.setId(id);
        execution.setStatus(status);
        return execution;
    }
}
