package com.app.common.model.dispatch;

import java.time.Duration;

public interface DispatchPublishPort {
    record Envelope(int schemaVersion, String executionId, long wakeGeneration, String intentId) {
        public Envelope {
            if (schemaVersion != 1 || executionId == null || !executionId.matches("[A-Za-z0-9_-]{1,128}")
                    || wakeGeneration < 0 || !(executionId + ":" + wakeGeneration).equals(intentId))
                throw new IllegalArgumentException("Invalid dispatch envelope");
        }
    }

    enum Result { ROUTED, NACK, UNROUTABLE, AMBIGUOUS, UNAVAILABLE }

    /** One attempt, no automatic resend; timeout is a requested confirm wait bound. */
    Result publish(Envelope envelope, Duration timeout);
}
