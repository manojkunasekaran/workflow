package com.app.api.service.auth;

import com.app.common.exception.ValidationException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.app.api.service.auth.GoogleOidcTestFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class GoogleOidcIdentityVerifierTest {
    private static final Instant NOW = Instant.parse("2027-01-01T12:30:00Z");
    private final RestTemplate transport = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(transport).build();
    private final AtomicLong ticks = new AtomicLong();
    private final GoogleOidcIdentityVerifier verifier = new GoogleOidcIdentityVerifier(transport,
            Clock.fixed(NOW, ZoneOffset.UTC), ticks::get);

    @Test
    void acceptsOnlySignedCorrectIssuerAudienceNonceSubjectAndAccessHash() throws Exception {
        var key = key("fixture-key");
        expectKeys(jwks(key), "public, max-age=600");
        String valid = signed(key, key.getKeyID(), claims(NOW, NONCE).claim("at_hash", accessHash(ACCESS)).build());
        var identity = verifier.verify(valid, ACCESS, CLIENT, NONCE);
        assertThat(identity.subject()).isEqualTo(SUBJECT);
        assertThat(identity.email()).isEqualTo(EMAIL);
        assertThat(identity.emailVerified()).isTrue();
        assertThat(identity.toString()).doesNotContain(SUBJECT, EMAIL, ACCESS);
        // Google's documented historical issuer spelling is a fixed alias only,
        // never accepted from an arbitrary host or from a token-selected JWKS.
        String googleAlias = signed(key, key.getKeyID(), claims(NOW, NONCE).issuer("accounts.google.com").build());
        assertThat(verifier.verify(googleAlias, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        var falseEmail = signed(key, key.getKeyID(), claims(NOW, NONCE).claim("email_verified", false).build());
        assertThat(verifier.verify(falseEmail, ACCESS, CLIENT, NONCE).emailVerified()).isFalse();
        assertThatThrownBy(() -> verifier.verify(valid, "different-access", CLIENT, NONCE))
                .isInstanceOf(ValidationException.class).hasNoCause();
        server.verify();
    }

    @Test
    void rejectsWrongIssuerAudienceNonceExpiryAzpClaimsAndSignatureWithoutWeakFallback() throws Exception {
        var key = key("fixture-key");
        var other = key("untrusted-key");
        expectKeys(jwks(key), "max-age=300");
        var valid = signed(key, key.getKeyID(), claims(NOW, NONCE).build());
        assertThat(verifier.verify(valid, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        var invalidClaims = List.of(
                claims(NOW, NONCE).issuer("https://accounts.google.com.evil.invalid").build(),
                claims(NOW, NONCE).audience("another-client").build(),
                claims(NOW, NONCE).audience(List.of(CLIENT, "another-client")).build(),
                claims(NOW, NONCE).claim("azp", "another-client").build(),
                claims(NOW, "A".repeat(43)).build(),
                claims(NOW, NONCE).expirationTime(Date.from(NOW)).build(),
                claims(NOW, NONCE).issueTime(Date.from(NOW.minusSeconds(601))).build(),
                claims(NOW, NONCE).issueTime(Date.from(NOW.plusSeconds(31))).build(),
                claims(NOW, NONCE).notBeforeTime(Date.from(NOW.plusSeconds(31))).build(),
                claims(NOW, NONCE).expirationTime(Date.from(NOW.plusSeconds(7201))).build(),
                claims(NOW, NONCE).subject("").build(),
                claims(NOW, NONCE).claim("email_verified", "true").build(),
                claims(NOW, NONCE).claim("at_hash", "wrong").build());
        for (var claims : invalidClaims) {
            assertRejected(signed(key, key.getKeyID(), claims));
        }
        assertRejected(signed(other, key.getKeyID(), claims(NOW, NONCE).build()));
        assertRejected(signed(other, other.getKeyID(), claims(NOW, NONCE).build()));
        server.verify();
    }

    @Test
    void rejectsUnsignedHmacOrHeaderSelectedKeyBeforeAnyNetwork() throws Exception {
        // The mock transport has no expectations; any request is a test failure.
        var hmac = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("fixture")
                .type(JOSEObjectType.JWT).build(), claims(NOW, NONCE).build());
        hmac.sign(new MACSigner(new byte[32]));
        assertRejected(hmac.serialize());
        assertRejected(new com.nimbusds.jwt.PlainJWT(claims(NOW, NONCE).build()).serialize());
        var key = key("fixture");
        var injected = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("fixture")
                .jwkURL(java.net.URI.create("https://attacker.invalid/jwks")).build(), claims(NOW, NONCE).build());
        injected.sign(new com.nimbusds.jose.crypto.RSASSASigner(key));
        assertRejected(injected.serialize());
        assertRejected("x".repeat(16 * 1024 + 1));
        server.verify();
    }

    @Test
    void duplicateSignedClaimsRejectEvenWithCorrectSignature() throws Exception {
        var key = key("fixture");
        expectKeys(jwks(key), "max-age=300");
        var valid = signed(key, key.getKeyID(), claims(NOW, NONCE).build());
        assertThat(verifier.verify(valid, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        var claims = claims(NOW, NONCE).build().toString();
        String duplicate = claims.substring(0, claims.length() - 1) + ",\"sub\":\"forged\"}";
        var jws = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                new Payload(duplicate));
        jws.sign(new com.nimbusds.jose.crypto.RSASSASigner(key));
        assertRejected(jws.serialize());
        server.verify();
    }

    @Test
    void rotatesFixedKeysWithBoundedFreshnessAndRejectsExpiredCacheOnFailure() throws Exception {
        var first = key("first");
        var second = key("second");
        expectKeys(jwks(first), "max-age=60");
        expectKeys(jwks(second), "max-age=60");
        server.expect(requestTo(GoogleOidcIdentityVerifier.JWKS.toString())).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        String before = signed(first, first.getKeyID(), claims(NOW, NONCE).build());
        String after = signed(second, second.getKeyID(), claims(NOW, NONCE).build());
        assertThat(verifier.verify(before, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        // Unknown ID cannot repeatedly trigger provider requests during the minimum refresh interval.
        assertRejected(after);
        ticks.addAndGet(Duration.ofSeconds(5).toNanos());
        assertThat(verifier.verify(after, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        assertRejected(before);
        ticks.addAndGet(Duration.ofSeconds(61).toNanos());
        assertRejected(after);
        server.verify();
    }

    @Test
    void concurrentColdCacheMissDoesNotBlockBehindInFlightRefresh() throws Exception {
        var key = key("fixture-concurrent");
        String valid = signed(key, key.getKeyID(), claims(NOW, NONCE).build());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var headers = new HttpHeaders();
        headers.setCacheControl("max-age=300");
        headers.setContentType(MediaType.APPLICATION_JSON);
        server.expect(requestTo(GoogleOidcIdentityVerifier.JWKS.toString()))
                .andExpect(method(HttpMethod.GET))
                .andRespond(request -> {
                    entered.countDown();
                    awaitRelease(release);
                    return withSuccess(jwks(key), MediaType.APPLICATION_JSON)
                            .headers(headers).createResponse(request);
                });

        try (var pool = Executors.newFixedThreadPool(2)) {
            try {
                var first = pool.submit(() -> verifier.verify(valid, ACCESS, CLIENT, NONCE));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                // The real lock is held by a distinct worker that cannot finish
                // refreshing until release. The second worker must independently
                // fail closed before that latch is opened.
                var second = pool.submit(() -> assertRejected(valid));
                second.get(5, TimeUnit.SECONDS);
                assertThat(first.isDone()).isFalse();
                release.countDown();
                assertThat(first.get(10, TimeUnit.SECONDS).subject()).isEqualTo(SUBJECT);
                assertThat(verifier.verify(valid, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
            } finally {
                release.countDown();
            }
        }
        server.verify();
    }

    @Test
    void failedRefreshUnlocksAcrossThreadsWithoutExpiredKeyFallback() throws Exception {
        var first = key("expired");
        var second = key("replacement");
        String expired = signed(first, first.getKeyID(), claims(NOW, NONCE).build());
        String rotated = signed(second, second.getKeyID(), claims(NOW, NONCE).build());
        expectKeys(jwks(first), "max-age=5");
        server.expect(requestTo(GoogleOidcIdentityVerifier.JWKS.toString()))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        expectKeys(jwks(second), "max-age=300");
        assertThat(verifier.verify(expired, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        ticks.addAndGet(Duration.ofSeconds(6).toNanos());

        try (var pool = Executors.newSingleThreadExecutor()) {
            // Provider fails while this distinct worker owns the refresh lock.
            pool.submit(() -> assertRejected(expired)).get(10, TimeUnit.SECONDS);
            assertRejected(expired); // failed refresh remains rate-limited
            ticks.addAndGet(Duration.ofSeconds(5).toNanos());
            // Main test thread cannot reenter a ReentrantLock accidentally left
            // held by the previous worker. Recovery also requires a fresh key.
            assertThat(verifier.verify(rotated, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
            assertRejected(expired);
        }
        server.verify();
    }

    private static void awaitRelease(CountDownLatch release) throws java.io.IOException {
        try {
            if (!release.await(15, TimeUnit.SECONDS)) {
                throw new java.io.IOException("Synthetic refresh release timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException("Synthetic refresh interrupted");
        }
    }

    @Test
    void providerMaxAgeIsCappedAndNoStoreIsNotReused() throws Exception {
        var key = key("fixture-key");
        expectKeys(jwks(key), "max-age=3600");
        expectKeys(jwks(key), "no-store, max-age=3600");
        expectKeys(jwks(key), "max-age=60");
        String valid = signed(key, key.getKeyID(), claims(NOW, NONCE).build());
        assertThat(verifier.verify(valid, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        ticks.addAndGet(Duration.ofSeconds(301).toNanos());
        assertThat(verifier.verify(valid, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        // No-store means a subsequent login cannot retain that response.
        assertRejected(valid);
        ticks.addAndGet(Duration.ofSeconds(5).toNanos());
        assertThat(verifier.verify(valid, ACCESS, CLIENT, NONCE).subject()).isEqualTo(SUBJECT);
        server.verify();
    }

    @Test
    void duplicateAndOversizedJwksFailClosed() throws Exception {
        var key = key("fixture");
        expectKeys(jwks(key, key), "max-age=300");
        expectKeys("x".repeat(64 * 1024 + 1), "max-age=300");
        var valid = signed(key, key.getKeyID(), claims(NOW, NONCE).build());
        assertRejected(valid);
        ticks.addAndGet(Duration.ofSeconds(5).toNanos());
        assertRejected(valid);
        server.verify();
    }

    private void expectKeys(String json, String cache) {
        var headers = new HttpHeaders();
        headers.setCacheControl(cache);
        headers.setContentType(MediaType.APPLICATION_JSON);
        server.expect(requestTo(GoogleOidcIdentityVerifier.JWKS.toString()))
                .andExpect(method(HttpMethod.GET))
                .andExpect(request -> assertThat(request.getHeaders().containsKey(HttpHeaders.AUTHORIZATION)).isFalse())
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON).headers(headers));
    }

    private void assertRejected(String token) {
        assertThatThrownBy(() -> verifier.verify(token, ACCESS, CLIENT, NONCE))
                .isInstanceOf(ValidationException.class).hasNoCause()
                .hasMessage("Sign-in could not be completed. Please try again.");
    }
}
