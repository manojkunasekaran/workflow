package com.app.api.service;

import com.app.common.constant.ExecutionProtocol;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.dto.HumanTaskResponse;
import com.app.api.service.mcp.McpTriggerRegistrationService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.webhook.WebhookRegistrationService;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.messaging.config.properties.WorkflowMessagingProperties;
import com.app.messaging.dispatch.AsyncExecutionMessageDispatcher;
import com.app.messaging.dispatch.ExecutionMessageDispatcherRegistry;
import com.app.messaging.dispatch.SyncExecutionMessageDispatcher;
import com.app.messaging.grpc.ProcessExecutionRequest;
import com.app.messaging.grpc.WorkflowServiceGrpc;
import com.app.messaging.rabbit.QueueConstants;
import com.app.messaging.rabbit.RabbitMessagingNames;
import com.app.messaging.rabbit.WorkflowExecutionMessage;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DispatchLoggingPrivacyTest {
    private static final String EXECUTION = "test-execution\nFORGED_LOG_LINE";
    private static final String TASK = "test-task\rFORGED_LOG_LINE";
    private static final String DEFINITION = "test-definition\nFORGED_LOG_LINE";

    @Test
    void asyncDispatchKeepsExactMessageButLogsNoIdentifier() {
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        var dispatcher = new AsyncExecutionMessageDispatcher(rabbit);
        assertFixedLog(AsyncExecutionMessageDispatcher.class, "Async execution message dispatched",
                () -> dispatcher.dispatch(EXECUTION));

        var message = ArgumentCaptor.forClass(WorkflowExecutionMessage.class);
        verify(rabbit).convertAndSend(eq(RabbitMessagingNames.EXCHANGE_WORKFLOW),
                eq(QueueConstants.TOPIC_WORKFLOW_EXECUTION), message.capture());
        assertThat(message.getValue().executionId()).isEqualTo(EXECUTION);
        assertThat(message.getValue().timestamp()).isNotNull();
        assertThat(message.getValue().executionProtocol()).isEqualTo(ExecutionProtocol.LEGACY_V1);
    }

    @Test
    void syncDispatchKeepsExactGrpcRequestAndDeadlineButLogsNoIdentifier() {
        var stub = mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
        var properties = new WorkflowMessagingProperties();
        when(stub.withDeadlineAfter(properties.getExecution().getSyncTimeoutSeconds(), TimeUnit.SECONDS))
                .thenReturn(stub);
        var dispatcher = new SyncExecutionMessageDispatcher(stub, properties);
        assertFixedLog(SyncExecutionMessageDispatcher.class, "Sync execution message dispatched",
                () -> dispatcher.dispatch(EXECUTION));
        verify(stub).withDeadlineAfter(properties.getExecution().getSyncTimeoutSeconds(), TimeUnit.SECONDS);
        verify(stub).processExecution(ProcessExecutionRequest.newBuilder().setExecutionId(EXECUTION)
                .setExecutionProtocol(ExecutionProtocol.LEGACY_V1).build());
    }

    @Test
    void deactivateKeepsExactWorkflowIdentityAcrossAllServicesButLogsNoIdentifier() {
        var scheduler = mock(WorkflowSchedulerService.class);
        var webhook = mock(WebhookRegistrationService.class);
        var mcp = mock(McpTriggerRegistrationService.class);
        var service = new TriggerActivationServiceImpl(scheduler, webhook, mcp);
        assertFixedLog(TriggerActivationServiceImpl.class, "Workflow triggers deactivated",
                () -> service.deactivate(DEFINITION));
        verify(scheduler).cancelSchedule(DEFINITION);
        verify(scheduler).cancelPollTrigger(DEFINITION);
        verify(webhook).deactivate(DEFINITION);
        verify(mcp).deactivate(DEFINITION);
    }

    @Test
    void terminalHumanResponseKeepsScopedStateAndDispatchButLogsNoIdentifiers() {
        var executions = mock(WorkflowExecutionRepository.class);
        var tasks = mock(WorkflowTaskExecutionRepository.class);
        var registry = mock(ExecutionMessageDispatcherRegistry.class);
        var responseService = mock(HumanTaskResponseService.class);
        var access = mock(OrganizationAccess.class);
        var service = new WorkflowExecutionService(executions, mock(WorkflowDefinitionRepository.class),
                tasks, mock(WorkflowVersionRepository.class), registry, mock(ExecutionSyncWaiter.class),
                responseService, new WorkflowApiProperties(), access);
        var root = new WorkflowExecution();
        root.setId(EXECUTION);
        root.setOrganizationId("org");
        root.setWorkflowDefinitionId(DEFINITION);
        root.setStatus(WorkflowExecutionStatus.PAUSED);
        root.setExecutionType(ExecutionType.ASYNC);
        root.setCurrentTaskId("current");
        var task = new WorkflowTaskExecution();
        task.setId(TASK);
        task.setWorkflowExecutionId(EXECUTION);
        task.setWorkflowDefinitionId(DEFINITION);
        task.setTaskDefinitionId("current");
        var response = new HumanTaskResponse();
        response.setActionId("approve");
        // This test isolates dispatch logging after the verified response-service boundary.
        // Preserve the original forged identifiers in the synthetic accepted response; the
        // real response service rejects malformed IDs in its separate security regressions.
        var verifiedActor = mock(HumanTaskResponseService.VerifiedActor.class);
        when(access.requireOrganizationId()).thenReturn("org");
        when(executions.findLegacyByIdAndOrganizationId(EXECUTION, "org")).thenReturn(Optional.of(root));
        when(executions.queueLegacyContinuation(EXECUTION, "org", "current")).thenReturn(1L);
        when(responseService.requireActor("org")).thenReturn(verifiedActor);
        when(responseService.recordResponse(verifiedActor, root, TASK, response)).thenReturn(task);
        when(responseService.isTerminalOutcome(task)).thenReturn(true);

        assertFixedLog(WorkflowExecutionService.class, "Human task response dispatched",
                () -> assertThat(service.respondToHumanTask(EXECUTION, TASK, response)).isSameAs(task));
        verify(access).requireOrganizationId();
        verify(responseService).requireActor("org");
        verify(responseService).recordResponse(verifiedActor, root, TASK, response);
        verify(executions).findLegacyByIdAndOrganizationId(EXECUTION, "org");
        verify(executions).queueLegacyContinuation(EXECUTION, "org", "current");
        verify(registry).dispatch(ExecutionType.ASYNC, EXECUTION);
        assertThat(root.getStatus()).isEqualTo(WorkflowExecutionStatus.QUEUED);
    }

    private static void assertFixedLog(Class<?> owner, String expected, Runnable operation) {
        Logger logger = (Logger) LoggerFactory.getLogger(owner);
        Level originalLevel = logger.getLevel();
        boolean originalAdditive = logger.isAdditive();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        logger.setAdditive(false);
        try {
            operation.run();
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(expected);
            assertThat(appender.list).allSatisfy(event -> {
                assertThat(event.getArgumentArray()).isNull();
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).doesNotContain("FORGED_LOG_LINE", "\r", "\n");
            });
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
            logger.setAdditive(originalAdditive);
            appender.stop();
        }
    }
}
