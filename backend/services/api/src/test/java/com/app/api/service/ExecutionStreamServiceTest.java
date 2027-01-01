package com.app.api.service;

import com.app.api.config.ExecutionStreamExceptionHandler;
import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.ExecutionStreamProperties;
import com.app.api.controller.WorkflowExecutionController;
import com.app.api.dto.ExecutionStreamUpdate;
import com.app.api.exception.ExecutionStreamUnavailableException;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.execution.events.ExecutionEvent;
import com.app.execution.events.ExecutionEventSubscriber;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ExecutionStreamServiceTest {
    private final ExecutionEventSubscriber subscriber = mock(ExecutionEventSubscriber.class);
    private ExecutionStreamService service;

    @AfterEach
    void closeService() {
        if (service != null) service.shutdown();
    }

    @Test
    void snapshotSerializationFailureRemovesListenerCapacityAndDoesNotExposeDiagnostics() throws Exception {
        ObjectMapper mapper = mock(ObjectMapper.class);
        start(mapper, limits(1, 1));
        when(mapper.writeValueAsString(any(ExecutionStreamUpdate.class)))
                .thenThrow(new JsonProcessingException("private serialization failure") {});

        SseEmitter emitter = service.subscribe("exec-1");
        assertThatThrownBy(() -> service.sendSnapshot(emitter, ExecutionEvent.of("exec-1", "RUNNING", "task-1")))
                .isInstanceOf(IOException.class).hasMessage("Execution stream unavailable.").hasNoCause();
        // The central bus subscription is independent of any emitter, but the
        // failed emitter must immediately relinquish registry capacity.
        assertThat(service.subscribe("exec-2")).isNotNull();
        verify(subscriber, never()).removeListener(any());
    }

    @Test
    void boundedSubscriptionsAreAtomicIndependentAndCleanupIsIdempotent() {
        ExecutionStreamProperties properties = limits(3, 2);
        properties.setLifetime(Duration.ofSeconds(30));
        start(new ObjectMapper(), properties);

        SseEmitter first = service.subscribe("exec-1");
        SseEmitter second = service.subscribe("exec-1");
        assertThat(first.getTimeout()).isEqualTo(30_000L);
        assertThatThrownBy(() -> service.subscribe("exec-1")).isInstanceOf(ExecutionStreamUnavailableException.class);
        SseEmitter other = service.subscribe("exec-2");
        assertThatThrownBy(() -> service.subscribe("exec-3")).isInstanceOf(ExecutionStreamUnavailableException.class);

        service.unsubscribe(first);
        service.unsubscribe(first);
        SseEmitter replacement = service.subscribe("exec-1");
        assertThatThrownBy(() -> service.subscribe("exec-1")).isInstanceOf(ExecutionStreamUnavailableException.class);
        service.unsubscribe(second);
        service.unsubscribe(other);
        service.unsubscribe(replacement);
        assertThatThrownBy(() -> service.subscribe("unsafe\nidentifier")).isInstanceOf(ExecutionStreamUnavailableException.class);
        Consumer<String> busListener = listener();
        verify(subscriber, times(1)).addListener(busListener);
        verify(subscriber, never()).removeListener(any());
        service.shutdown();
        service.shutdown();
        verify(subscriber, times(1)).removeListener(busListener);
        assertThatThrownBy(() -> service.subscribe("exec-1")).isInstanceOf(ExecutionStreamUnavailableException.class);
    }

    @Test
    void simultaneousSubscriptionsCannotExceedConfiguredExecutionCapacity() throws Exception {
        start(new ObjectMapper(), limits(2, 2));
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<Boolean>> attempts = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) {
                attempts.add(pool.submit(() -> {
                    go.await();
                    try {
                        service.subscribe("exec-race");
                        return true;
                    } catch (ExecutionStreamUnavailableException full) {
                        return false;
                    }
                }));
            }
            go.countDown();
            int admitted = 0;
            for (Future<Boolean> attempt : attempts) {
                if (attempt.get(3, TimeUnit.SECONDS)) admitted++;
            }
            assertThat(admitted).isEqualTo(2);
        }
    }

    @Test
    void springBindsTypedLimitsBeforeStartingAndClosesTheCentralBusListener() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
                .withUserConfiguration(ExecutionStreamProperties.class, ExecutionStreamService.class)
                .withBean(ExecutionEventSubscriber.class, () -> subscriber)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "workflow.api.execution-stream.max-open=2",
                        "workflow.api.execution-stream.max-per-execution=1",
                        "workflow.api.execution-stream.lifetime=30s")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ExecutionStreamProperties.class)
                            .hasSingleBean(ExecutionStreamService.class);
                    ExecutionStreamService bound = context.getBean(ExecutionStreamService.class);
                    assertThat(bound.subscribe("exec-bound").getTimeout()).isEqualTo(30_000L);
                    assertThatThrownBy(() -> bound.subscribe("exec-bound"))
                            .isInstanceOf(ExecutionStreamUnavailableException.class);
                    assertThat(bound.subscribe("exec-other")).isNotNull();
                    assertThatThrownBy(() -> bound.subscribe("exec-full"))
                            .isInstanceOf(ExecutionStreamUnavailableException.class);
                });
        Consumer<String> central = listener();
        verify(subscriber, times(1)).removeListener(central);
    }

    @Test
    void invalidLimitsFailBeforeBusRegistration() {
        ExecutionStreamProperties properties = limits(1, 2);
        assertThatThrownBy(() -> new ExecutionStreamService(subscriber, new ObjectMapper(), properties))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid execution stream limits.");
        verifyNoInteractions(subscriber);
    }

    @Test
    void snapshotRejectsMismatchedExecutionAndStreamingStatus() {
        start(new ObjectMapper(), limits(1, 1));
        SseEmitter first = service.subscribe("exec-1");
        assertThatThrownBy(() -> service.sendSnapshot(first, ExecutionEvent.of("exec-2", "RUNNING", null)))
                .isInstanceOf(IOException.class).hasMessage("Execution stream unavailable.");
        SseEmitter second = service.subscribe("exec-1");
        assertThatThrownBy(() -> service.sendSnapshot(second, ExecutionEvent.chunk("exec-1", "private-task", "private-chunk")))
                .isInstanceOf(IOException.class).hasMessage("Execution stream unavailable.");
        assertThat(service.subscribe("exec-1")).isNotNull();
    }

    @Test
    void enforcesLifetimeSendBudgetEvenBeforeMvcInitializesEmitter() throws Exception {
        ExecutionStreamProperties properties = limits(1, 1);
        properties.setMaxEventsPerSubscription(1);
        start(new ObjectMapper(), properties);
        SseEmitter emitter = service.subscribe("exec-1");
        service.sendSnapshot(emitter, ExecutionEvent.of("exec-1", "RUNNING", "private-task"));
        assertThatThrownBy(() -> service.sendSnapshot(emitter, ExecutionEvent.of("exec-1", "COMPLETED", null)))
                .isInstanceOf(IOException.class).hasMessage("Execution stream unavailable.");
        assertThat(service.subscribe("exec-2")).isNotNull();
    }

    @Test
    void actualMvcStreamEmitsOnlyExactClosedProjectionFromSnapshotAndBus() throws Exception {
        ObjectMapper mapper = spy(new ObjectMapper().findAndRegisterModules());
        start(mapper, limits(3, 2));
        WorkflowExecutionService executions = mock(WorkflowExecutionService.class);
        when(executions.getExecutionById("exec-1")).thenReturn(execution("exec-1"));
        when(executions.getExecutionById("exec-2")).thenReturn(execution("exec-2"));
        MockMvc mvc = mvc(executions);

        MvcResult first = mvc.perform(get("/executions/exec-1/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
        MvcResult second = mvc.perform(get("/executions/exec-1/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
        MvcResult foreign = mvc.perform(get("/executions/exec-2/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();

        // One central subscription, independent of the number of streams.
        Consumer<String> busListener = listener();
        busListener.accept("not-json");
        busListener.accept("{\"executionId\":\"exec-1\",\"status\":\"STREAMING\",\"payload\":{\"chunk\":\"private-ai-chunk\"}}");
        busListener.accept("{\"executionId\":\"exec-1\",\"status\":\"UNKNOWN\",\"payload\":\"private-unknown\"}");
        busListener.accept("{\"executionId\":\"exec-1\",\"executionId\":\"exec-2\",\"status\":\"FAILED\"}");
        busListener.accept("{\"executionId\":\"exec-1\",\"status\":\"FAILED\",\"status\":\"PAUSED\"}");
        busListener.accept("{\"executionId\":{\"value\":\"exec-1\"},\"status\":\"FAILED\"}");
        busListener.accept("{\"executionId\":\"exec-1\",\"status\":\"FAILED\"}{}");
        busListener.accept("{\"executionId\":\"exec-1\",\"status\":\"FAILED\",\"payload\":\"" + "x".repeat(8192) + "\"}");

        busListener.accept("""
                {"executionId":"exec-1","status":"PAUSED","currentTaskId":"private-task-id",
                 "timestamp":"2027-01-01T00:00:00Z","payload":{"secret":"private-output"},
                 "organizationId":"private-organization","extra":{"executionId":"exec-2","status":"FAILED"}}
                """);
        await().atMost(Duration.ofSeconds(3)).until(() ->
                first.getResponse().getContentAsString().contains("\"status\":\"PAUSED\"")
                        && first.getResponse().getContentAsString().endsWith("\n\n")
                        && second.getResponse().getContentAsString().contains("\"status\":\"PAUSED\"")
                        && second.getResponse().getContentAsString().endsWith("\n\n"));
        // After the matching hint reached both streams, the service has projected
        // exactly three initial snapshots and the one bus event, not once per client.
        verify(mapper, times(4)).writeValueAsString(any(ExecutionStreamUpdate.class));
        service.shutdown();

        for (MvcResult result : List.of(first, second)) {
            List<JsonNode> rows = dataRows(result);
            assertThat(rows).hasSize(2);
            assertUpdate(rows.get(0), "exec-1", "RUNNING");
            assertUpdate(rows.get(1), "exec-1", "PAUSED");
            assertThat(result.getResponse().getContentAsString()).doesNotContain("private-", "STREAMING");
        }
        List<JsonNode> foreignRows = dataRows(foreign);
        assertThat(foreignRows).hasSize(1);
        assertUpdate(foreignRows.getFirst(), "exec-2", "RUNNING");
    }

    @Test
    void actualMvcCapacityRejectionIsEmptyNoStore503WithoutInstallingAnotherListener() throws Exception {
        start(new ObjectMapper(), limits(1, 1));
        service.subscribe("occupied");
        WorkflowExecutionService executions = mock(WorkflowExecutionService.class);
        when(executions.getExecutionById("exec-1")).thenReturn(execution("exec-1"));
        mvc(executions).perform(get("/executions/exec-1/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(request().asyncNotStarted()).andExpect(content().string(""));
        listener();
        verify(executions, times(1)).getExecutionById("exec-1");
    }

    @Test
    void slowSinkCoalescesManyBusHintsIntoOnePendingDelivery() throws Exception {
        ExecutionStreamProperties properties = limits(1, 1);
        properties.setDeliveryWorkers(1);
        properties.setDeliveryQueueCapacity(1);
        ControlledEmitter slow = new ControlledEmitter(true);
        startControlled(properties, slow);
        service.subscribe("exec-1");
        Consumer<String> listener = listener();

        try {
            listener.accept(event("exec-1", "RUNNING"));
            assertThat(slow.entered.await(3, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 100; i++) listener.accept(event("exec-1", "PAUSED"));
            assertThat(slow.sends.get()).isEqualTo(1);
            assertThat(slow.completed.get()).isFalse();
            slow.release.countDown();
            await().atMost(Duration.ofSeconds(3)).until(() -> slow.sends.get() == 2);
            assertThat(slow.completed.get()).isFalse();
        } finally {
            slow.release.countDown();
        }
    }

    @Test
    void saturatedExecutorDisconnectsRejectedStreamRatherThanBlockingBusOrGrowingQueue() throws Exception {
        ExecutionStreamProperties properties = limits(3, 1);
        properties.setDeliveryWorkers(1);
        properties.setDeliveryQueueCapacity(1);
        ControlledEmitter slow = new ControlledEmitter(true);
        ControlledEmitter queued = new ControlledEmitter(false);
        ControlledEmitter rejected = new ControlledEmitter(false);
        ControlledEmitter replacement = new ControlledEmitter(false);
        startControlled(properties, slow, queued, rejected, replacement);
        service.subscribe("exec-slow");
        service.subscribe("exec-queued");
        service.subscribe("exec-rejected");
        Consumer<String> listener = listener();

        try {
            listener.accept(event("exec-slow", "RUNNING"));
            assertThat(slow.entered.await(3, TimeUnit.SECONDS)).isTrue();
            listener.accept(event("exec-queued", "RUNNING"));
            listener.accept(event("exec-rejected", "RUNNING"));
            assertThat(rejected.completed.get()).isTrue();
            assertThat(rejected.sends.get()).isZero();
            assertThat(service.subscribe("exec-replacement")).isSameAs(replacement);
            slow.release.countDown();
            await().atMost(Duration.ofSeconds(3)).until(() -> queued.sends.get() == 1);
            assertThat(slow.sends.get()).isEqualTo(1);
        } finally {
            slow.release.countDown();
        }
    }

    private static ExecutionStreamProperties limits(int all, int perExecution) {
        ExecutionStreamProperties properties = new ExecutionStreamProperties();
        properties.setMaxOpen(all);
        properties.setMaxPerExecution(perExecution);
        return properties;
    }

    private void start(ObjectMapper mapper, ExecutionStreamProperties properties) {
        service = new ExecutionStreamService(subscriber, mapper, properties);
        service.start();
    }

    private void startControlled(ExecutionStreamProperties properties, ControlledEmitter... emitters) {
        Queue<ControlledEmitter> queue = new ArrayDeque<>(List.of(emitters));
        service = new ExecutionStreamService(subscriber, new ObjectMapper(), properties) {
            @Override
            SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        service.start();
    }

    private Consumer<String> listener() {
        ArgumentCaptor<Consumer<String>> capture = listenerCaptor();
        verify(subscriber, times(1)).addListener(capture.capture());
        return capture.getValue();
    }

    private MockMvc mvc(WorkflowExecutionService executions) {
        return MockMvcBuilders.standaloneSetup(new WorkflowExecutionController(executions, service))
                .setControllerAdvice(new ExecutionStreamExceptionHandler(), new GlobalExceptionHandler())
                .build();
    }

    private static WorkflowExecution execution(String id) {
        WorkflowExecution execution = new WorkflowExecution();
        execution.setId(id);
        execution.setStatus(WorkflowExecutionStatus.RUNNING);
        execution.setCurrentTaskId("private-snapshot-task");
        return execution;
    }

    private static String event(String id, String status) {
        return "{\"executionId\":\"" + id + "\",\"status\":\"" + status + "\"}";
    }

    private static List<JsonNode> dataRows(MvcResult result) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<String> rows = result.getResponse().getContentAsString().lines()
                .filter(line -> line.startsWith("data:"))
                .map(line -> line.substring("data:".length()).strip()).toList();
        java.util.ArrayList<JsonNode> parsed = new java.util.ArrayList<>();
        for (String row : rows) parsed.add(mapper.readTree(row));
        return parsed;
    }

    private static void assertUpdate(JsonNode row, String executionId, String status) {
        assertThat(row.size()).isEqualTo(2);
        assertThat(row.path("executionId").asText()).isEqualTo(executionId);
        assertThat(row.path("status").asText()).isEqualTo(status);
    }

    /** Simulates a blocked network writer while exercising the real bounded executor. */
    private static final class ControlledEmitter extends SseEmitter {
        private final boolean blockFirst;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger sends = new AtomicInteger();
        private final AtomicBoolean completed = new AtomicBoolean();

        private ControlledEmitter(boolean blockFirst) {
            this.blockFirst = blockFirst;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (sends.incrementAndGet() != 1 || !blockFirst) return;
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test sink timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("test sink interrupted");
            }
        }

        @Override
        public void complete() {
            completed.set(true);
            super.complete();
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ArgumentCaptor<Consumer<String>> listenerCaptor() {
        return ArgumentCaptor.forClass((Class) Consumer.class);
    }
}
