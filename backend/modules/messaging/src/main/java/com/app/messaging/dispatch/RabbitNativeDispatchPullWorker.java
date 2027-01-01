package com.app.messaging.dispatch;

import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Dedicated one-delivery manual-pull lifecycle for the actual native adapter.
 * The caller owns the nonrecovering bounded-timeout connection, handler and
 * operator scheduling. This class never starts a listener, declares topology,
 * resubscribes, retries, republishes, rejects or negatively acknowledges.
 */
public final class RabbitNativeDispatchPullWorker implements AutoCloseable {
    public enum Outcome { IDLE, ACK_SENT, BUSY, STOPPED }
    private final Channel channel;
    private final RabbitNativeDispatchDelivery adapter;
    private final ReentrantLock operation = new ReentrantLock();
    private volatile boolean stopped;

    public RabbitNativeDispatchPullWorker(Connection dedicatedConnection, NativeDispatchDeliveryPort handler) {
        this.adapter = new RabbitNativeDispatchDelivery(Objects.requireNonNull(handler));
        Channel opened = null;
        try {
            opened = RabbitNativeTopology.openDedicatedChannel(dedicatedConnection);
            opened.basicQos(1);
            this.channel = opened;
        } catch (Exception unavailable) {
            RabbitNativeTopology.abort(opened);
            throw RabbitNativeTopology.unavailable();
        }
    }

    /**
     * AMQP basicGet does not honor consumer prefetch, so this method also
     * serializes calls and permits only one unacknowledged delivery at a time.
     * BUSY performs no broker operation; there is no internal work queue.
     */
    public Outcome pollOne() {
        if (operation.isHeldByCurrentThread() || !operation.tryLock()) return Outcome.BUSY;
        boolean safe = false;
        try {
            if (stopped) return Outcome.STOPPED;
            if (!channel.isOpen()) return stop();
            try {
                var delivery = channel.basicGet(RabbitNativeDispatchDelivery.QUEUE, false);
                if (delivery == null) {
                    safe = true;
                    return Outcome.IDLE;
                }
                if (adapter.handle(channel, delivery) == RabbitNativeDispatchDelivery.Outcome.ACK_SENT) {
                    safe = true;
                    return Outcome.ACK_SENT;
                }
                return stop();
            } catch (Exception uncertain) {
                return stop();
            }
        } finally {
            // Even an escaping fatal error must not leave a reusable channel
            // holding an unacknowledged delivery.
            try { if (!safe) stop(); }
            finally { operation.unlock(); }
        }
    }

    public boolean stopped() { return stopped; }

    private Outcome stop() {
        if (!stopped) {
            stopped = true;
            RabbitNativeTopology.abort(channel);
        }
        return Outcome.STOPPED;
    }

    /** Do not reopen after an uncertain delivery. Operator owns the connection. */
    @Override public void close() {
        operation.lock();
        try { stop(); }
        finally { operation.unlock(); }
    }
}
