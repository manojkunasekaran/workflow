package com.app.messaging.dispatch;

import com.app.common.model.dispatch.DispatchPublishPort;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Dormant, one private channel per attempt; no automatic recovery/retransmission. */
public final class RabbitDispatchPublishPort implements DispatchPublishPort {
    private final Connection connection;
    private final String exchange;
    private final String routingKey;

    public RabbitDispatchPublishPort(Connection connection, String trustedExchange, String trustedRoutingKey) {
        this.connection = Objects.requireNonNull(connection);
        if (connection instanceof Recoverable) throw new IllegalArgumentException("Automatic recovery is not permitted");
        this.exchange = address(trustedExchange);
        this.routingKey = address(trustedRoutingKey);
    }

    @Override public Result publish(Envelope envelope, Duration timeout) {
        Objects.requireNonNull(envelope);
        if (timeout == null || timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("Invalid confirm wait");
        // Budget includes channel setup, but underlying blocking RPC/socket calls must be bounded separately.
        long deadline = System.nanoTime() + timeout.toNanos();
        Channel channel = null;
        boolean attempted = false;
        try {
            channel = connection.createChannel();
            if (channel == null) return Result.UNAVAILABLE;
            channel.confirmSelect();
            long sequence = channel.getNextPublishSeqNo();
            String correlation = UUID.randomUUID().toString();
            CountDownLatch confirmed = new CountDownLatch(1);
            AtomicReference<Result> evidence = new AtomicReference<>();
            AtomicBoolean returned = new AtomicBoolean();
            AtomicBoolean mismatched = new AtomicBoolean();
            channel.addReturnListener((code, text, ex, key, props, bytes) -> {
                if (props != null && correlation.equals(props.getCorrelationId()) && exchange.equals(ex) && routingKey.equals(key))
                    returned.set(true);
                else mismatched.set(true);
            });
            channel.addConfirmListener((tag, multiple) -> {
                if (tag == sequence) {
                    evidence.set(Result.ROUTED); confirmed.countDown();
                }
            }, (tag, multiple) -> {
                if (tag == sequence) {
                    evidence.set(Result.NACK); confirmed.countDown();
                }
            });
            // Fields are validated opaque IDs and integers; no user-controlled JSON, payload or credential.
            byte[] body = ("{\"schemaVersion\":1,\"executionId\":\"" + envelope.executionId()
                    + "\",\"wakeGeneration\":" + envelope.wakeGeneration() + ",\"intentId\":\""
                    + envelope.intentId() + "\"}").getBytes(StandardCharsets.UTF_8);
            if (deadline - System.nanoTime() <= 0) return Result.UNAVAILABLE;
            attempted = true;
            channel.basicPublish(exchange, routingKey, true,
                    new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2)
                            .correlationId(correlation).messageId(envelope.intentId()).build(), body);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !confirmed.await(remaining, TimeUnit.NANOSECONDS) || mismatched.get()) return Result.AMBIGUOUS;
            // RabbitMQ sends mandatory returns before the corresponding positive confirm.
            if (returned.get()) return Result.UNROUTABLE;
            return evidence.get() == Result.ROUTED ? Result.ROUTED : Result.NACK;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.AMBIGUOUS;
        } catch (Exception error) {
            return attempted ? Result.AMBIGUOUS : Result.UNAVAILABLE;
        } finally {
            if (channel != null) try { channel.abort(); } catch (Exception ignored) { }
        }
    }

    private static String address(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("Invalid trusted dispatch address");
        return value;
    }
}
