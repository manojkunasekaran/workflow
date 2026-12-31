package com.app.common.net;

import com.app.common.exception.ValidationException;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Dormant, bounded DNS-name/address set for a future maintained address-pinned transport.
 * This object performs no socket, TLS, proxy, request or redirect work, and changes no
 * existing OutboundUrlGuard caller. It is not a transport or production SSRF protection.
 */
public final class PublicPeerPlan {
    /** Trusted resolver adapter (not user input); must enforce its own cancellation/deadline. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** Explicit per-attempt bounds, with conservative hard ceilings for this staged contract. */
    public record Limits(int maxUriChars, int maxAnswers, Duration lifetime) {
        public Limits {
            Objects.requireNonNull(lifetime);
            if (maxUriChars < 1 || maxUriChars > 16_384 || maxAnswers < 1 || maxAnswers > 64
                    || lifetime.isZero() || lifetime.isNegative() || lifetime.compareTo(Duration.ofMinutes(1)) > 0)
                throw new IllegalArgumentException("Invalid outbound peer planning limits");
        }
    }

    private final URI target;
    private final String normalizedHost;
    private final int port;
    private final List<InetAddress> addresses;
    private final long preparedAt;
    private final long budgetNanos;
    private final LongSupplier monotonicNanos;

    private PublicPeerPlan(URI target, String normalizedHost, int port, List<InetAddress> addresses,
                           long preparedAt, long budgetNanos, LongSupplier monotonicNanos) {
        this.target = target;
        this.normalizedHost = normalizedHost;
        this.port = port;
        this.addresses = List.copyOf(addresses);
        this.preparedAt = preparedAt;
        this.budgetNanos = budgetNanos;
        this.monotonicNanos = monotonicNanos;
    }

    /**
     * Prepare a new plan for each attempt, using a trusted bounded resolver. No default
     * production adapter is installed; no actual transport can use this automatically.
     */
    public static PublicPeerPlan prepare(String rawUrl, Limits limits, Resolver resolver) {
        return prepare(rawUrl, limits, resolver, System::nanoTime);
    }

    static PublicPeerPlan prepare(String rawUrl, Limits limits, Resolver resolver, LongSupplier monotonicNanos) {
        Objects.requireNonNull(limits);
        Objects.requireNonNull(resolver);
        Objects.requireNonNull(monotonicNanos);
        long started = monotonicNanos.getAsLong();
        URI strict = strictDnsUri(rawUrl, limits);
        String hostname = strict.getHost().toLowerCase(Locale.ROOT);
        AtomicReference<List<InetAddress>> approved = new AtomicReference<>();
        // Reuse existing syntax, blocked names and baseline public address checks, but
        // capture the exact validated answers in the same single-resolution call.
        URI validated = OutboundUrlGuard.requireAllowed(rawUrl, false, host -> {
            if (!hostname.equals(host) || approved.get() != null)
                throw denied();
            InetAddress[] returned;
            try {
                returned = resolver.resolve(host);
            } catch (UnknownHostException | RuntimeException unavailable) {
                // Do not propagate the resolver's raw diagnostic/domain/address.
                throw new UnknownHostException();
            }
            if (returned == null || returned.length == 0 || returned.length > limits.maxAnswers())
                throw denied();
            var captured = new ArrayList<InetAddress>();
            // Clone the mutable array once, reject even one nonpublic address before returning any.
            for (InetAddress answer : returned.clone()) {
                if (answer == null) throw denied();
                OutboundUrlGuard.requireRoutableAddress(answer);
                requireConservativePublicUnicast(answer);
                // Reconstruct from bytes only, stripping DNS names; this API does not resolve.
                InetAddress numeric = InetAddress.getByAddress(answer.getAddress());
                if (!captured.contains(numeric)) captured.add(numeric);
            }
            List<InetAddress> immutable = List.copyOf(captured);
            approved.set(immutable);
            return immutable.toArray(InetAddress[]::new);
        });
        if (!strict.toASCIIString().equals(validated.toASCIIString()) || approved.get() == null)
            throw denied();
        int effectivePort = validated.getPort() != -1 ? validated.getPort()
                : "https".equalsIgnoreCase(validated.getScheme()) ? 443 : 80;
        var plan = new PublicPeerPlan(validated, hostname, effectivePort, approved.get(), started,
                limits.lifetime().toNanos(), monotonicNanos);
        plan.requireFresh();
        return plan;
    }

    /** Original exact URI: never rewrite an HTTPS URI to the numeric IP. */
    public URI requestUri() {
        requireFresh();
        return target;
    }

    /** Original DNS name for hostname verification/SNI; never a DNS-resolved address name. */
    public String tlsHostname() {
        requireFresh();
        return target.getHost();
    }

    public int port() {
        requireFresh();
        return port;
    }

    /**
     * Supply only the captured addresses for the exact expected URI/authority. A maintained
     * client resolver must call this before connecting and must fail closed for any other
     * host or port, without fallback or implicit resolution. The caller must not cache plans.
     */
    public InetAddress[] addressesFor(URI exactRequest, String requestedDnsName, int requestedPort) {
        requireExact(exactRequest);
        if (requestedDnsName == null || requestedPort != port
                || !normalizedHost.equals(requestedDnsName.toLowerCase(Locale.ROOT)))
            throw denied();
        return addresses.toArray(InetAddress[]::new);
    }

    /**
     * Defense-in-depth check of a resolved peer address before sending any HTTP data.
     * Not a substitute for pinning the connection before it is opened.
     */
    public void requireApprovedPeer(URI exactRequest, InetSocketAddress peer) {
        requireExact(exactRequest);
        if (peer == null || peer.isUnresolved() || peer.getPort() != port) throw denied();
        InetAddress address = peer.getAddress();
        requireConservativePublicUnicast(address);
        if (!addresses.contains(address)) throw denied();
    }

    private void requireExact(URI actual) {
        requireFresh();
        if (actual == null || !target.toASCIIString().equals(actual.toASCIIString())) throw denied();
    }

    long remainingNanos() {
        long elapsed = monotonicNanos.getAsLong() - preparedAt;
        if (elapsed < 0 || elapsed >= budgetNanos) throw denied();
        return budgetNanos - elapsed;
    }

    private void requireFresh() { remainingNanos(); }

    /**
     * Narrow DNS-only plan. Literal origins (including IPv6, mapped and alternate numeric
     * forms) need their own verified policy/transport adapter; no silent normalization.
     */
    private static URI strictDnsUri(String rawUrl, Limits limits) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > limits.maxUriChars()
                || !rawUrl.equals(rawUrl.trim())) throw denied();
        URI uri;
        try {
            uri = new URI(rawUrl);
        } catch (URISyntaxException invalid) {
            throw denied();
        }
        if (uri.toASCIIString().length() > limits.maxUriChars()) throw denied();
        String host = uri.getHost();
        int port = uri.getPort();
        if (uri.getScheme() == null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || host == null || host.length() > 253 || port == 0 || port > 65_535
                || !uri.getRawAuthority().equalsIgnoreCase(host + (port == -1 ? "" : ":" + port)))
            throw denied();
        String[] labels = host.split("\\.", -1);
        // No single-label/internal search-suffix names, alternate numeric host representations,
        // trailing dot ambiguity, Unicode names, IP literals or empty labels.
        if (labels.length < 2 || labels[labels.length - 1].chars().noneMatch(Character::isLetter))
            throw denied();
        for (String label : labels) {
            if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) throw denied();
        }
        return uri;
    }

    /**
     * Conservative selection policy, not a claim of actual Internet routing. In addition
     * to the existing guard, excludes IANA special-purpose ranges (including globally
     * reachable special-purpose exceptions), deprecated transition mechanisms and scoped IPv6.
     * IPv6 is restricted to ordinary 2000::/3 minus special ranges.
     */
    private static void requireConservativePublicUnicast(InetAddress address) {
        if (address == null) throw denied();
        OutboundUrlGuard.requireRoutableAddress(address);
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int a = bytes[0] & 0xFF, b = bytes[1] & 0xFF, c = bytes[2] & 0xFF;
            // Other private/loopback/link-local/shared/multicast ranges are the existing guard's policy.
            if (a >= 224
                    || (a == 192 && b == 0 && (c == 0 || c == 2))
                    || (a == 192 && b == 31 && c == 196)
                    || (a == 192 && b == 52 && c == 193)
                    || (a == 192 && b == 88 && c == 99)
                    || (a == 192 && b == 175 && c == 48)
                    || (a == 198 && (b == 18 || b == 19))
                    || (a == 198 && b == 51 && c == 100)
                    || (a == 203 && b == 0 && c == 113)) throw denied();
            return;
        }
        if (bytes.length != 16 || !(address instanceof Inet6Address ipv6)
                || ipv6.getScopeId() != 0 || ipv6.getScopedInterface() != null) throw denied();
        int a = bytes[0] & 0xFF, b = bytes[1] & 0xFF, c = bytes[2] & 0xFF, d = bytes[3] & 0xFF;
        // Reject mapped IPv4, ULA, NAT64/translation, other reserved prefix spaces as well as
        // protocol assignments/Teredo, documentation, 6to4, AS112 and old 6bone.
        if ((a & 0xE0) != 0x20
                || (a == 0x20 && b == 0x01 && (c & 0xFE) == 0)
                || (a == 0x20 && b == 0x01 && c == 0x0D && d == 0xB8)
                || (a == 0x20 && b == 0x02)
                || (a == 0x26 && b == 0x20 && c == 0x00 && d == 0x4F
                    && (bytes[4] & 0xFF) == 0x80 && bytes[5] == 0)
                || (a == 0x3F && b == 0xFE)
                || (a == 0x3F && b == 0xFF && (c & 0xF0) == 0)) throw denied();
    }

    private static ValidationException denied() {
        return new ValidationException("Outbound peer plan denied");
    }

    @Override public String toString() { return "PublicPeerPlan[redacted]"; }
}
