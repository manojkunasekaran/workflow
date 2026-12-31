package com.app.common.net;

import com.app.common.exception.ValidationException;
import com.sun.net.httpserver.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class DormantPinnedHttpsProbeTest {
    @TempDir Path tmp;
    private static final Duration NORMAL = Duration.ofSeconds(5);
    private static final String HOST = "peer.invalid";
    private static final char[] PASSWORD = "synthetic-test-only".toCharArray();
    private HttpsServer server;
    private ExecutorService executor;
    private SSLContext trust;
    private X509TrustManager trustManager;
    private InetAddress loop;
    private final AtomicInteger hits = new AtomicInteger(), forbiddenHits = new AtomicInteger();
    private final AtomicReference<String> sni = new AtomicReference<>(), hostHeader = new AtomicReference<>();
    private final AtomicReference<InetAddress> localPeer = new AtomicReference<>();

    @BeforeEach void setUp() throws Exception {
        loop = InetAddress.getByAddress(new byte[]{127,0,0,1});
        Path keyStore = tmp.resolve("fixture.p12");
        Process generate = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","keytool").toString(),
                "-genkeypair","-alias","fixture","-keyalg","RSA","-keysize","2048","-validity","2",
                "-dname","CN="+HOST,"-ext","SAN=dns:"+HOST,"-storetype","PKCS12",
                "-keystore",keyStore.toString(),"-storepass",new String(PASSWORD),"-noprompt")
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(generate.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, generate.exitValue());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keyStore)) { keys.load(in,PASSWORD); }
        KeyManagerFactory kmf=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keys,PASSWORD);
        SSLContext serverContext=SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(),null,null);
        KeyStore trusted=KeyStore.getInstance("PKCS12");
        trusted.load(null,null);
        trusted.setCertificateEntry("fixture",keys.getCertificate("fixture"));
        TrustManagerFactory tmf=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trusted);
        trustManager=(X509TrustManager)tmf.getTrustManagers()[0];
        trust=SSLContext.getInstance("TLS"); trust.init(null,new TrustManager[]{trustManager},null);
        server=HttpsServer.create(new InetSocketAddress(loop,0),0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        executor=Executors.newCachedThreadPool(); server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                hits.incrementAndGet();
                hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
                localPeer.set(exchange.getLocalAddress().getAddress());
                if (((HttpsExchange)exchange).getSSLSession() instanceof ExtendedSSLSession session) {
                    for (SNIServerName name : session.getRequestedServerNames())
                        if (name instanceof SNIHostName hostname) sni.set(hostname.getAsciiName());
                }
                switch(exchange.getRequestURI().getPath()) {
                    case "/redirect" -> {
                        exchange.getResponseHeaders().add("Location", uri(HOST,"/forbidden").toString());
                        exchange.sendResponseHeaders(302,-1);
                    }
                    case "/retry" -> {
                        exchange.getResponseHeaders().add("Retry-After","0");
                        exchange.sendResponseHeaders(503,-1);
                    }
                    case "/forbidden" -> { forbiddenHits.incrementAndGet(); exchange.sendResponseHeaders(200,-1); }
                    case "/large" -> {
                        exchange.sendResponseHeaders(200,0);
                        exchange.getResponseBody().write(new byte[100]);
                    }
                    case "/gzip" -> {
                        exchange.getResponseHeaders().add("Content-Encoding","gzip");
                        exchange.sendResponseHeaders(200,1);
                        exchange.getResponseBody().write(0);
                    }
                    case "/slow" -> {
                        exchange.sendResponseHeaders(200,0);
                        try { Thread.sleep(2500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                        exchange.getResponseBody().write(0);
                    }
                    default -> {
                        byte[] bytes = "fixture-ok".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                        exchange.sendResponseHeaders(200,bytes.length); exchange.getResponseBody().write(bytes);
                    }
                }
            } finally { exchange.close(); }
        });
        server.start();
    }
    @AfterEach void tearDown() {
        if(server!=null) server.stop(0);
        if(executor!=null) executor.shutdownNow();
    }
    private URI uri(String host,String path) { return URI.create("https://"+host+":"+server.getAddress().getPort()+path); }
    private final class FixtureBinding implements DormantPinnedHttpsProbe.Binding {
        private final URI uri;
        private final boolean rejectPeer;
        private InetAddress[] candidates = {loop};
        private final AtomicInteger resolutions = new AtomicInteger(), peers = new AtomicInteger();
        FixtureBinding(String host,String path,boolean rejectPeer) { uri=DormantPinnedHttpsProbeTest.this.uri(host,path); this.rejectPeer=rejectPeer; }
        public URI uri() { return uri; }
        public InetAddress[] addresses(String host,int port) {
            assertEquals(uri.getHost(),host); assertEquals(uri.getPort(),port);
            assertEquals(1,resolutions.incrementAndGet()); return candidates.clone();
        }
        public void verify(InetSocketAddress peer) {
            assertEquals(1,peers.incrementAndGet());
            assertEquals(loop,peer.getAddress()); assertEquals(uri.getPort(),peer.getPort());
            if (rejectPeer) throw new ValidationException("Synthetic denied peer");
        }
        public long remainingNanos() { return NORMAL.toNanos(); }
    }
    private byte[] get(FixtureBinding binding,Duration d,int cap) throws IOException {
        return DormantPinnedHttpsProbe.get(binding,d,cap,trust,trustManager);
    }
    @Test void exactSocketSniAndHostWithNormalHostnameVerification() throws Exception {
        var binding=new FixtureBinding(HOST,"/ok",false);
        assertArrayEquals("fixture-ok".getBytes(java.nio.charset.StandardCharsets.US_ASCII),get(binding,NORMAL,32));
        assertEquals(HOST,sni.get()); assertEquals(HOST+":"+binding.uri.getPort(),hostHeader.get());
        assertEquals(loop,localPeer.get()); assertEquals(1,binding.resolutions.get()); assertEquals(1,binding.peers.get());
        assertEquals(1,hits.get());
    }
    @Test void wrongCertificateNameAndUntrustedChainFailBeforeHttp() {
        var wrong=new FixtureBinding("other.invalid","/ok",false);
        assertThrows(IOException.class,()->get(wrong,NORMAL,32)); assertEquals(0,hits.get());
        assertThrows(IOException.class,()->DormantPinnedHttpsProbe.get(new FixtureBinding(HOST,"/ok",false),
                NORMAL,32,null,null)); assertEquals(0,hits.get());
    }
    @Test void redirectAndRetryDoNotSendSecondRequest() {
        assertThrows(IOException.class,()->get(new FixtureBinding(HOST,"/redirect",false),NORMAL,32));
        assertEquals(1,hits.get()); assertEquals(0,forbiddenHits.get());
        assertThrows(IOException.class,()->get(new FixtureBinding(HOST,"/retry",false),NORMAL,32));
        assertEquals(2,hits.get()); assertEquals(0,forbiddenHits.get());
    }
    @Test void deniedActualPeerIsCheckedBeforeHttp() {
        var denied=new FixtureBinding(HOST,"/ok",true);
        assertThrows(IOException.class,()->get(denied,NORMAL,32));
        assertEquals(1,denied.peers.get()); assertEquals(0,hits.get());
    }
    @Test void responseBoundsEncodingAndCallDeadline() {
        assertThrows(IOException.class,()->get(new FixtureBinding(HOST,"/large",false),NORMAL,32));
        assertThrows(IOException.class,()->get(new FixtureBinding(HOST,"/gzip",false),NORMAL,32));
        long start=System.nanoTime();
        assertThrows(IOException.class,()->get(new FixtureBinding(HOST,"/slow",false),Duration.ofMillis(500),32));
        assertTrue(Duration.ofNanos(System.nanoTime()-start).compareTo(Duration.ofSeconds(2))<0);
    }
    @Test void explicitDirectProxyAndFirstAddressOnlyNoFallback() throws Exception {
        ProxySelector previous=ProxySelector.getDefault();
        AtomicInteger selections=new AtomicInteger();
        ProxySelector.setDefault(new ProxySelector() {
            @Override public List<Proxy> select(URI target) {
                selections.incrementAndGet();
                return List.of(new Proxy(Proxy.Type.HTTP,new InetSocketAddress(loop,1)));
            }
            @Override public void connectFailed(URI u,SocketAddress a,IOException e) {}
        });
        try {
            assertArrayEquals("fixture-ok".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    get(new FixtureBinding(HOST,"/ok",false),NORMAL,32));
            assertEquals(0,selections.get(),"Explicit direct connection must ignore system proxy");
            var failed=new FixtureBinding(HOST,"/ok",false);
            failed.candidates=new InetAddress[]{InetAddress.getByAddress(new byte[]{127,0,0,2}),loop};
            assertThrows(IOException.class,()->get(failed,NORMAL,32));
            assertEquals(1,failed.resolutions.get());
            assertEquals(0,failed.peers.get());
            assertEquals(1,hits.get(),"Second captured peer must not be used after first fails");
            assertEquals(0,selections.get());
        } finally { ProxySelector.setDefault(previous); }
    }
    @Test void productionPlannerDoesNotAdmitSyntheticLoopbackAndFreshMixedDenies() {
        var limits=new PublicPeerPlan.Limits(2048,4,NORMAL);
        assertThrows(ValidationException.class,()->PublicPeerPlan.prepare(uri(HOST,"/ok").toString(),limits,
                h->new InetAddress[]{loop}));
        assertThrows(ValidationException.class,()->PublicPeerPlan.prepare(uri(HOST,"/ok").toString(),limits,
                h->new InetAddress[]{InetAddress.getByAddress(new byte[]{8,8,8,8}),loop}));
        assertEquals(0,hits.get());
    }
}
