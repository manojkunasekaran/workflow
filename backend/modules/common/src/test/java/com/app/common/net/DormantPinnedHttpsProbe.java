package com.app.common.net;

import okhttp3.*;
import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** QA-only maintained-client integration seam. No runtime class, bean or route. */
final class DormantPinnedHttpsProbe {
    interface Binding {
        URI uri();
        InetAddress[] addresses(String dnsHost, int port);
        void verify(InetSocketAddress peer);
        long remainingNanos();
    }

    // Public policy path accepts only PublicPeerPlan; no address override.
    static byte[] get(PublicPeerPlan plan, Duration deadline, int cap) throws IOException {
        return get(new Binding() {
            public URI uri() { return plan.requestUri(); }
            public InetAddress[] addresses(String host, int port) {
                return plan.addressesFor(plan.requestUri(), host, port);
            }
            public void verify(InetSocketAddress peer) { plan.requireApprovedPeer(plan.requestUri(), peer); }
            public long remainingNanos() { return plan.remainingNanos(); }
        }, deadline, cap, null, null);
    }

    // This entire class is test-source only; fixture credentials/trust never enter a product artifact.
    static byte[] get(Binding binding, Duration deadline, int cap,
                      SSLContext trust, X509TrustManager manager) throws IOException {
        if (deadline == null || deadline.isNegative() || deadline.isZero()
                || deadline.compareTo(Duration.ofSeconds(30)) > 0 || cap < 1 || cap > 65536)
            throw denied();
        long started = System.nanoTime();
        ConnectionPool pool = new ConnectionPool(0, 1, TimeUnit.SECONDS);
        OkHttpClient client = null;
        try {
            URI target = binding.uri();
            HttpUrl url = HttpUrl.get(target);
            if (!"https".equals(target.getScheme()) || !target.toASCIIString().equals(url.toString()))
                throw denied(); // no canonicalization, host rewrite or downgrade
            AtomicBoolean dnsUsed = new AtomicBoolean(), exchangeUsed = new AtomicBoolean();
            long budgetMs = TimeUnit.NANOSECONDS.toMillis(Math.min(deadline.toNanos(), binding.remainingNanos()));
            if (budgetMs < 1) throw denied();
            var builder = new OkHttpClient.Builder()
                    .connectionPool(pool)
                    .proxy(Proxy.NO_PROXY)
                    .proxySelector(new ProxySelector() {
                        @Override public List<Proxy> select(URI requested) {
                            if (requested == null || !target.getHost().equalsIgnoreCase(requested.getHost()))
                                throw new IllegalArgumentException("Proxy selection denied");
                            return List.of(Proxy.NO_PROXY);
                        }
                        @Override public void connectFailed(URI u, SocketAddress a, IOException e) { }
                    })
                    // NO_PROXY on the HTTP client alone does not prevent JDK default Socket
                    // from consulting the system SOCKS selector. Explicit unproxied plain socket.
                    .socketFactory(new DirectOnlySocketFactory())
                    .protocols(List.of(Protocol.HTTP_1_1))
                    .followRedirects(false).followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
                    .cookieJar(CookieJar.NO_COOKIES)
                    .dns(host -> {
                        if (!dnsUsed.compareAndSet(false, true) || !url.host().equals(host))
                            throw new UnknownHostException("Peer denied");
                        try {
                            InetAddress[] addresses = binding.addresses(host, url.port());
                            if (addresses == null || addresses.length == 0) throw denied();
                            // Probe exactly one captured address: no route fallback of any kind.
                            return List.of(addresses[0]);
                        } catch (IOException | RuntimeException denied) {
                            throw new UnknownHostException("Peer denied");
                        }
                    })
                    .connectTimeout(budgetMs, TimeUnit.MILLISECONDS)
                    .readTimeout(budgetMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(budgetMs, TimeUnit.MILLISECONDS)
                    .callTimeout(budgetMs, TimeUnit.MILLISECONDS)
                    .addNetworkInterceptor(chain -> {
                        if (!exchangeUsed.compareAndSet(false, true)
                                || !chain.request().url().equals(url)
                                || chain.connection() == null
                                || !(chain.connection().socket().getRemoteSocketAddress() instanceof InetSocketAddress peer))
                            throw denied();
                        binding.verify(peer); // actual socket, before request headers/body
                        return chain.proceed(chain.request());
                    });
            if (trust != null) builder.sslSocketFactory(trust.getSocketFactory(), Objects.requireNonNull(manager));
            // No hostnameVerifier override, client retains standard chain/hostname validation.
            client = builder.build();
            var call = client.newCall(new Request.Builder().url(url).get()
                    .header("Accept-Encoding", "identity").header("Connection", "close").build());
            long sendBudget = Math.min(deadline.toNanos() - (System.nanoTime() - started), binding.remainingNanos());
            if (sendBudget <= 0) throw denied();
            call.timeout().timeout(sendBudget, TimeUnit.NANOSECONDS);
            try (Response response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null
                        || response.header("Content-Encoding") != null
                            && !"identity".equalsIgnoreCase(response.header("Content-Encoding"))) throw denied();
                if (response.body().contentLength() > cap) throw denied();
                try (InputStream stream = response.body().byteStream()) {
                    byte[] bytes = stream.readNBytes(cap + 1);
                    if (bytes.length > cap || binding.remainingNanos() <= 0) throw denied();
                    return bytes;
                }
            }
        } catch (IOException | RuntimeException failure) {
            throw denied(); // never expose URL, peer, headers or TLS/HTTP diagnostics
        } finally {
            pool.evictAll();
            if (client != null) client.dispatcher().executorService().shutdownNow();
        }
    }

    private static final class DirectOnlySocketFactory extends javax.net.SocketFactory {
        @Override public Socket createSocket() { return new Socket(Proxy.NO_PROXY); }
        // Only the client's already captured numeric InetSocketAddress may connect
        // the unconnected socket above. Never resolve arguments through factory methods.
        @Override public Socket createSocket(String h, int p) throws IOException { throw denied(); }
        @Override public Socket createSocket(String h, int p, InetAddress a, int l) throws IOException { throw denied(); }
        @Override public Socket createSocket(InetAddress a, int p) throws IOException { throw denied(); }
        @Override public Socket createSocket(InetAddress a, int p, InetAddress l, int n) throws IOException { throw denied(); }
    }

    private static IOException denied() { return new IOException("Outbound probe denied"); }
}
