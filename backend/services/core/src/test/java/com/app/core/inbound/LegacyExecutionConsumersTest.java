package com.app.core.inbound;

import com.app.common.constant.ExecutionProtocol;
import com.app.core.service.WorkflowEngine;
import com.app.messaging.grpc.EmptyResponse;
import com.app.messaging.grpc.ProcessExecutionRequest;
import com.app.messaging.rabbit.WorkflowExecutionMessage;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class LegacyExecutionConsumersTest {

    @Test
    void rabbitRejectsMissingNativeAndUnknownProtocolWithoutCallingEngine() {
        var engine = mock(WorkflowEngine.class);
        var consumer = new AsyncWorkflowConsumer(engine);
        for (String protocol : new String[] {null, "", ExecutionProtocol.NATIVE_DURABLE_V1, "legacy_v1"}) {
            var envelope = new WorkflowExecutionMessage("execution", Instant.EPOCH, protocol);
            assertThrows(AmqpRejectAndDontRequeueException.class, () -> consumer.handleExecution(envelope));
        }
        verifyNoInteractions(engine);
    }

    @Test
    void rabbitRoutesTaggedLegacyButNeverRetriesNonLegacyRoot() {
        var engine = mock(WorkflowEngine.class);
        var consumer = new AsyncWorkflowConsumer(engine);
        consumer.handleExecution(new WorkflowExecutionMessage("legacy", Instant.EPOCH, ExecutionProtocol.LEGACY_V1));
        verify(engine).processExecution("legacy");

        doThrow(new WorkflowEngine.LegacyExecutionUnavailable()).when(engine).processExecution("not-legacy");
        var envelope = new WorkflowExecutionMessage("not-legacy", Instant.EPOCH, ExecutionProtocol.LEGACY_V1);
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> consumer.handleExecution(envelope));
        verify(engine).processExecution("not-legacy");
        verifyNoMoreInteractions(engine);
    }

    @Test
    void grpcSeparatesInvalidEnvelopeFromUnavailableRootAndAcceptsLegacy() {
        var engine = mock(WorkflowEngine.class);
        var consumer = new SyncWorkflowConsumer(engine);
        assertGrpcError(consumer, request("execution", ""), Status.Code.INVALID_ARGUMENT);
        assertGrpcError(consumer, request("execution", ExecutionProtocol.NATIVE_DURABLE_V1), Status.Code.INVALID_ARGUMENT);
        assertGrpcError(consumer, request("", ExecutionProtocol.LEGACY_V1), Status.Code.INVALID_ARGUMENT);
        verifyNoInteractions(engine);

        doThrow(new WorkflowEngine.LegacyExecutionUnavailable()).when(engine).processExecution("not-legacy");
        assertGrpcError(consumer, request("not-legacy", ExecutionProtocol.LEGACY_V1), Status.Code.NOT_FOUND);
        verify(engine).processExecution("not-legacy");

        var observer = observer();
        consumer.processExecution(request("legacy", ExecutionProtocol.LEGACY_V1), observer);
        verify(engine).processExecution("legacy");
        verify(observer).onNext(EmptyResponse.getDefaultInstance());
        verify(observer).onCompleted();
        verifyNoMoreInteractions(engine, observer);
    }

    private static ProcessExecutionRequest request(String id, String protocol) {
        return ProcessExecutionRequest.newBuilder().setExecutionId(id).setExecutionProtocol(protocol).build();
    }

    private static void assertGrpcError(SyncWorkflowConsumer consumer, ProcessExecutionRequest request, Status.Code expected) {
        var observer = observer();
        consumer.processExecution(request, observer);
        var error = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(error.capture());
        assertEquals(expected, Status.fromThrowable(error.getValue()).getCode());
        verifyNoMoreInteractions(observer);
    }

    @SuppressWarnings("unchecked")
    private static StreamObserver<EmptyResponse> observer() {
        return mock(StreamObserver.class);
    }
}
