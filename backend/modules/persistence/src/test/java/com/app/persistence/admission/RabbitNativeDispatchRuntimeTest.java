package com.app.persistence.admission;

import com.app.common.model.dispatch.DispatchPublishPort;
import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.app.messaging.dispatch.RabbitNativeDispatchDelivery;
import com.app.messaging.dispatch.RabbitNativeDispatchPublisher;
import com.app.messaging.dispatch.RabbitNativeDispatchPullWorker;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.Recoverable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RabbitNativeDispatchRuntimeTest {
    private static final String ROOT="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private final String exchange=RabbitNativeDispatchDelivery.EXCHANGE;
    private final String queue=RabbitNativeDispatchDelivery.QUEUE;

    @Test
    void recoveringOrMissingTopologyNeverStartsAndPublisherRejectsNonNativeEnvelope() throws Exception {
        var recovering=mock(Connection.class,withSettings().extraInterfaces(Recoverable.class));
        assertThrows(IllegalStateException.class,()->new RabbitNativeDispatchPublisher(recovering));
        verifyNoInteractions(recovering);

        var missing=mock(Connection.class);
        var failed=mock(Channel.class);
        when(missing.isOpen()).thenReturn(true);
        when(missing.createChannel()).thenReturn(failed);
        when(failed.isOpen()).thenReturn(true);
        when(failed.exchangeDeclarePassive(exchange)).thenThrow(new IOException("synthetic-missing"));
        assertThrows(IllegalStateException.class,()->new RabbitNativeDispatchPullWorker(missing,envelope->{
            fail("No handler call expected");
            return NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED;
        }));
        verify(failed).abort();
        verify(failed,never()).basicGet(anyString(),anyBoolean());

        var fixture=present();
        try(var publisher=new RabbitNativeDispatchPublisher(fixture.connection())) {
            var invalid=new DispatchPublishPort.Envelope(1,ROOT,1,ROOT+":1");
            assertEquals(DispatchPublishPort.Result.UNAVAILABLE,publisher.publish(invalid,Duration.ofSeconds(1)));
            assertTrue(publisher.stopped());
            assertEquals(DispatchPublishPort.Result.UNAVAILABLE,publisher.publish(
                    new DispatchPublishPort.Envelope(1,ROOT,0,ROOT+":0"),Duration.ofSeconds(1)));
        }
        // Only the passive check channel; no actual publish channel after denial.
        verify(fixture.connection(),times(1)).createChannel();
        verify(fixture.channel()).exchangeDeclarePassive(exchange);
        verify(fixture.channel()).queueDeclarePassive(queue);
        verify(fixture.channel()).abort();
    }

    @Test
    void unknownDeliveryOrAckFailureStopsOwnChannelAndNeverRepeatsOrNacks() throws Exception {
        for(boolean unknownAck:new boolean[]{false,true}) {
            var fixture=present();
            var handler=mock(NativeDispatchDeliveryPort.class);
            when(handler.onDelivery(any())).thenReturn(unknownAck
                    ? NativeDispatchDeliveryPort.Disposition.ACK_CONFIRMED_TERMINAL
                    : NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED);
            var received=valid();
            when(fixture.channel().basicGet(queue,false)).thenReturn(received);
            if(unknownAck)doThrow(new IOException("synthetic-ack-unknown")).when(fixture.channel()).basicAck(7L,false);
            try(var worker=new RabbitNativeDispatchPullWorker(fixture.connection(),handler)) {
                assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,worker.pollOne());
                assertTrue(worker.stopped());
                assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,worker.pollOne());
            }
            verify(fixture.channel()).basicQos(1);
            verify(fixture.channel(),times(1)).basicGet(queue,false);
            verify(handler,times(1)).onDelivery(any());
            verify(fixture.channel(),times(unknownAck?1:0)).basicAck(7L,false);
            verify(fixture.channel(),times(1)).abort();
            verify(fixture.channel(),never()).basicNack(anyLong(),anyBoolean(),anyBoolean());
            verify(fixture.channel(),never()).basicReject(anyLong(),anyBoolean());
        }
    }

    @Test
    void oneInFlightAcrossThreadsAndReentrancyWithoutAnInternalQueue() throws Exception {
        var fixture=present();
        var received=valid();
        when(fixture.channel().basicGet(queue,false)).thenReturn(received);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var ref=new AtomicReference<RabbitNativeDispatchPullWorker>();
        try(var worker=new RabbitNativeDispatchPullWorker(fixture.connection(),envelope->{
            // Same-thread recursion is also BUSY; ReentrantLock alone would allow it.
            assertEquals(RabbitNativeDispatchPullWorker.Outcome.BUSY,ref.get().pollOne());
            entered.countDown();
            try {
                if(!release.await(5,TimeUnit.SECONDS))return NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED;
            } catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED;
            }
            return NativeDispatchDeliveryPort.Disposition.ACK_CONFIRMED_TERMINAL;
        }); var pool=Executors.newSingleThreadExecutor()) {
            ref.set(worker);
            var pending=pool.submit(worker::pollOne);
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertEquals(RabbitNativeDispatchPullWorker.Outcome.BUSY,worker.pollOne());
            } finally { release.countDown(); }
            assertEquals(RabbitNativeDispatchPullWorker.Outcome.ACK_SENT,pending.get(5,TimeUnit.SECONDS));
        }
        verify(fixture.channel(),times(1)).basicGet(queue,false);
        verify(fixture.channel(),times(1)).basicAck(7L,false);
        verify(fixture.channel(),times(1)).abort();
    }

    @Test
    void anEscapingFatalHandlerErrorStillAbortsAndPreventsAnotherDelivery() throws Exception {
        var fixture=present();
        var received=valid();
        when(fixture.channel().basicGet(queue,false)).thenReturn(received);
        try(var worker=new RabbitNativeDispatchPullWorker(fixture.connection(),envelope->{
            throw new AssertionError("synthetic fatal failure");
        })) {
            assertThrows(AssertionError.class,worker::pollOne);
            assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,worker.pollOne());
        }
        verify(fixture.channel(),times(1)).basicGet(queue,false);
        verify(fixture.channel(),never()).basicAck(anyLong(),anyBoolean());
        verify(fixture.channel(),times(1)).abort();
    }

    @Test
    void extraBrokerPropertiesCannotReachHandlerOrAck() throws Exception {
        var fixture=present();
        var received=valid();
        var props=new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2)
                .messageId(ROOT+":0").correlationId("aaaaaaaa-bbbb-cccc-dddd-ffffffffffff")
                .replyTo("foreign.queue").build();
        when(received.getProps()).thenReturn(props);
        when(fixture.channel().basicGet(queue,false)).thenReturn(received);
        var handler=mock(NativeDispatchDeliveryPort.class);
        try(var worker=new RabbitNativeDispatchPullWorker(fixture.connection(),handler)) {
            assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,worker.pollOne());
        }
        verifyNoInteractions(handler);
        verify(fixture.channel(),never()).basicAck(anyLong(),anyBoolean());
        verify(fixture.channel(),never()).basicNack(anyLong(),anyBoolean(),anyBoolean());
        verify(fixture.channel(),times(1)).abort();
    }

    private record Fixture(Connection connection,Channel channel) {}

    private Fixture present() throws Exception {
        var connection=mock(Connection.class);
        var channel=mock(Channel.class);
        when(connection.isOpen()).thenReturn(true);
        when(connection.createChannel()).thenReturn(channel);
        when(channel.isOpen()).thenReturn(true);
        var declaredExchange=mock(AMQP.Exchange.DeclareOk.class);
        when(channel.exchangeDeclarePassive(exchange)).thenReturn(declaredExchange);
        var declared=mock(AMQP.Queue.DeclareOk.class);
        when(declared.getQueue()).thenReturn(queue);
        when(declared.getConsumerCount()).thenReturn(0);
        when(channel.queueDeclarePassive(queue)).thenReturn(declared);
        return new Fixture(connection,channel);
    }

    private GetResponse valid() {
        var delivery=mock(GetResponse.class);
        when(delivery.getEnvelope()).thenReturn(new Envelope(7L,false,exchange,RabbitNativeDispatchDelivery.ROUTING_KEY));
        when(delivery.getProps()).thenReturn(new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2)
                .messageId(ROOT+":0").correlationId("aaaaaaaa-bbbb-cccc-dddd-ffffffffffff").build());
        when(delivery.getBody()).thenReturn(("{\"schemaVersion\":1,\"executionId\":\""+ROOT+"\",\"wakeGeneration\":0,\"intentId\":\""+ROOT+":0\"}")
                .getBytes(StandardCharsets.US_ASCII));
        return delivery;
    }
}
