package com.app.common.net;

import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.Inet6Address;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Uses IP literals only so that no DNS lookup happens during tests.
 */
class OutboundUrlGuardTest {

    @Test
    void rejectsLoopbackPrivateLinkLocalAndMetadataIpv4Literals() {
        assertRejected("http://127.0.0.1/");
        assertRejected("http://10.0.0.5/api");
        assertRejected("http://172.16.0.1/");
        assertRejected("http://172.31.255.254/");
        assertRejected("http://192.168.1.1/");
        assertRejected("http://169.254.169.254/latest/meta-data/");
        assertRejected("http://0.0.0.0/");
        assertRejected("http://100.100.100.200/");
    }

    @Test
    void rejectsLoopbackLinkLocalUniqueLocalAndUnspecifiedIpv6Literals() {
        assertRejected("http://[::1]/");
        assertRejected("http://[::]/");
        assertRejected("http://[fe80::1]/");
        assertRejected("http://[fc00::1]/");
        assertRejected("http://[fd12:3456:789a::1]/");
        assertRejected("http://[::ffff:127.0.0.1]/");
        assertRejected("http://[::ffff:169.254.169.254]/");
    }

    @Test
    void rejectsLocalHostNamesAndMetadataNames() {
        assertRejected("http://localhost/");
        assertRejected("https://metadata.google.internal/computeMetadata/v1/");
        assertRejected("http://LOCALHOST./");
    }

    @Test
    void rejectsNonHttpSchemesAndUserInfo() {
        assertRejected("file:///etc/passwd");
        assertRejected("gopher://8.8.8.8/");
        assertRejected("ftp://8.8.8.8/");
        assertRejected("https://user:secret@8.8.8.8/");
        assertRejected("not a url");
        assertRejected("");
        assertRejected(null);
    }

    @Test
    void allowsPublicIpLiteralsOverHttpAndHttps() {
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("https://8.8.8.8/v1/resource", false));
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("http://93.184.216.34/", false));
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("https://[2606:4700:4700::1111]/", false));
    }

    @Test
    void privateTargetsAreAllowedOnlyWhenExplicitlyEnabled() {
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("http://127.0.0.1:8080/", true));
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("http://169.254.169.254/", true));
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("http://localhost/", true));
    }

    @Test
    void addressCheckRejectsPrivateAddressesResolvedFromHostnames() throws UnknownHostException {
        // Same check that runs for each address a hostname resolves to, built without DNS.
        assertBlockedAddress(new byte[]{127, 0, 0, 1});
        assertBlockedAddress(new byte[]{10, 1, 2, 3});
        assertBlockedAddress(new byte[]{(byte) 172, 20, 0, 9});
        assertBlockedAddress(new byte[]{(byte) 192, (byte) 168, 0, 10});
        assertBlockedAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254});
        assertBlockedAddress(new byte[]{(byte) 0xFD, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
        assertBlockedAddress(new byte[]{(byte) 0xFE, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
    }

    @Test
    void everySyntheticDnsAnswerMustBePublic() throws UnknownHostException {
        InetAddress publicAddress = InetAddress.getByAddress(new byte[]{8, 8, 8, 8});
        InetAddress privateAddress = InetAddress.getByAddress(new byte[]{10, 1, 2, 3});
        String url = "https://SYNTHETIC.invalid./api";
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed(url, false, host -> {
            assertEquals("synthetic.invalid", host);
            return new InetAddress[]{publicAddress};
        }));
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(
                url, false, host -> new InetAddress[]{publicAddress, privateAddress}));
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(
                url, false, host -> new InetAddress[]{privateAddress, publicAddress}));
    }

    @Test
    void missingOrUnknownSyntheticDnsAnswersFailClosed() {
        String url = "https://synthetic.invalid/";
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(
                url, false, host -> new InetAddress[0]));
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(
                url, false, host -> null));
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(
                url, false, host -> new InetAddress[]{null}));
        ValidationException denied = assertThrows(ValidationException.class,
                () -> OutboundUrlGuard.requireAllowed(url, false, host -> {
                    throw new UnknownHostException("synthetic internal DNS detail");
                }));
        assertEquals("Outbound URL host could not be resolved", denied.getMessage());
    }

    @Test
    void explicitlyMappedIpv6AddressesHaveTheSameBlockedIpv4Ranges() throws UnknownHostException {
        for (byte[] blocked : new byte[][]{
                {10, 1, 2, 3}, {127, 0, 0, 1}, {(byte) 172, 20, 0, 9},
                {(byte) 192, (byte) 168, 0, 1}, {(byte) 169, (byte) 254, (byte) 169, (byte) 254},
                {100, 100, 100, (byte) 200}, {(byte) 224, 0, 0, 1}}) {
            Inet6Address mapped = mappedAddress(blocked);
            assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireRoutableAddress(mapped));
        }
        assertDoesNotThrow(() -> OutboundUrlGuard.requireRoutableAddress(mappedAddress(new byte[]{8, 8, 8, 8})));
    }

    @Test
    void explicitLocalOptInRetainsExistingPolicyButNeverBypassesUriSyntax() {
        assertDoesNotThrow(() -> OutboundUrlGuard.requireAllowed("http://127.0.0.1:8080/", true,
                host -> { throw new AssertionError("local opt-in does not pre-resolve"); }));
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(
                "http://identity:synthetic-secret@127.0.0.1/", true));
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed("file:///tmp/test", true));
    }

    private static Inet6Address mappedAddress(byte[] ipv4) throws UnknownHostException {
        byte[] raw = new byte[16];
        raw[10] = (byte) 0xFF;
        raw[11] = (byte) 0xFF;
        System.arraycopy(ipv4, 0, raw, 12, 4);
        return Inet6Address.getByAddress(null, raw, -1);
    }

    private static void assertRejected(String url) {
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireAllowed(url, false), url);
    }

    private static void assertBlockedAddress(byte[] raw) throws UnknownHostException {
        InetAddress address = InetAddress.getByAddress(raw);
        assertThrows(ValidationException.class, () -> OutboundUrlGuard.requireRoutableAddress(address));
    }
}
