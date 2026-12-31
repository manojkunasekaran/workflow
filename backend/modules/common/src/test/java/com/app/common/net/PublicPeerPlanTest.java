package com.app.common.net;

import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic peer-selection tests only: no DNS, socket, TLS or external traffic. */
class PublicPeerPlanTest {
    private static final PublicPeerPlan.Limits LIMITS =
            new PublicPeerPlan.Limits(2048, 8, Duration.ofSeconds(5));
    private static final String TARGET = "https://Synthetic.Example:8443/path?key=synthetic-marker";
    private static final InetAddress A = ipv4(8, 8, 8, 8);
    private static final InetAddress B = ipv4(1, 1, 1, 1);
    private static final InetAddress PRIVATE = ipv4(10, 0, 0, 1);

    @Test
    void exactImmutableAddressSetNeverResolvesAgainAndRebindOnFreshAttemptDenies() {
        InetAddress[] answers = {A, B, A};
        AtomicInteger calls = new AtomicInteger();
        PublicPeerPlan.Resolver resolver = host -> {
            assertEquals("synthetic.example", host);
            calls.incrementAndGet();
            return answers;
        };
        PublicPeerPlan plan = PublicPeerPlan.prepare(TARGET, LIMITS, resolver);
        assertEquals(1, calls.get());
        assertEquals(TARGET, plan.requestUri().toASCIIString());
        assertEquals("Synthetic.Example", plan.tlsHostname());
        assertEquals(8443, plan.port());
        assertFalse(plan.toString().contains("synthetic-marker"));

        // Retain both exact prevalidated numeric answers; duplicate DNS answer deduplicated.
        assertArrayEquals(new InetAddress[]{A, B},
                plan.addressesFor(plan.requestUri(), "SYNTHETIC.example", 8443));
        answers[0] = PRIVATE; // mutable resolver result subsequently changes
        InetAddress[] returned = plan.addressesFor(plan.requestUri(), "synthetic.example", 8443);
        returned[0] = PRIVATE; // and malicious caller mutates returned array
        assertArrayEquals(new InetAddress[]{A, B},
                plan.addressesFor(plan.requestUri(), "synthetic.example", 8443));
        assertDoesNotThrow(() -> plan.requireApprovedPeer(plan.requestUri(), new InetSocketAddress(A, 8443)));
        assertDoesNotThrow(() -> plan.requireApprovedPeer(plan.requestUri(), new InetSocketAddress(B, 8443)));
        assertThrows(ValidationException.class,
                () -> plan.requireApprovedPeer(plan.requestUri(), new InetSocketAddress(PRIVATE, 8443)));
        assertEquals(1, calls.get(), "Selection is not DNS resolution");
        assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, LIMITS, resolver));
        assertEquals(2, calls.get(), "New attempt must use fresh resolution and deny mixed result");

        // A fresh all-public answer set supersedes, rather than silently joining, the previous set.
        answers[0] = B;
        answers[2] = B;
        PublicPeerPlan fresh = PublicPeerPlan.prepare(TARGET, LIMITS, resolver);
        assertArrayEquals(new InetAddress[]{B}, fresh.addressesFor(fresh.requestUri(), "synthetic.example", 8443));
        assertThrows(ValidationException.class,
                () -> fresh.requireApprovedPeer(fresh.requestUri(), new InetSocketAddress(A, 8443)));
        assertEquals(3, calls.get());
    }

    @Test
    void exactUriHostPortAndResolvedPeerCannotBeSwitched() {
        var plan = PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{A});
        URI original = plan.requestUri();
        assertThrows(ValidationException.class, () -> plan.addressesFor(original, "other.example", 8443));
        assertThrows(ValidationException.class, () -> plan.addressesFor(original, "synthetic.example.", 8443));
        assertThrows(ValidationException.class, () -> plan.addressesFor(original, "synthetic.example", 443));
        for (URI changed : List.of(
                URI.create("https://Synthetic.Example:8443/redirected"),
                URI.create("https://Synthetic.Example:8443/path?different=claim"),
                URI.create("http://Synthetic.Example:8443/path?key=synthetic-marker"),
                URI.create("https://other.example:8443/path?key=synthetic-marker"))) {
            assertThrows(ValidationException.class, () -> plan.addressesFor(changed, "synthetic.example", 8443));
            assertThrows(ValidationException.class, () -> plan.requireApprovedPeer(changed, new InetSocketAddress(A, 8443)));
        }
        assertThrows(ValidationException.class,
                () -> plan.requireApprovedPeer(original, InetSocketAddress.createUnresolved("synthetic.example", 8443)));
        assertThrows(ValidationException.class,
                () -> plan.requireApprovedPeer(original, new InetSocketAddress(A, 443)));
        assertThrows(ValidationException.class,
                () -> plan.requireApprovedPeer(original, new InetSocketAddress(B, 8443)));
        assertThrows(ValidationException.class, () -> plan.requireApprovedPeer(original, null));
        assertEquals(443, PublicPeerPlan.prepare("https://synthetic.example/", LIMITS,
                host -> new InetAddress[]{A}).port());
        assertEquals(80, PublicPeerPlan.prepare("http://synthetic.example/", LIMITS,
                host -> new InetAddress[]{A}).port());
    }

    @Test
    void everyAnswerMustBeAllowedAndResolverErrorsAreRedacted() {
        for (InetAddress[] malformed : Arrays.asList(null, new InetAddress[0],
                new InetAddress[]{A, null}, new InetAddress[]{A, PRIVATE}, new InetAddress[]{PRIVATE, A},
                new InetAddress[]{A, A, A, A, A, A, A, A, A})) {
            assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, LIMITS, host -> malformed));
        }
        var checked = assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, LIMITS,
                host -> { throw new UnknownHostException("synthetic-private-resolver-diagnostic"); }));
        assertFalse(checked.getMessage().contains("synthetic-private-resolver-diagnostic"));
        assertNull(checked.getCause());
        var runtime = assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, LIMITS,
                host -> { throw new IllegalStateException("synthetic-internal-address"); }));
        assertFalse(runtime.getMessage().contains("synthetic-internal-address"));
        assertNull(runtime.getCause());
    }

    @Test
    void strictIpv4SpecialPurposeRangesAndCloudMetadataDoNotBecomePeers() {
        for (InetAddress blocked : List.of(
                ipv4(127, 0, 0, 1), ipv4(10, 0, 0, 1), ipv4(172, 31, 0, 1), ipv4(192, 168, 10, 1),
                ipv4(169, 254, 169, 254), ipv4(100, 100, 100, 200), ipv4(0, 0, 0, 1),
                ipv4(192, 0, 0, 9), ipv4(192, 0, 2, 1), ipv4(192, 31, 196, 1),
                ipv4(192, 52, 193, 1), ipv4(192, 88, 99, 2), ipv4(192, 175, 48, 1),
                ipv4(198, 18, 0, 1), ipv4(198, 19, 255, 255), ipv4(198, 51, 100, 1),
                ipv4(203, 0, 113, 1), ipv4(224, 0, 0, 1), ipv4(240, 0, 0, 1),
                ipv4(255, 255, 255, 255))) {
            assertThrows(ValidationException.class,
                    () -> PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{blocked}));
        }
        assertArrayEquals(new InetAddress[]{A, B}, PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{A, B})
                .addressesFor(URI.create(TARGET), "synthetic.example", 8443));
    }

    @Test
    void mappedTransitionScopedAndSpecialIpv6PeersDeny() throws UnknownHostException {
        InetAddress publicV6 = ipv6("26064700470000000000000000001111");
        for (String blocked : List.of(
                "00000000000000000000000000000001", // loopback
                "00000000000000000000000000000000", // unspecified
                "fe800000000000000000000000000001", // link-local
                "fd120000000000000000000000000001", // unique-local
                "ff000000000000000000000000000001", // multicast
                "00000000000000000000ffff7f000001", // mapped private
                "00000000000000000000ffff08080808", // mapped public form also denied
                "0064ff9b00000000000000007f000001", // well-known NAT64
                "0064ff9b000100000000000000000001", // translation
                "20010000000000000000000000000001", // Teredo/protocol assignments
                "200101ff000000000000000000000001", // protocol assignment boundary
                "20010db8000000000000000000000001", // documentation
                "20027f00000100000000000000000001", // 6to4
                "2620004f800000000000000000000001", // AS112
                "3ffe0000000000000000000000000001", // old 6bone
                "3fff0000000000000000000000000001", // documentation
                "5f000000000000000000000000000001")) { // segment routing
            InetAddress answer = ipv6(blocked);
            assertThrows(ValidationException.class,
                    () -> PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{A, answer}));
        }
        InetAddress scoped = Inet6Address.getByAddress(null, publicV6.getAddress(), 3);
        assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{scoped}));
        var plan = PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{A, publicV6});
        assertArrayEquals(new InetAddress[]{A, publicV6},
                plan.addressesFor(URI.create(TARGET), "synthetic.example", 8443));
        assertDoesNotThrow(() -> plan.requireApprovedPeer(URI.create(TARGET), new InetSocketAddress(publicV6, 8443)));
        assertThrows(ValidationException.class,
                () -> plan.requireApprovedPeer(URI.create(TARGET), new InetSocketAddress(scoped, 8443)));
    }

    @Test
    void expiryAndSlowResolverRejectLaterUseWithoutImplicitRevalidation() {
        AtomicLong ticks = new AtomicLong(1);
        var plan = PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{A}, ticks::get);
        ticks.addAndGet(LIMITS.lifetime().toNanos() - 1);
        assertArrayEquals(new InetAddress[]{A}, plan.addressesFor(URI.create(TARGET), "synthetic.example", 8443));
        ticks.incrementAndGet();
        assertThrows(ValidationException.class, plan::requestUri);
        assertThrows(ValidationException.class, () -> plan.addressesFor(URI.create(TARGET), "synthetic.example", 8443));
        assertThrows(ValidationException.class,
                () -> plan.requireApprovedPeer(URI.create(TARGET), new InetSocketAddress(A, 8443)));
        assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, LIMITS, host -> {
            ticks.addAndGet(LIMITS.lifetime().toNanos()); // simulated blocked resolver consumed entire budget
            return new InetAddress[]{A};
        }, ticks::get));
        var fresh = PublicPeerPlan.prepare(TARGET, LIMITS, host -> new InetAddress[]{B}, ticks::get);
        assertArrayEquals(new InetAddress[]{B}, fresh.addressesFor(URI.create(TARGET), "synthetic.example", 8443));
    }

    @Test
    void invalidUriAndLimitsFailBeforeResolverIncludingUnsupportedLiteralOrigins() {
        AtomicInteger calls = new AtomicInteger();
        PublicPeerPlan.Resolver never = host -> { calls.incrementAndGet(); return new InetAddress[]{A}; };
        for (String invalid : Arrays.asList(null, "", "not a uri",
                " https://synthetic.example/", "ftp://synthetic.example/", "file:///tmp/synthetic",
                "https://user:synthetic-secret@synthetic.example/", "https://synthetic.example/#fragment",
                "https://synthetic.example:0/", "https://synthetic.example:65536/", "https://synthetic.example:/",
                "https://synthetic.example./", "https://localhost/", "http://metadata.google.internal/",
                "http://8.8.8.8/", "http://[2606:4700:4700::1111]/", "http://[fe80::1%25eth0]/",
                "http://2130706433/", "http://0x7f000001/", "https://singlelabel/")) {
            assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(invalid, LIMITS, never));
        }
        assertEquals(0, calls.get());
        var small = new PublicPeerPlan.Limits(30, 1, Duration.ofSeconds(1));
        assertThrows(ValidationException.class, () -> PublicPeerPlan.prepare(TARGET, small, never));
        assertThrows(ValidationException.class,
                () -> PublicPeerPlan.prepare("https://synthetic.example/界界", small, never));
        assertEquals(0, calls.get(), "Encoded URI length must also obey limit");
        assertThrows(IllegalArgumentException.class, () -> new PublicPeerPlan.Limits(0, 1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new PublicPeerPlan.Limits(16_385, 1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new PublicPeerPlan.Limits(1024, 65, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new PublicPeerPlan.Limits(1024, 1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new PublicPeerPlan.Limits(1024, 1, Duration.ofMinutes(2)));
    }

    private static InetAddress ipv4(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Inet6Address ipv6(String hex) {
        try {
            // Explicit Inet6Address retains mapped IPv4 as 16-byte input for the strict check.
            return Inet6Address.getByAddress(null, HexFormat.of().parseHex(hex), -1);
        } catch (UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
