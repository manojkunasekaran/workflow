package com.app.common.net;

import com.app.common.exception.ValidationException;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * Minimal server-side request forgery (SSRF) guard for outbound URLs that a user, a tenant
 * or a connector definition can influence.
 *
 * <p>Rules (OWASP API Security Top 10, API7):
 * <ul>
 *   <li>Only {@code http} and {@code https} URLs with a host and without user info are accepted.</li>
 *   <li>Well-known metadata and local host names are rejected.</li>
 *   <li>Every resolved address must be routable: loopback, link-local (including the cloud metadata
 *       address 169.254.169.254), private (10/8, 172.16/12, 192.168/16), unique-local IPv6 (fc00::/7),
 *       unspecified, multicast, carrier-grade NAT (100.64/10) and "this network" (0/8) are rejected.
 *       IPv4-mapped IPv6 addresses are checked as IPv4.</li>
 *   <li>Private targets are allowed only when the caller passes {@code allowPrivateTargets=true}, which
 *       the API derives from the {@code workflow.security.allow-private-outbound} property (default false).</li>
 * </ul>
 *
 * <p>Limitations: this is a check at the time of the call. It does not pin the connection to the
 * resolved address, so DNS rebinding between the check and the request is not covered. Callers must
 * also disable or re-validate redirects and apply timeouts and response size limits.
 */
public final class OutboundUrlGuard {

    private static final Set<String> BLOCKED_HOST_NAMES = Set.of(
            "localhost",
            "localhost.localdomain",
            "metadata",
            "metadata.google.internal",
            "instance-data",
            "instance-data.ec2.internal");

    private OutboundUrlGuard() {
    }

    /**
     * Validates an outbound URL and returns it parsed.
     *
     * @param rawUrl              the URL to validate
     * @param allowPrivateTargets true only when private, loopback and link-local targets are an explicit opt-in
     * @return the parsed URI
     * @throws ValidationException when the URL is not allowed; the message names the rule, not the internal address
     */
    public static URI requireAllowed(String rawUrl, boolean allowPrivateTargets) {
        return requireAllowed(rawUrl, allowPrivateTargets, InetAddress::getAllByName);
    }

    // Package-private so the same all-address check can be exercised with deterministic DNS answers.
    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    static URI requireAllowed(String rawUrl, boolean allowPrivateTargets, HostResolver resolver) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ValidationException("Outbound URL is required");
        }

        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException e) {
            throw new ValidationException("Outbound URL is not a valid URI");
        }

        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new ValidationException("Outbound URL must use http or https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new ValidationException("Outbound URL must not contain user information");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ValidationException("Outbound URL must include a valid host");
        }
        String bareHost = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        String normalizedHost = bareHost.endsWith(".")
                ? bareHost.substring(0, bareHost.length() - 1).toLowerCase(Locale.ROOT)
                : bareHost.toLowerCase(Locale.ROOT);

        if (!allowPrivateTargets && BLOCKED_HOST_NAMES.contains(normalizedHost)) {
            throw new ValidationException("Outbound URL host is not allowed");
        }

        if (allowPrivateTargets) {
            return uri;
        }

        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(normalizedHost);
        } catch (UnknownHostException e) {
            throw new ValidationException("Outbound URL host could not be resolved");
        }
        if (addresses == null || addresses.length == 0) {
            throw new ValidationException("Outbound URL host could not be resolved");
        }
        for (InetAddress address : addresses) {
            if (address == null) {
                throw new ValidationException("Outbound URL host could not be resolved");
            }
            requireRoutableAddress(address);
        }
        return uri;
    }

    /** Rejects any address that must not be reached by a user-influenced outbound request. */
    static void requireRoutableAddress(InetAddress address) {
        if (isBlockedAddress(address)) {
            throw new ValidationException("Outbound URL resolves to a non-public address");
        }
    }

    static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isBlockedIpv4(bytes);
        }
        if (isIpv4Mapped(bytes)) {
            return isBlockedIpv4(Arrays.copyOfRange(bytes, 12, 16));
        }
        // Unique-local IPv6 addresses fc00::/7 are not covered by isSiteLocalAddress().
        return (bytes[0] & 0xFE) == 0xFC;
    }

    private static boolean isBlockedIpv4(byte[] b) {
        int first = b[0] & 0xFF;
        int second = b[1] & 0xFF;
        // Explicit byte-checks also apply when an IPv4 address is represented as Inet6Address.
        if (first == 0 || first == 10 || first == 127
                || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && second == 168)
                || (first >= 224 && first <= 239)) {
            return true; // this network, private, loopback, multicast
        }
        if (first == 169 && second == 254) {
            return true; // link-local, includes 169.254.169.254 cloud metadata
        }
        if (first == 100 && (second & 0xC0) == 0x40) {
            return true; // carrier-grade NAT 100.64.0.0/10
        }
        return false;
    }

    private static boolean isIpv4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return b[10] == (byte) 0xFF && b[11] == (byte) 0xFF;
    }
}
