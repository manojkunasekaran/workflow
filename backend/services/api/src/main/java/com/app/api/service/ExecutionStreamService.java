package com.app.api.service;

import com.app.api.config.properties.ExecutionStreamProperties;
import com.app.api.dto.ExecutionStreamUpdate;
import com.app.api.exception.ExecutionStreamUnavailableException;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.execution.events.ExecutionEvent;
import com.app.execution.events.ExecutionEventSubscriber;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Browser-facing execution invalidation hints, not an execution journal.
 * Decode once per API replica and send only the closed metadata projection.
 */
@Service
public class ExecutionStreamService {
    private static final Pattern EXECUTION_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Set<WorkflowExecutionStatus> BROWSER_STATUSES = Set.of(
            WorkflowExecutionStatus.PENDING, WorkflowExecutionStatus.QUEUED, WorkflowExecutionStatus.RUNNING,
            WorkflowExecutionStatus.PAUSED, WorkflowExecutionStatus.COMPLETED, WorkflowExecutionStatus.FAILED);
    private static final String UNAVAILABLE = "Execution stream unavailable.";
    private final ExecutionEventSubscriber eventSubscriber;
    private final ObjectMapper objectMapper;
    private final int maxOpen;
    private final int maxPerExecution;
    private final int maxEventChars;
    private final int maxEventsPerSubscription;
    private final long timeoutMillis;
    private final ThreadPoolExecutor delivery;
    private final Object registryLock = new Object();
    private final Map<SseEmitter, Subscription> subscriptions = new HashMap<>();
    private final Map<String, Set<Subscription>> byExecution = new HashMap<>();
    private final Consumer<String> busListener = this::forward;
    private boolean started;
    private boolean stopped;

    public ExecutionStreamService(ExecutionEventSubscriber eventSubscriber, ObjectMapper objectMapper,
                                  ExecutionStreamProperties properties) {
        this.eventSubscriber = eventSubscriber;
        this.objectMapper = objectMapper;
        maxOpen = bounded(properties.getMaxOpen(), 1, 4096);
        maxPerExecution = bounded(properties.getMaxPerExecution(), 1, Math.min(128, maxOpen));
        maxEventChars = bounded(properties.getMaxEventChars(), 256, 65_536);
        maxEventsPerSubscription = bounded(properties.getMaxEventsPerSubscription(), 1, 2048);
        Duration lifetime = properties.getLifetime();
        if (lifetime == null || lifetime.compareTo(Duration.ofSeconds(15)) < 0
                || lifetime.compareTo(Duration.ofMinutes(15)) > 0) {
            throw invalidConfiguration();
        }
        timeoutMillis = lifetime.toMillis();
        int workers = bounded(properties.getDeliveryWorkers(), 1, 32);
        int queue = bounded(properties.getDeliveryQueueCapacity(), 1, 4096);
        AtomicInteger threadIds = new AtomicInteger();
        delivery = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queue), task -> {
                    Thread thread = new Thread(task, "execution-sse-" + threadIds.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @PostConstruct
    void start() {
        synchronized (registryLock) {
            if (stopped) throw new IllegalStateException(UNAVAILABLE);
            if (started) return;
            eventSubscriber.addListener(busListener);
            started = true;
        }
    }

    /** Called only after the controller authorizes the exact execution. */
    public SseEmitter subscribe(String executionId) {
        if (!validExecutionId(executionId)) throw new ExecutionStreamUnavailableException();
        synchronized (registryLock) {
            Set<Subscription> existing = byExecution.get(executionId);
            if (!started || stopped || subscriptions.size() >= maxOpen
                    || (existing != null && existing.size() >= maxPerExecution)) {
                throw new ExecutionStreamUnavailableException();
            }

            SseEmitter emitter = createEmitter();
            Subscription subscription = new Subscription(executionId, emitter);
            emitter.onCompletion(() -> cleanup(emitter));
            emitter.onTimeout(() -> cleanup(emitter));
            emitter.onError(error -> cleanup(emitter));
            subscriptions.put(emitter, subscription);
            byExecution.computeIfAbsent(executionId, ignored -> new HashSet<>()).add(subscription);
            return emitter;
        }
    }

    /** Factory seam keeps delivery/backpressure tests deterministic with a slow sink. */
    SseEmitter createEmitter() {
        return new SseEmitter(timeoutMillis);
    }

    /** Explicitly discard a subscription before returning a response to the client. */
    public void unsubscribe(SseEmitter emitter) {
        cleanup(emitter);
        complete(emitter);
    }

    public void sendSnapshot(SseEmitter emitter, ExecutionEvent event) throws IOException {
        final Subscription subscription;
        synchronized (registryLock) {
            subscription = subscriptions.get(emitter);
        }
        try {
            if (subscription == null || event == null || !subscription.executionId.equals(event.executionId())) {
                throw new IOException(UNAVAILABLE);
            }
            ExecutionStreamUpdate update = project(event.executionId(), event.status());
            if (update == null) throw new IOException(UNAVAILABLE);
            send(subscription, objectMapper.writeValueAsString(update));
        } catch (IOException | RuntimeException failure) {
            // Do not expose mapper diagnostics, event contents or a partly usable stream.
            unsubscribe(emitter);
            throw new IOException(UNAVAILABLE);
        }
    }

    private void forward(String payload) {
        try {
            synchronized (registryLock) {
                if (stopped || subscriptions.isEmpty()) return;
            }
            ExecutionStreamUpdate update = readProjection(payload);
            if (update == null) return;
            final List<Subscription> recipients;
            synchronized (registryLock) {
                Set<Subscription> matching = byExecution.get(update.executionId());
                if (matching == null || matching.isEmpty()) return;
                recipients = new ArrayList<>(matching);
            }
            String projected = objectMapper.writeValueAsString(update);
            for (Subscription subscription : recipients) offer(subscription, projected);
        } catch (IOException | RuntimeException ignored) {
            // Malformed/oversized bus data and serializer diagnostics may contain
            // secrets. Drop the hint without logging payload, exception or IDs.
        }
    }

    /**
     * Do not deserialize a raw event/payload object. Size-bound the input before
     * parsing, read only two exact string fields and reject ambiguous duplicates
     * or trailing JSON. Internal bus schemas remain independent.
     */
    private ExecutionStreamUpdate readProjection(String payload) throws IOException {
        if (payload == null || payload.isEmpty() || payload.length() > maxEventChars) return null;
        try (JsonParser parser = objectMapper.getFactory().createParser(payload)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return null;
            String executionId = null;
            String status = null;
            boolean idPresent = false;
            boolean statusPresent = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) return null;
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("executionId".equals(field)) {
                    if (idPresent || value != JsonToken.VALUE_STRING) return null;
                    idPresent = true;
                    executionId = parser.getText();
                } else if ("status".equals(field)) {
                    if (statusPresent || value != JsonToken.VALUE_STRING) return null;
                    statusPresent = true;
                    status = parser.getText();
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) return null;
            return project(executionId, status);
        }
    }

    private static ExecutionStreamUpdate project(String executionId, String status) {
        if (!validExecutionId(executionId) || status == null || status.length() > 16) return null;
        try {
            WorkflowExecutionStatus recorded = WorkflowExecutionStatus.valueOf(status);
            return BROWSER_STATUSES.contains(recorded) ? new ExecutionStreamUpdate(executionId, recorded.name()) : null;
        } catch (IllegalArgumentException unsupported) {
            // STREAMING chunks and future, unreviewed event types are not a
            // recorded run state and may not enter this browser stream.
            return null;
        }
    }

    private void offer(Subscription subscription, String projected) {
        if (!subscription.active.get()) return;
        // The browser reloads recorded facts; one latest dirty hint is sufficient.
        // Store only the small projection, never the bus message or payload.
        subscription.pending.set(projected);
        schedule(subscription);
    }

    private void schedule(Subscription subscription) {
        if (!subscription.active.get() || !subscription.scheduled.compareAndSet(false, true)) return;
        try {
            delivery.execute(subscription.drainTask);
        } catch (RejectedExecutionException overloaded) {
            subscription.scheduled.set(false);
            // Do not run a slow SSE send on the Redis listener thread. Disconnect
            // this stream rather than silently hiding an invalidation indefinitely.
            unsubscribe(subscription.emitter);
        }
    }

    private void drain(Subscription subscription) {
        try {
            String projected = subscription.pending.getAndSet(null);
            if (projected != null && subscription.active.get()) send(subscription, projected);
        } catch (IOException | RuntimeException failure) {
            // Container handles established write failures; release our registry
            // and pending work immediately without raw exception diagnostics.
            cleanup(subscription.emitter);
        } finally {
            subscription.scheduled.set(false);
            if (subscription.active.get() && subscription.pending.get() != null) schedule(subscription);
        }
    }

    private void send(Subscription subscription, String projected) throws IOException {
        if (!subscription.active.get()) throw new IOException(UNAVAILABLE);
        // SseEmitter can buffer early sends before MVC initializes async I/O.
        // The per-connection lifetime send budget bounds even that internal queue.
        if (subscription.sent.incrementAndGet() > maxEventsPerSubscription) {
            unsubscribe(subscription.emitter);
            throw new IOException(UNAVAILABLE);
        }
        subscription.emitter.send(SseEmitter.event().name("execution").data(projected));
    }

    private void cleanup(SseEmitter emitter) {
        final Subscription subscription;
        synchronized (registryLock) {
            subscription = subscriptions.remove(emitter);
            if (subscription == null) return;
            subscription.active.set(false);
            subscription.pending.set(null);
            Set<Subscription> matching = byExecution.get(subscription.executionId);
            if (matching != null) {
                matching.remove(subscription);
                if (matching.isEmpty()) byExecution.remove(subscription.executionId);
            }
        }
        delivery.remove(subscription.drainTask);
    }

    @PreDestroy
    void shutdown() {
        final List<SseEmitter> emitters;
        synchronized (registryLock) {
            if (stopped) return;
            stopped = true;
            if (started) eventSubscriber.removeListener(busListener);
            emitters = new ArrayList<>(subscriptions.keySet());
        }
        for (SseEmitter emitter : emitters) cleanup(emitter);
        delivery.shutdownNow();
        for (SseEmitter emitter : emitters) complete(emitter);
    }

    private static void complete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // Registry cleanup already happened. Do not expose container diagnostics.
        }
    }

    private static boolean validExecutionId(String executionId) {
        return executionId != null && EXECUTION_ID.matcher(executionId).matches();
    }

    private static int bounded(int value, int min, int max) {
        if (value < min || value > max) throw invalidConfiguration();
        return value;
    }

    private static IllegalArgumentException invalidConfiguration() {
        return new IllegalArgumentException("Invalid execution stream limits.");
    }

    private final class Subscription {
        private final String executionId;
        private final SseEmitter emitter;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private final AtomicReference<String> pending = new AtomicReference<>();
        private final AtomicInteger sent = new AtomicInteger();
        private final Runnable drainTask = () -> drain(this);

        private Subscription(String executionId, SseEmitter emitter) {
            this.executionId = executionId;
            this.emitter = emitter;
        }
    }
}
