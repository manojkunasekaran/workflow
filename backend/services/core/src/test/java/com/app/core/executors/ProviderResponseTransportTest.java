package com.app.core.executors;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real JDK HTTP transport on loopback only; no external provider or credential. */
@Timeout(10)
class ProviderResponseTransportTest {

    @Test
    void validResponseReachesConsumerInFullAndCloses() throws Exception {
        byte[] body = "synthetic provider response".getBytes(StandardCharsets.UTF_8);
        try (var fixture = new Fixture(exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        })) {
            var response = ProviderResponseTransport.send(fixture.client, fixture.request(),
                    Duration.ofSeconds(5), Duration.ofSeconds(2), 1024);
            assertThat(response.statusCode()).isEqualTo(200);
            try (var input = response.body()) {
                assertThat(input.readAllBytes()).isEqualTo(body);
            }
        }
    }

    @Test
    void actualHeaderStallCannotOutliveTurnDeadline() throws Exception {
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture(exchange -> {
            try { release.await(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        })) {
            long started = System.nanoTime();
            try {
                assertThatThrownBy(() -> ProviderResponseTransport.send(fixture.client, fixture.request(),
                        Duration.ofSeconds(1), Duration.ofMillis(500), 1024)).isInstanceOf(IOException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void actualStalledBodyFailsWithoutWaitingForProviderCompletion() throws Exception {
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write('x');
                output.flush();
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        })) {
            var response = ProviderResponseTransport.send(fixture.client, fixture.request(),
                    Duration.ofSeconds(5), Duration.ofMillis(500), 1024);
            try (var input = response.body()) {
                assertThat(input.read()).isEqualTo('x');
                long started = System.nanoTime();
                assertThatThrownBy(input::read).isInstanceOf(IOException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void tricklingBytesCannotExtendAbsoluteTurnDeadline() throws Exception {
        try (var fixture = new Fixture(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                // Each write is within the idle budget, but the total exceeds the turn budget.
                for (int i = 0; i < 40; i++) {
                    output.write('a');
                    output.flush();
                    Thread.sleep(200);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        })) {
            long started = System.nanoTime();
            var response = ProviderResponseTransport.send(fixture.client, fixture.request(),
                    Duration.ofSeconds(3), Duration.ofSeconds(1), 1024);
            try (var input = response.body()) {
                assertThat(input.read()).isEqualTo('a');
                assertThatThrownBy(input::readAllBytes).isInstanceOf(IOException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .isBetween(Duration.ofSeconds(2), Duration.ofSeconds(5));
            }
        }
    }

    @Test
    void actualOverLimitBodyIsNotBufferedToCompletion() throws Exception {
        try (var fixture = new Fixture(exchange -> {
            exchange.sendResponseHeaders(200, 1024);
            try (var output = exchange.getResponseBody()) { output.write(new byte[1024]); }
        })) {
            assertThatThrownBy(() -> {
                var response = ProviderResponseTransport.send(fixture.client, fixture.request(),
                        Duration.ofSeconds(5), Duration.ofSeconds(2), 64);
                try (var input = response.body()) { input.readAllBytes(); }
            }).isInstanceOf(IOException.class);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final HttpClient client;
        final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();

        Fixture(HttpHandler handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/synthetic", handler);
            server.setExecutor(handlers);
            server.start();
            client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(2)).build();
        }

        HttpRequest request() {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/synthetic"))
                    .timeout(Duration.ofSeconds(30)).GET().build();
        }

        @Override
        public void close() {
            client.shutdownNow();
            server.stop(0);
            handlers.shutdownNow();
        }
    }
}
