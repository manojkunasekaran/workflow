package com.app.messaging.dispatch;

import com.app.common.model.dispatch.DispatchPublishPort;
import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.Recoverable;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Explicit one-delivery/manual-ACK boundary for the separate durable native route.
 * No listener registration, topology provisioning, retry or dead-letter mutation.
 * STOP means the caller must halt delivery without another ACK/NACK and arrange reconciliation.
 * A failed ACK write is ambiguous; ACK_SENT means the client call returned, not broker confirmation.
 */
public final class RabbitNativeDispatchDelivery {
    public static final String EXCHANGE="workflow.native.v1.exchange";
    public static final String ROUTING_KEY="workflow.native.v1.execute";
    public static final String QUEUE="workflow.native.v1.execution";
    private static final String UUID="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    // Match exactly the closed canonical wire format emitted by RabbitDispatchPublishPort.
    // This rejects extra fields, duplicate keys, alternate scalars, whitespace and trailing content.
    private static final Pattern BODY=Pattern.compile("\\{\"schemaVersion\":1,\"executionId\":\"("+UUID+")\",\"wakeGeneration\":0,\"intentId\":\"("+UUID+"):0\"\\}");
    private final NativeDispatchDeliveryPort handler;
    public enum Outcome { ACK_SENT, STOP_ACK_UNCONFIRMED }

    public RabbitNativeDispatchDelivery(NativeDispatchDeliveryPort handler) {
        this.handler=Objects.requireNonNull(handler);
    }

    /** Actual callback delivery; caller must own the dedicated channel with manual acknowledgements. */
    public Outcome handle(Channel channel,Delivery delivery) {
        if(delivery==null)return Outcome.STOP_ACK_UNCONFIRMED;
        return handle(channel,delivery.getEnvelope(),delivery.getProperties(),delivery.getBody());
    }

    /** Same actual broker delivery from manual basicGet (useful in controlled verification). */
    public Outcome handle(Channel channel,GetResponse delivery) {
        if(delivery==null)return Outcome.STOP_ACK_UNCONFIRMED;
        return handle(channel,delivery.getEnvelope(),delivery.getProps(),delivery.getBody());
    }

    private Outcome handle(Channel channel,com.rabbitmq.client.Envelope meta,AMQP.BasicProperties props,byte[] body) {
        if(channel==null || channel instanceof Recoverable || !channel.isOpen() || meta==null || meta.getDeliveryTag()<1
                || !EXCHANGE.equals(meta.getExchange()) || !ROUTING_KEY.equals(meta.getRoutingKey())
                || props==null || !"application/json".equals(props.getContentType()) || !Integer.valueOf(2).equals(props.getDeliveryMode())
                || props.getCorrelationId()==null || !props.getCorrelationId().matches(UUID)
                || props.getContentEncoding()!=null || props.getExpiration()!=null
                || props.getReplyTo()!=null || props.getTimestamp()!=null || props.getType()!=null
                || props.getUserId()!=null || props.getAppId()!=null || props.getClusterId()!=null || props.getPriority()!=null
                || (props.getHeaders()!=null && !props.getHeaders().isEmpty())
                || body==null || body.length<1 || body.length>256)return Outcome.STOP_ACK_UNCONFIRMED;
        var match=BODY.matcher(new String(body,StandardCharsets.US_ASCII));
        if(!match.matches() || !match.group(1).equals(match.group(2))
                || !(match.group(1)+":0").equals(props.getMessageId()))return Outcome.STOP_ACK_UNCONFIRMED;
        try {
            var envelope=new DispatchPublishPort.Envelope(1,match.group(1),0L,props.getMessageId());
            if(handler.onDelivery(envelope)!=NativeDispatchDeliveryPort.Disposition.ACK_CONFIRMED_TERMINAL)
                return Outcome.STOP_ACK_UNCONFIRMED;
            // Rabbit ACK is not itself confirmable; if the call fails, do not repeat it.
            channel.basicAck(meta.getDeliveryTag(),false);
            return Outcome.ACK_SENT;
        } catch(Exception unavailable) {
            return Outcome.STOP_ACK_UNCONFIRMED;
        }
    }
}
