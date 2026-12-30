package com.app.qa;

import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class RabbitConfirmSmoke {
    private static final String EXCHANGE = "qa.workflow.confirm";
    private static final String QUEUE = "qa.workflow.durable";
    private static final String KEY = "qa.execution";
    private static final byte[] BODY = "synthetic-qa-message".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        if (!"true".equals(System.getenv("WAP_QA_RABBIT_REQUIRED"))) throw new IllegalStateException("QA opt-in required");
        String raw = System.getenv("WAP_QA_RABBIT_PORT");
        if (raw == null || !raw.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Invalid fixture port");
        int port = Integer.parseInt(raw);
        if (port < 1 || port > 65535 || args.length != 1) throw new IllegalArgumentException("Invalid fixture configuration");
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(port);
        factory.setUsername("wap_qa");
        factory.setPassword("synthetic_fixture_only");
        factory.setVirtualHost("wap_qa");
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(5_000);
        factory.setHandshakeTimeout(5_000);
        factory.setRequestedHeartbeat(5);
        try (Connection conn = factory.newConnection("wap-qa-confirm"); Channel channel = conn.createChannel()) {
            if ("publish".equals(args[0])) {
                channel.exchangeDeclare(EXCHANGE, "direct", true);
                channel.queueDeclare(QUEUE, true, false, false, null);
                channel.queueBind(QUEUE, EXCHANGE, KEY);
                channel.confirmSelect();
                publish(channel, KEY, "qa-routed", false);
                publish(channel, "qa.no.binding", "qa-unrouted", true);
                GetResponse received = channel.basicGet(QUEUE, false);
                require(received != null, "routed persistent message missing");
                require("qa-routed".equals(received.getProps().getCorrelationId()), "unexpected delivery");
                require(!received.getEnvelope().isRedeliver(), "unexpected initial redelivery");
                require(java.util.Arrays.equals(BODY, received.getBody()), "unexpected payload");
                // Deliberately no ACK. Channel close puts the persistent delivery back in its durable queue.
                System.out.println("PASS: real routed confirm and mandatory NO_ROUTE return correlated; unacked persistent delivery");
            } else if ("recover".equals(args[0])) {
                channel.exchangeDeclarePassive(EXCHANGE);
                channel.queueDeclarePassive(QUEUE);
                GetResponse delivery = channel.basicGet(QUEUE, false);
                require(delivery != null, "persistent delivery missing after broker recreation");
                require("qa-routed".equals(delivery.getProps().getCorrelationId()), "correlation mismatch after restart");
                require(java.util.Arrays.equals(BODY, delivery.getBody()), "payload mismatch after restart");
                require(delivery.getEnvelope().isRedeliver(), "unacked delivery not marked redelivered");
                channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
                require(channel.basicGet(QUEUE, true) == null, "unexpected additional delivery");
                System.out.println("PASS: durable topology and persistent unacked message survived broker recreation; redelivery acknowledged");
            } else throw new IllegalArgumentException("Unknown phase");
        }
    }

    private static void publish(Channel channel, String routing, String correlation, boolean expectedReturn) throws Exception {
        long sequence = channel.getNextPublishSeqNo();
        CountDownLatch confirmed = new CountDownLatch(1);
        AtomicBoolean positive = new AtomicBoolean();
        AtomicReference<Return> returned = new AtomicReference<>();
        ConfirmListener listener = new ConfirmListener() {
            public void handleAck(long tag, boolean multiple) {
                if (tag == sequence || (multiple && tag > sequence)) {
                    positive.set(true); confirmed.countDown();
                }
            }
            public void handleNack(long tag, boolean multiple) {
                if (tag == sequence || (multiple && tag > sequence)) confirmed.countDown();
            }
        };
        ReturnListener returns = (code, text, exchange, key, props, body) ->
            returned.set(new Return(code, text, exchange, key, props, body));
        channel.addConfirmListener(listener);
        channel.addReturnListener(returns);
        try {
            channel.basicPublish(EXCHANGE, routing, true,
                new AMQP.BasicProperties.Builder().deliveryMode(2).correlationId(correlation).build(), BODY);
            require(confirmed.await(10, TimeUnit.SECONDS), "missing correlated broker confirm");
            require(positive.get(), "negative broker confirm");
            Return ret = returned.get();
            if (expectedReturn) {
                require(ret != null && ret.getReplyCode() == 312, "missing mandatory NO_ROUTE return");
                require(correlation.equals(ret.getProperties().getCorrelationId()), "return correlation mismatch");
                require(EXCHANGE.equals(ret.getExchange()) && routing.equals(ret.getRoutingKey()), "return route mismatch");
            } else require(ret == null, "routed message unexpectedly returned");
        } finally {
            channel.removeConfirmListener(listener);
            channel.removeReturnListener(returns);
        }
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
