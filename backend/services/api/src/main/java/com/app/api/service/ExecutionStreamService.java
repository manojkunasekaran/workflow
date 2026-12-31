package com.app.api.service;

import com.app.execution.events.ExecutionEvent;
import com.app.execution.events.ExecutionEventSubscriber;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class ExecutionStreamService {

    private final ExecutionEventSubscriber eventSubscriber;
    private final ObjectMapper objectMapper;
    private final Map<SseEmitter, Consumer<String>> listeners = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String executionId) {
        SseEmitter emitter = new SseEmitter(0L);
        Consumer<String> listener = payload -> forwardIfMatch(executionId, emitter, payload);
        listeners.put(emitter, listener);

        emitter.onCompletion(() -> cleanup(emitter));
        emitter.onTimeout(() -> cleanup(emitter));
        emitter.onError(ex -> cleanup(emitter));
        try {
            eventSubscriber.addListener(listener);
        } catch (RuntimeException ex) {
            cleanup(emitter);
            emitter.completeWithError(ex);
            throw ex;
        }

        return emitter;
    }

    /** Explicitly discard a subscription before returning a response to the client. */
    public void unsubscribe(SseEmitter emitter) {
        cleanup(emitter);
        emitter.complete();
    }

    public void sendSnapshot(SseEmitter emitter, ExecutionEvent event) throws IOException {
        try {
            emitter.send(SseEmitter.event()
                    .name("execution")
                    .data(objectMapper.writeValueAsString(event)));
        } catch (IOException | RuntimeException ex) {
            cleanup(emitter);
            // During controller initialization there is no established stream to close.
            emitter.completeWithError(ex);
            throw ex;
        }
    }

    private void forwardIfMatch(String executionId, SseEmitter emitter, String payload) {
        ExecutionEvent event;
        try {
            event = objectMapper.readValue(payload, ExecutionEvent.class);
        } catch (IOException | RuntimeException ex) {
            // Malformed bus messages must not tear down valid subscriptions or be logged verbatim.
            log.debug("Invalid execution event: {}", ex.getClass().getSimpleName());
            return;
        }
        if (event == null || !executionId.equals(event.executionId())) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("execution")
                    .data(payload));
        } catch (IOException | RuntimeException ex) {
            cleanup(emitter);
            // For established SSE connections the servlet container handles completion on I/O errors.
            log.debug("Execution stream send failed: {}", ex.getClass().getSimpleName());
        }
    }

    private void cleanup(SseEmitter emitter) {
        Consumer<String> listener = listeners.remove(emitter);
        if (listener != null) {
            eventSubscriber.removeListener(listener);
        }
    }
}
