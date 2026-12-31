package com.app.persistence.admission;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Dormant transaction foundation for admission. Not a Spring bean and not an
 * admission store: the caller must authorize, resolve existing idempotency
 * records, and implement all required writes as one database-only callback.
 */
public final class AdmissionTransactionRunner {
    private final MongoClient client;
    private final Clock clock;
    private final LongSupplier monotonicNanos;
    private final Limits limits;

    public AdmissionTransactionRunner(MongoClient client, Clock clock, Limits limits) {
        this(client, clock, System::nanoTime, limits);
    }

    AdmissionTransactionRunner(MongoClient client, Clock clock, LongSupplier monotonicNanos, Limits limits) {
        this.client = Objects.requireNonNull(client);
        this.clock = Objects.requireNonNull(clock);
        this.monotonicNanos = Objects.requireNonNull(monotonicNanos);
        this.limits = Objects.requireNonNull(limits);
    }

    /** A bounded retry budget, not a hard cancellation guarantee for blocking driver calls. */
    public record Limits(int transactionAttempts, int commitAttempts, Duration retryBudget) {
        public Limits {
            Objects.requireNonNull(retryBudget);
            if (transactionAttempts < 1 || commitAttempts < 1 || retryBudget.toMillis() < 1) {
                throw new IllegalArgumentException("Positive attempt and millisecond budget required");
            }
            retryBudget.toNanos(); // reject a duration outside the monotonic counter range
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        /** Use this session for every read/write. No external effects, commit, abort or session retention. */
        T execute(ClientSession session, Instant evaluatedAt);
    }

    /** Closed disposition: rollback may return verified read-only outcome without committing provisional writes. */
    public sealed interface Disposition<T> permits Commit, Rollback {}
    public record Commit<T>(T value) implements Disposition<T> {}
    public record Rollback<T>(T value) implements Disposition<T> {}
    @FunctionalInterface
    public interface DecidingWork<T> {
        Disposition<T> execute(ClientSession session, Instant evaluatedAt);
    }
    public sealed interface Result<T> permits Committed, RolledBack, Failed, Uncertain {}
    public record RolledBack<T>(T value, Instant evaluatedAt) implements Result<T> {}
    public record Committed<T>(T value, Instant evaluatedAt) implements Result<T> {}
    public enum Failure { INTERRUPTED, BUDGET_EXHAUSTED, DATABASE_OR_CALLBACK_FAILURE }
    public record Failed<T>(Failure reason) implements Result<T> {}
    /** Commit may have succeeded. Reconcile by authorized scoped idempotency identity; never rerun blindly. */
    public record Uncertain<T>() implements Result<T> {}

    public <T> Result<T> run(Work<T> work) {
        Objects.requireNonNull(work);
        return runDeciding((session, now) -> new Commit<>(work.execute(session, now)));
    }

    /** Caller-owned database-only body; a rollback result is returned only after confirmed abort. */
    public <T> Result<T> runDeciding(DecidingWork<T> work) {
        Objects.requireNonNull(work);
        long started = monotonicNanos.getAsLong();
        for (int attempt = 0; attempt < limits.transactionAttempts(); attempt++) {
            Failure stop = stopReason(started);
            if (stop != null) return new Failed<>(stop);
            ClientSession session = null;
            try {
                session = client.startSession();
                session.startTransaction(options());
                stop = stopReason(started);
                if (stop != null) {
                    abort(session);
                    return new Failed<>(stop);
                }
                Instant evaluatedAt = clock.instant();
                Disposition<T> decision = Objects.requireNonNull(work.execute(session, evaluatedAt));
                if (decision instanceof Rollback<T> rollback) {
                    try {
                        if (!session.hasActiveTransaction()) return new Failed<>(Failure.DATABASE_OR_CALLBACK_FAILURE);
                        session.abortTransaction();
                        return new RolledBack<>(rollback.value(), evaluatedAt);
                    } catch (RuntimeException error) {
                        return new Failed<>(Failure.DATABASE_OR_CALLBACK_FAILURE);
                    }
                }
                T value = ((Commit<T>) decision).value();
                boolean uncertain = false;
                boolean retryWhole = false;
                for (int commitAttempt = 0; commitAttempt < limits.commitAttempts(); commitAttempt++) {
                    stop = stopReason(started);
                    if (stop != null) {
                        if (uncertain) return new Uncertain<>();
                        abort(session);
                        return new Failed<>(stop);
                    }
                    try {
                        session.commitTransaction();
                        return new Committed<>(value, evaluatedAt);
                    } catch (MongoException error) {
                        // Unknown dominates any other label, including on later commit attempts.
                        if (error.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) {
                            uncertain = true;
                            continue;
                        }
                        if (!uncertain && error.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                            abort(session);
                            retryWhole = true;
                            break;
                        }
                        // Unlabelled commit failures are not safe to replay either.
                        return new Uncertain<>();
                    } catch (RuntimeException error) {
                        return new Uncertain<>();
                    }
                }
                if (!retryWhole) return new Uncertain<>();
            } catch (MongoException error) {
                abort(session);
                if (!error.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)
                        || error.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) {
                    return new Failed<>(Failure.DATABASE_OR_CALLBACK_FAILURE);
                }
            } catch (RuntimeException error) {
                abort(session);
                return new Failed<>(Failure.DATABASE_OR_CALLBACK_FAILURE);
            } finally {
                close(session);
            }
        }
        Failure stop = stopReason(started);
        return new Failed<>(stop == null ? Failure.BUDGET_EXHAUSTED : stop);
    }

    private TransactionOptions options() {
        return TransactionOptions.builder()
                .readPreference(ReadPreference.primary())
                .readConcern(ReadConcern.SNAPSHOT)
                .writeConcern(WriteConcern.MAJORITY.withJournal(true))
                .maxCommitTime(limits.retryBudget().toMillis(), TimeUnit.MILLISECONDS)
                .build();
    }

    private Failure stopReason(long started) {
        if (Thread.currentThread().isInterrupted()) return Failure.INTERRUPTED;
        return monotonicNanos.getAsLong() - started >= limits.retryBudget().toNanos()
                ? Failure.BUDGET_EXHAUSTED : null;
    }

    private static void abort(ClientSession session) {
        if (session == null) return;
        try {
            if (session.hasActiveTransaction()) session.abortTransaction();
        } catch (RuntimeException ignored) {
            // Cleanup cannot change a pre-commit failure into acceptance.
        }
    }

    private static void close(ClientSession session) {
        if (session == null) return;
        try { session.close(); } catch (RuntimeException ignored) {
            // Preserve authoritative commit/uncertainty; never log raw driver exceptions.
        }
    }
}
