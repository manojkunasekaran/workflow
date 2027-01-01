package com.app.messaging.dispatch;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Recoverable;

/**
 * Passive presence check only: AMQP 0-9-1 cannot enumerate bindings or certify
 * queue/exchange durability, alternate exchanges, policies or broker ACLs.
 * The operator must independently verify the exact native topology and freeze
 * mutations before live activation. This never declares, binds or repairs it.
 */
final class RabbitNativeTopology {
    private RabbitNativeTopology() {}

    static Channel openDedicatedChannel(Connection connection) throws Exception {
        if (connection == null || connection instanceof Recoverable || !connection.isOpen()) throw unavailable();
        Channel channel = connection.createChannel();
        if (channel == null) throw unavailable();
        boolean ready = false;
        try {
            if (channel instanceof Recoverable || !channel.isOpen()) throw unavailable();
            if (channel.exchangeDeclarePassive(RabbitNativeDispatchDelivery.EXCHANGE) == null) throw unavailable();
            var queue = channel.queueDeclarePassive(RabbitNativeDispatchDelivery.QUEUE);
            if (queue == null || !RabbitNativeDispatchDelivery.QUEUE.equals(queue.getQueue())
                    || queue.getConsumerCount() != 0) throw unavailable();
            // A registered push consumer is not part of this serial pull preparation.
            // The passive count does not identify other pull workers or prove exclusivity.
            ready = true;
            return channel;
        } finally {
            if (!ready) abort(channel);
        }
    }

    static void verifyPresence(Connection connection) throws Exception {
        Channel channel = openDedicatedChannel(connection);
        try { channel.abort(); }
        catch (Exception uncertain) { throw unavailable(); }
    }

    static void abort(Channel channel) {
        if (channel != null) {
            try { channel.abort(); }
            catch (Exception ignored) { /* no second ACK/NACK or automatic reopen */ }
        }
    }

    static IllegalStateException unavailable() {
        return new IllegalStateException("Native Rabbit transport preparation unavailable");
    }
}
