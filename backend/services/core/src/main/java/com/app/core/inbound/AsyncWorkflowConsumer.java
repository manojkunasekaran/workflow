package com.app.core.inbound;

import com.app.common.constant.ExecutionProtocol;
import com.app.messaging.rabbit.QueueConstants;
import com.app.messaging.rabbit.WorkflowExecutionMessage;
import com.app.core.service.WorkflowEngine;

import lombok.RequiredArgsConstructor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Asynchronous inbound adapter for the workflow engine.
 * Receives workflow triggers and resume commands from the message queue (RabbitMQ)
 * and delegates processing to the {@link WorkflowEngine}.
 */
@Component
@RequiredArgsConstructor
public class AsyncWorkflowConsumer {

    private final WorkflowEngine workflowEngine;

    @RabbitListener(queues = QueueConstants.TOPIC_WORKFLOW_EXECUTION)
    public void handleExecution(WorkflowExecutionMessage message) {
        if (message == null || !ExecutionProtocol.LEGACY_V1.equals(message.executionProtocol())
                || message.executionId() == null || message.executionId().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("Invalid legacy execution envelope");
        }
        try {
            workflowEngine.processExecution(message.executionId());
        } catch (WorkflowEngine.LegacyExecutionUnavailable unavailable) {
            // A retry cannot change an immutable protocol; never execute via another engine.
            throw new AmqpRejectAndDontRequeueException("Legacy execution unavailable");
        }
    }
}
