package com.app.persistence.admission;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AdmissionTransactionRunnerTest {
    private final MongoClient client = mock(MongoClient.class);
    private final ClientSession first = mock(ClientSession.class);
    private final ClientSession second = mock(ClientSession.class);
    private final Clock clock = mock(Clock.class);
    private final AtomicLong nanos = new AtomicLong();
    private final Instant initial = Instant.parse("2026-12-31T23:59:59Z");
    private final Instant next = initial.plusSeconds(2);

    private AdmissionTransactionRunner runner(int whole, int commit) {
        when(client.startSession()).thenReturn(first, second);
        when(clock.instant()).thenReturn(initial, next);
        return new AdmissionTransactionRunner(client, clock, nanos::get,
                new AdmissionTransactionRunner.Limits(whole, commit, Duration.ofSeconds(1)));
    }

    private MongoException labelled(String label) {
        MongoException error = new MongoException("synthetic");
        error.addLabel(label);
        return error;
    }

    @Test
    void commitsWithExplicitOptions() {
        var result = runner(2, 2).run((session, instant) -> {
            assertSame(first, session);
            assertEquals(initial, instant);
            return "root";
        });
        assertEquals(new AdmissionTransactionRunner.Committed<>("root", initial), result);
        var captor = ArgumentCaptor.forClass(TransactionOptions.class);
        verify(first).startTransaction(captor.capture());
        var options = captor.getValue();
        assertEquals(ReadConcern.SNAPSHOT, options.getReadConcern());
        assertEquals(ReadPreference.primary(), options.getReadPreference());
        assertEquals(WriteConcern.MAJORITY.withJournal(true), options.getWriteConcern());
        verify(first).commitTransaction();
        verify(first, never()).abortTransaction();
        verify(first).close();
        verifyNoInteractions(second);
    }

    @Test
    void callbackFailureAbortsAndFailsClosed() {
        var runner = runner(2, 2);
        when(first.hasActiveTransaction()).thenReturn(true);
        var result = runner.run((session, instant) -> { throw new IllegalStateException("synthetic"); });
        assertEquals(new AdmissionTransactionRunner.Failed<>(AdmissionTransactionRunner.Failure.DATABASE_OR_CALLBACK_FAILURE), result);
        verify(first).abortTransaction();
        verify(first, never()).commitTransaction();
        verify(first).close();
        verifyNoInteractions(second);
    }

    @Test
    void transientBodyFailureRestartsSessionAndTime() {
        var runner = runner(2, 2);
        when(first.hasActiveTransaction()).thenReturn(true);
        List<Instant> evaluations = new ArrayList<>();
        var result = runner.run((session, instant) -> {
            evaluations.add(instant);
            if (session == first) throw labelled(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
            return "root";
        });
        assertEquals(List.of(initial, next), evaluations);
        assertEquals(new AdmissionTransactionRunner.Committed<>("root", next), result);
        verify(first).abortTransaction();
        verify(first).close();
        verify(second).commitTransaction();
        verify(second).close();
    }

    @Test
    void transientCommitBeforeUncertaintyCanRestartWholeAttempt() {
        var runner = runner(2, 2);
        doThrow(labelled(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)).when(first).commitTransaction();
        List<Instant> evaluations = new ArrayList<>();
        var result = runner.run((session, instant) -> { evaluations.add(instant); return "root"; });
        assertEquals(List.of(initial, next), evaluations);
        assertEquals(new AdmissionTransactionRunner.Committed<>("root", next), result);
        verify(second).commitTransaction();
    }

    @Test
    void unknownCommitRetriesSameSessionAndTimeOnly() {
        var runner = runner(3, 3);
        doThrow(labelled(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)).doNothing().when(first).commitTransaction();
        List<Instant> evaluations = new ArrayList<>();
        var result = runner.run((session, instant) -> { evaluations.add(instant); return "root"; });
        assertEquals(List.of(initial), evaluations);
        assertEquals(new AdmissionTransactionRunner.Committed<>("root", initial), result);
        verify(first, times(2)).commitTransaction();
        verify(first, never()).abortTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void unknownWinsWhenBothLabelsArePresent() {
        var runner = runner(3, 2);
        var error = labelled(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
        error.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
        doThrow(error).doNothing().when(first).commitTransaction();
        assertEquals(new AdmissionTransactionRunner.Committed<>("root", initial), runner.run((session, instant) -> "root"));
        verify(first, times(2)).commitTransaction();
        verify(first, never()).abortTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void budgetWhileOpeningTransactionPreventsCallback() {
        var runner = runner(2, 2);
        when(first.hasActiveTransaction()).thenReturn(true);
        doAnswer(invocation -> { nanos.set(Duration.ofSeconds(1).toNanos()); return null; }).when(first).startTransaction(any(TransactionOptions.class));
        var result = runner.run((session, instant) -> { fail("callback must not run after deadline"); return "root"; });
        assertEquals(new AdmissionTransactionRunner.Failed<>(AdmissionTransactionRunner.Failure.BUDGET_EXHAUSTED), result);
        verify(first).abortTransaction();
        verify(first, never()).commitTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void laterTransientLabelCannotUndoUncertainty() {
        var runner = runner(3, 3);
        doThrow(labelled(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL))
                .doThrow(labelled(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)).when(first).commitTransaction();
        assertInstanceOf(AdmissionTransactionRunner.Uncertain.class, runner.run((session, instant) -> "root"));
        verify(first, times(2)).commitTransaction();
        verify(first, never()).abortTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void exhaustedUnknownAttemptsNeverReplayBody() {
        var runner = runner(3, 2);
        doThrow(labelled(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)).when(first).commitTransaction();
        assertInstanceOf(AdmissionTransactionRunner.Uncertain.class, runner.run((session, instant) -> "root"));
        verify(first, times(2)).commitTransaction();
        verify(first, never()).abortTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void ambiguousUnlabelledCommitFailureIsUncertain() {
        var runner = runner(3, 3);
        doThrow(new MongoException("synthetic")).when(first).commitTransaction();
        assertInstanceOf(AdmissionTransactionRunner.Uncertain.class, runner.run((session, instant) -> "root"));
        verify(first, times(1)).commitTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void retryBudgetBeforeFirstCommitAborts() {
        var runner = runner(2, 2);
        when(first.hasActiveTransaction()).thenReturn(true);
        var result = runner.run((session, instant) -> { nanos.set(Duration.ofSeconds(1).toNanos()); return "root"; });
        assertEquals(new AdmissionTransactionRunner.Failed<>(AdmissionTransactionRunner.Failure.BUDGET_EXHAUSTED), result);
        verify(first).abortTransaction();
        verify(first, never()).commitTransaction();
    }

    @Test
    void retryBudgetAfterUnknownCommitRemainsUncertain() {
        var runner = runner(2, 3);
        doAnswer(invocation -> {
            nanos.set(Duration.ofSeconds(1).toNanos());
            throw labelled(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
        }).when(first).commitTransaction();
        assertInstanceOf(AdmissionTransactionRunner.Uncertain.class, runner.run((session, instant) -> "root"));
        verify(first, times(1)).commitTransaction();
        verify(first, never()).abortTransaction();
        verifyNoInteractions(second);
    }

    @Test
    void interruptionBeforeCommitPreservesThreadSignal() {
        var runner = runner(2, 2);
        when(first.hasActiveTransaction()).thenReturn(true);
        try {
            var result = runner.run((session, instant) -> { Thread.currentThread().interrupt(); return "root"; });
            assertEquals(new AdmissionTransactionRunner.Failed<>(AdmissionTransactionRunner.Failure.INTERRUPTED), result);
            assertTrue(Thread.currentThread().isInterrupted());
            verify(first).abortTransaction();
            verify(first, never()).commitTransaction();
        } finally {
            Thread.interrupted(); // avoid leaking interruption to JUnit
        }
    }

    @Test
    void interruptionAfterUnknownRemainsUncertain() {
        var runner = runner(2, 2);
        doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            throw labelled(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
        }).when(first).commitTransaction();
        try {
            assertInstanceOf(AdmissionTransactionRunner.Uncertain.class, runner.run((session, instant) -> "root"));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(first, times(1)).commitTransaction();
            verify(first, never()).abortTransaction();
            verifyNoInteractions(second);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void cleanupFailureCannotEraseConfirmedCommit() {
        var runner = runner(2, 2);
        doThrow(new IllegalStateException("synthetic")).when(first).close();
        assertEquals(new AdmissionTransactionRunner.Committed<>("root", initial), runner.run((session, instant) -> "root"));
        verify(first).commitTransaction();
        verifyNoInteractions(second);
    }
}
