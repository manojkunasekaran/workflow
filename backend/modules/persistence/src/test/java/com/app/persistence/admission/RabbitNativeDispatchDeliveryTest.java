package com.app.persistence.admission;

import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.app.messaging.dispatch.RabbitNativeDispatchDelivery;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Envelope;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RabbitNativeDispatchDeliveryTest {
    private static final String ROOT="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String CORRELATION="aaaaaaaa-bbbb-cccc-dddd-ffffffffffff";
    private static final String BODY="{\"schemaVersion\":1,\"executionId\":\""+ROOT+"\",\"wakeGeneration\":0,\"intentId\":\""+ROOT+":0\"}";
    private static AMQP.BasicProperties properties(String messageId) {
        return new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2)
                .messageId(messageId).correlationId(CORRELATION).build();
    }
    private static Delivery delivery(String exchange,String route,AMQP.BasicProperties props,String body) {
        return new Delivery(new Envelope(7L,false,exchange,route),props,body.getBytes(StandardCharsets.US_ASCII));
    }
    private static Delivery valid() {
        return delivery(RabbitNativeDispatchDelivery.EXCHANGE,RabbitNativeDispatchDelivery.ROUTING_KEY,properties(ROOT+":0"),BODY);
    }

    @Test
    void malformedOrLegacyRoutesNeverInvokeHandlerOrAck() throws Exception {
        var channel=mock(Channel.class); when(channel.isOpen()).thenReturn(true);
        var handler=mock(NativeDispatchDeliveryPort.class);
        var adapter=new RabbitNativeDispatchDelivery(handler);
        String exchange=RabbitNativeDispatchDelivery.EXCHANGE, route=RabbitNativeDispatchDelivery.ROUTING_KEY;
        for(var item:List.of(delivery("workflow.exchange",route,properties(ROOT+":0"),BODY),
                delivery(exchange,"workflow.execution",properties(ROOT+":0"),BODY),
                delivery(exchange,route,properties(ROOT+":1"),BODY),
                delivery(exchange,route,properties(ROOT+":0"),BODY.replace("\"wakeGeneration\":0","\"wakeGeneration\":1")),
                delivery(exchange,route,properties(ROOT+":0"),BODY.replace("\"schemaVersion\":1","\"schemaVersion\":1,\"schemaVersion\":1")),
                delivery(exchange,route,properties(ROOT+":0"),BODY+" "),
                delivery(exchange,route,properties(ROOT+":0"),"a".repeat(257)),
                delivery(exchange,route,new AMQP.BasicProperties.Builder().contentType("text/plain").deliveryMode(2)
                        .messageId(ROOT+":0").correlationId(CORRELATION).build(),BODY))) {
            assertEquals(RabbitNativeDispatchDelivery.Outcome.STOP_ACK_UNCONFIRMED,adapter.handle(channel,item));
        }
        verifyNoInteractions(handler);
        verify(channel,never()).basicAck(anyLong(),anyBoolean());
        verify(channel,never()).basicNack(anyLong(),anyBoolean(),anyBoolean());
        verify(channel,never()).basicReject(anyLong(),anyBoolean());
    }

    @Test
    void stopOrHandlerExceptionDoesNotAckNackOrRetry() throws Exception {
        var channel=mock(Channel.class); when(channel.isOpen()).thenReturn(true);
        var handler=mock(NativeDispatchDeliveryPort.class);
        when(handler.onDelivery(any())).thenReturn(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED)
                .thenThrow(new IllegalStateException("synthetic-uncertain"));
        var adapter=new RabbitNativeDispatchDelivery(handler);
        assertEquals(RabbitNativeDispatchDelivery.Outcome.STOP_ACK_UNCONFIRMED,adapter.handle(channel,valid()));
        assertEquals(RabbitNativeDispatchDelivery.Outcome.STOP_ACK_UNCONFIRMED,adapter.handle(channel,valid()));
        verify(handler,times(2)).onDelivery(any());
        verify(channel,never()).basicAck(anyLong(),anyBoolean());
        verify(channel,never()).basicNack(anyLong(),anyBoolean(),anyBoolean());
        verify(channel,never()).basicReject(anyLong(),anyBoolean());
    }

    @Test
    void acknowledgesOnlyExactSingleDeliveryAndNeverRepeatsAnUncertainAck() throws Exception {
        var channel=mock(Channel.class); when(channel.isOpen()).thenReturn(true);
        var handler=mock(NativeDispatchDeliveryPort.class);
        when(handler.onDelivery(any())).thenReturn(NativeDispatchDeliveryPort.Disposition.ACK_CONFIRMED_TERMINAL);
        var adapter=new RabbitNativeDispatchDelivery(handler);
        assertEquals(RabbitNativeDispatchDelivery.Outcome.ACK_SENT,adapter.handle(channel,valid()));
        verify(channel,times(1)).basicAck(7L,false);
        verify(handler).onDelivery(new com.app.common.model.dispatch.DispatchPublishPort.Envelope(1,ROOT,0,ROOT+":0"));
        doThrow(new IOException("synthetic-ack-unknown")).when(channel).basicAck(7L,false);
        assertEquals(RabbitNativeDispatchDelivery.Outcome.STOP_ACK_UNCONFIRMED,adapter.handle(channel,valid()));
        verify(channel,times(2)).basicAck(7L,false);
        verify(channel,never()).basicNack(anyLong(),anyBoolean(),anyBoolean());
        verify(channel,never()).basicReject(anyLong(),anyBoolean());
    }
}
