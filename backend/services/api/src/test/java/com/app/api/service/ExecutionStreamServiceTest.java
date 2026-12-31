package com.app.api.service;

import com.app.execution.events.ExecutionEvent;
import com.app.execution.events.ExecutionEventSubscriber;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ExecutionStreamServiceTest {

    @Test
    void snapshotSerializationFailureRemovesListenerImmediately() throws Exception {
        ExecutionEventSubscriber subscriber = mock(ExecutionEventSubscriber.class);
        ObjectMapper mapper = mock(ObjectMapper.class);
        ExecutionStreamService service = new ExecutionStreamService(subscriber, mapper);
        ExecutionEvent event = ExecutionEvent.of("exec-1", "RUNNING", "task-1");
        when(mapper.writeValueAsString(event)).thenThrow(new JsonProcessingException("serialization failed") {});

        SseEmitter emitter = service.subscribe("exec-1");
        assertThatThrownBy(() -> service.sendSnapshot(emitter, event))
                .isInstanceOf(JsonProcessingException.class);

        ArgumentCaptor<Consumer<String>> listener = listenerCaptor();
        verify(subscriber).addListener(listener.capture());
        verify(subscriber).removeListener(listener.getValue());
    }

    @Test
    void sameExecutionSubscriptionsAreIndependentAndCleanupIsIdempotent() {
        ExecutionEventSubscriber subscriber = mock(ExecutionEventSubscriber.class);
        ExecutionStreamService service = new ExecutionStreamService(subscriber, new ObjectMapper());
        SseEmitter first = service.subscribe("exec-1");
        SseEmitter second = service.subscribe("exec-1");
        ArgumentCaptor<Consumer<String>> listener = listenerCaptor();
        verify(subscriber, times(2)).addListener(listener.capture());
        Consumer<String> firstListener = listener.getAllValues().get(0);
        Consumer<String> secondListener = listener.getAllValues().get(1);
        assertThat(firstListener).isNotSameAs(secondListener);

        service.unsubscribe(first);
        service.unsubscribe(first);
        verify(subscriber, times(1)).removeListener(firstListener);
        verify(subscriber, never()).removeListener(secondListener);
        service.unsubscribe(second);
        verify(subscriber, times(1)).removeListener(secondListener);
    }

    @Test
    void malformedOrUnrelatedBusEventsDoNotRemoveValidSubscription() {
        ExecutionEventSubscriber subscriber = mock(ExecutionEventSubscriber.class);
        ExecutionStreamService service = new ExecutionStreamService(subscriber, new ObjectMapper().findAndRegisterModules());
        SseEmitter emitter = service.subscribe("exec-1");
        ArgumentCaptor<Consumer<String>> listener = listenerCaptor();
        verify(subscriber).addListener(listener.capture());

        listener.getValue().accept("not-json");
        listener.getValue().accept("{\"executionId\":\"exec-2\",\"status\":\"RUNNING\"}");
        verify(subscriber, never()).removeListener(any());
        service.unsubscribe(emitter);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ArgumentCaptor<Consumer<String>> listenerCaptor() {
        return ArgumentCaptor.forClass((Class) Consumer.class);
    }
}
