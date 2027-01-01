package com.app.core.executors;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded demand-driven provider transport. The JDK request timeout alone
 * stops at response headers with a streaming body; this boundary also bounds
 * waiting on each body receive and the total provider send/body lifetime.
 * No per-request reader thread, timer thread, or unbounded body queue.
 */
final class ProviderResponseTransport {
    private static final String UNAVAILABLE = "Provider response unavailable";
    private static final String DEADLINE = "Provider response deadline exceeded";

    private ProviderResponseTransport() {}

    static HttpResponse<InputStream> send(HttpClient client, HttpRequest request,
                                          Duration maximum, Duration idle, int maxBytes)
            throws IOException, InterruptedException {
        if (maximum.isZero() || maximum.isNegative() || idle.isZero() || idle.isNegative()
                || maxBytes < 1) throw new IOException(UNAVAILABLE);
        Duration duration = request.timeout().filter(t -> t.compareTo(maximum) < 0).orElse(maximum);
        long deadline = System.nanoTime() + duration.toNanos();
        var body = new AtomicReference<DeadlineSubscriber>();
        var cancelled = new AtomicBoolean();
        CompletableFuture<HttpResponse<InputStream>> pending = null;
        boolean returned = false;
        try {
            pending = client.sendAsync(request, ignored -> {
                var subscriber = new DeadlineSubscriber(deadline, idle.toNanos(), maxBytes);
                if (!body.compareAndSet(null, subscriber) || cancelled.get()) subscriber.abort();
                return subscriber;
            });
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException(DEADLINE);
            var response = pending.get(remaining, TimeUnit.NANOSECONDS);
            if (deadline - System.nanoTime() <= 0) {
                // This also handles test transports which return their own stream.
                response.body().close();
                throw new IOException(DEADLINE);
            }
            returned = true;
            return response;
        } catch (TimeoutException timeout) {
            throw new IOException(DEADLINE);
        } catch (ExecutionException | RuntimeException failure) {
            // Never propagate request URI, provider body, or transport diagnostics.
            throw new IOException(UNAVAILABLE);
        } finally {
            if (!returned) {
                cancelled.set(true);
                var subscriber = body.get();
                if (subscriber != null) subscriber.abort();
                if (pending != null) pending.cancel(true);
            }
        }
    }

    /**
     * One batch of bytes and a terminal marker are sufficient. A new demand
     * is issued only when the consumer has drained the previous batch.
     */
    private static final class DeadlineSubscriber implements HttpResponse.BodySubscriber<InputStream> {
        private record Frame(byte[] bytes, boolean failure) {}
        private static final Frame END = new Frame(null, false);
        private static final Frame FAILED = new Frame(null, true);
        private final long deadline;
        private final long idleNanos;
        private final int maxBytes;
        private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(2);
        private final AtomicReference<Flow.Subscription> upstream = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final CompletableFuture<InputStream> body = CompletableFuture.completedFuture(new BodyStream());
        private volatile long demandStarted;
        // Only the Flow signal callbacks (serialized by the publisher) write
        // these fields; abort is synchronized with callbacks.
        private boolean terminal;
        private int received;

        DeadlineSubscriber(long deadline, long idleNanos, int maxBytes) {
            this.deadline = deadline;
            this.idleNanos = idleNanos;
            this.maxBytes = maxBytes;
            this.demandStarted = System.nanoTime();
        }

        @Override
        public CompletableFuture<InputStream> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (!upstream.compareAndSet(null, subscription)) {
                cancel(subscription);
                return;
            }
            if (closed.get()) {
                cancel(subscription);
                return;
            }
            requestNext();
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            boolean failed = false;
            synchronized (this) {
                if (closed.get() || terminal) return;
                // Flow demand bounds the number of queued batches. Reject a
                // batch before copying if its aggregate exceeds our byte cap.
                int size = 0;
                try {
                    long now = System.nanoTime();
                    if (deadline - now <= 0 || now - demandStarted >= idleNanos
                            || items == null || items.size() > 1024) {
                        failed = true;
                    } else {
                        for (ByteBuffer item : items) {
                            if (item == null || item.remaining() > maxBytes - received - size) {
                                failed = true;
                                break;
                            }
                            size += item.remaining();
                        }
                    }
                    if (!failed) {
                        byte[] bytes = new byte[size];
                        int offset = 0;
                        for (ByteBuffer item : items) {
                            ByteBuffer view = item.duplicate();
                            int count = view.remaining();
                            view.get(bytes, offset, count);
                            offset += count;
                        }
                        received += size;
                        failed = !queue.offer(new Frame(bytes, false));
                    }
                } catch (RuntimeException invalid) {
                    failed = true;
                }
                if (failed) failLocked();
            }
            if (failed) cancel(upstream.get());
        }

        @Override
        public void onError(Throwable failure) {
            synchronized (this) {
                if (!closed.get() && !terminal) failLocked();
            }
        }

        @Override
        public void onComplete() {
            synchronized (this) {
                if (closed.get() || terminal) return;
                terminal = true;
                if (!queue.offer(END)) failLocked();
            }
        }

        private void failLocked() {
            terminal = true;
            queue.clear();
            queue.offer(FAILED);
        }

        private void requestNext() {
            Flow.Subscription subscription = upstream.get();
            synchronized (this) {
                if (closed.get() || terminal || subscription == null) return;
                demandStarted = System.nanoTime();
            }
            // Do not make a publisher callback while holding our monitor.
            try {
                subscription.request(1);
            } catch (RuntimeException failure) {
                synchronized (this) { failLocked(); }
                cancel(subscription);
            }
        }

        void abort() {
            if (closed.compareAndSet(false, true)) {
                synchronized (this) { failLocked(); }
                cancel(upstream.get());
            }
        }

        private static void cancel(Flow.Subscription subscription) {
            if (subscription != null) {
                try { subscription.cancel(); }
                catch (RuntimeException ignored) { /* fixed failure at caller boundary */ }
            }
        }

        private final class BodyStream extends InputStream {
            private final byte[] single = new byte[1];
            private byte[] current;
            private int offset;
            private boolean eof;

            @Override
            public int read() throws IOException {
                int count = read(single, 0, 1);
                return count < 0 ? -1 : single[0] & 0xff;
            }

            @Override
            public int read(byte[] bytes, int off, int len) throws IOException {
                Objects.checkFromIndexSize(off, len, bytes.length);
                if (len == 0) return 0;
                if (closed.get()) throw new IOException(UNAVAILABLE);
                if (deadline - System.nanoTime() <= 0) throw timeout();
                if (eof) return -1;

                while (current == null) {
                    Frame frame = queue.poll();
                    if (frame == null) {
                        long now = System.nanoTime();
                        long wait = Math.min(deadline - now, idleNanos - (now - demandStarted));
                        if (wait <= 0) throw timeout();
                        try {
                            frame = queue.poll(wait, TimeUnit.NANOSECONDS);
                        } catch (InterruptedException interrupted) {
                            abort();
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException(UNAVAILABLE);
                        }
                        if (frame == null) throw timeout();
                    }
                    if (deadline - System.nanoTime() <= 0) throw timeout();
                    if (frame.failure() || closed.get()) {
                        abort();
                        throw new IOException(UNAVAILABLE);
                    }
                    if (frame.bytes() == null) {
                        eof = true;
                        return -1;
                    }
                    if (frame.bytes().length == 0) {
                        // Avoid recursively demanding from inside publisher callbacks.
                        requestNext();
                        continue;
                    }
                    current = frame.bytes();
                    offset = 0;
                }

                int count = Math.min(len, current.length - offset);
                System.arraycopy(current, offset, bytes, off, count);
                offset += count;
                if (offset == current.length) {
                    current = null;
                    offset = 0;
                    requestNext();
                }
                return count;
            }

            private IOException timeout() {
                abort();
                return new IOException(DEADLINE);
            }

            @Override
            public void close() {
                // Do not race a reader copying the current bounded batch.
                // The closed flag and terminal marker reject subsequent reads.
                abort();
            }
        }
    }
}
