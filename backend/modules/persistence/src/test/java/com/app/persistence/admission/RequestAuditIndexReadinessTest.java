package com.app.persistence.admission;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.persistence.admission.RequestAuditIndexReadiness.*;
import static org.junit.jupiter.api.Assertions.*;

class RequestAuditIndexReadinessTest {
    @Test
    void freshSuccessIsReusedButExactlyExpiredLeaseCannotAuthorizeAndRefreshErrorFailsClosed() {
        AtomicLong tick = new AtomicLong();
        AtomicInteger verifications = new AtomicInteger();
        var readiness = new RequestAuditIndexReadiness(tick::get);
        var first = readiness.acquire(verifications::incrementAndGet);
        assertNotNull(first);
        assertTrue(readiness.isCurrent(first));
        tick.set(TTL_NANOS - 1);
        assertSame(first, readiness.acquire(verifications::incrementAndGet));
        assertEquals(1, verifications.get());

        tick.set(TTL_NANOS);
        assertFalse(readiness.isCurrent(first));
        assertNull(readiness.acquire(() -> {
            verifications.incrementAndGet();
            throw new IllegalStateException("fixture metadata unavailable");
        }));
        assertEquals(2, verifications.get());
        assertNull(readiness.acquire(verifications::incrementAndGet)); // bounded cooldown
        assertEquals(2, verifications.get());
        tick.addAndGet(FAILURE_COOLDOWN_NANOS);
        var refreshed = readiness.acquire(verifications::incrementAndGet);
        assertNotNull(refreshed);
        assertNotSame(first, refreshed);
        assertTrue(readiness.isCurrent(refreshed));
        assertFalse(readiness.isCurrent(first));
        assertEquals(3, verifications.get());
    }

    @Test
    void concurrentRequestsDoNotWaitOrRefreshBehindSingleOwner() throws Exception {
        var readiness = new RequestAuditIndexReadiness(() -> 0L);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        AtomicInteger verifications = new AtomicInteger();
        try {
            var winner = pool.submit(() -> readiness.acquire(() -> {
                verifications.incrementAndGet();
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("test interrupted");
                }
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // The competing request must fail immediately rather than wait on the Mongo scan.
            assertTimeout(Duration.ofSeconds(1), () ->
                    assertNull(readiness.acquire(verifications::incrementAndGet)));
            assertEquals(1, verifications.get());
            release.countDown();
            var lease = winner.get(5, TimeUnit.SECONDS);
            assertNotNull(lease);
            assertSame(lease, readiness.acquire(verifications::incrementAndGet));
            assertEquals(1, verifications.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void overBudgetRefreshCannotGiveFreshLeaseAndOlderTransactionCannotInvalidateNewGeneration() {
        AtomicLong tick = new AtomicLong();
        var readiness = new RequestAuditIndexReadiness(tick::get);
        assertNull(readiness.acquire(() -> tick.addAndGet(MAX_REFRESH_NANOS)));
        assertNull(readiness.acquire(() -> fail("cooldown must reject")));
        tick.addAndGet(FAILURE_COOLDOWN_NANOS);
        var previous = readiness.acquire(() -> {});
        assertNotNull(previous);
        tick.addAndGet(TTL_NANOS);
        var current = readiness.acquire(() -> {});
        assertNotNull(current);
        readiness.invalidate(previous);
        assertTrue(readiness.isCurrent(current));
        readiness.invalidate(current);
        assertFalse(readiness.isCurrent(current));
        assertNull(readiness.acquire(() -> fail("transaction-failure cooldown must reject")));
        tick.addAndGet(FAILURE_COOLDOWN_NANOS);
        assertNotNull(readiness.acquire(() -> {}));
    }
}
