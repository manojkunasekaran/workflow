package com.app.common.model.dispatch;

/** Narrow durable execution delivery boundary. No legacy fallback or recovery route. */
@FunctionalInterface
public interface NativeDispatchDeliveryPort {
    enum Disposition { ACK_CONFIRMED_TERMINAL, STOP_UNACKNOWLEDGED }
    /** Only trusted internal native generation-zero composition may return ACK_CONFIRMED_TERMINAL. */
    Disposition onDelivery(DispatchPublishPort.Envelope envelope);
}
