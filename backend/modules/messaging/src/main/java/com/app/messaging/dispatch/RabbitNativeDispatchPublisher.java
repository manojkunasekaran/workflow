package com.app.messaging.dispatch;

import com.app.common.model.dispatch.DispatchPublishPort;
import com.rabbitmq.client.Connection;

import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Fixed native exchange/route, generation-zero only, mandatory persistent publish.
 * One in-flight attempt per instance. No scheduler, automatic reconnect, retry,
 * root creation or topology declaration. A failed/uncertain attempt stops this
 * lifecycle so the durable outbox owner can reconcile before explicit reopening.
 *
 * Construct only after independent source/key/topology authorization. Passive
 * presence here is NOT proof of the exact broker binding or production readiness.
 */
public final class RabbitNativeDispatchPublisher implements DispatchPublishPort, AutoCloseable {
    private static final Pattern ROOT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final RabbitDispatchPublishPort delegate;
    private final ReentrantLock operation = new ReentrantLock();
    private volatile boolean stopped;

    public RabbitNativeDispatchPublisher(Connection dedicatedConnection) {
        try {
            RabbitNativeTopology.verifyPresence(dedicatedConnection);
            this.delegate = new RabbitDispatchPublishPort(dedicatedConnection,
                    RabbitNativeDispatchDelivery.EXCHANGE, RabbitNativeDispatchDelivery.ROUTING_KEY);
        } catch (Exception unavailable) {
            throw RabbitNativeTopology.unavailable();
        }
    }

    @Override public Result publish(Envelope envelope, Duration timeout) {
        if (operation.isHeldByCurrentThread() || !operation.tryLock()) return Result.UNAVAILABLE;
        boolean routed = false;
        try {
            if (stopped) return Result.UNAVAILABLE;
            if (envelope == null || envelope.wakeGeneration() != 0 || !ROOT.matcher(envelope.executionId()).matches()
                    || timeout == null || timeout.compareTo(Duration.ofMillis(1)) < 0
                    || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
                stopped = true;
                return Result.UNAVAILABLE;
            }
            Result result;
            try { result = delegate.publish(envelope, timeout); }
            catch (RuntimeException unavailable) { result = Result.AMBIGUOUS; }
            routed = result == Result.ROUTED;
            return result;
        } finally {
            if (!routed) stopped = true;
            operation.unlock();
        }
    }

    public boolean stopped() { return stopped; }

    /** The operator owns the dedicated connection and closes it separately. */
    @Override public void close() {
        operation.lock();
        try { stopped = true; }
        finally { operation.unlock(); }
    }
}
