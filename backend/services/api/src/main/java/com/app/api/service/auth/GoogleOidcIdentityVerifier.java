package com.app.api.service.auth;

import com.app.common.exception.ValidationException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyOperation;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Google-specific OpenID Connect relying-party ID token verification. Nimbus
 * performs JOSE signature verification; the caller supplies the configured
 * OAuth client and browser-bound nonce, never an issuer or key location.
 * No tokeninfo request, unsigned fallback, provider redirects or token logging.
 */
final class GoogleOidcIdentityVerifier {

    static final URI JWKS = URI.create("https://www.googleapis.com/oauth2/v3/certs");
    private static final Set<String> GOOGLE_ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");
    private static final Set<String> ALLOWED_JOSE_HEADERS = Set.of("alg", "kid", "typ");
    private static final int MAX_JWT_CHARS = 16 * 1024;
    private static final int MAX_ACCESS_TOKEN_CHARS = 8192;
    private static final int MAX_JWKS_BYTES = 64 * 1024;
    private static final int MAX_JWKS_KEYS = 32;
    private static final long MAX_CACHE_SECONDS = 300;
    private static final long MIN_REFRESH_NANOS = Duration.ofSeconds(5).toNanos();
    private static final Duration MAX_ISSUED_AGE = Duration.ofMinutes(10);
    private static final Duration MAX_TOKEN_LIFETIME = Duration.ofHours(2);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16)
                    .maxStringLength(16 * 1024).maxNumberLength(20).build())
            .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final RestTemplate transport;
    private final Clock clock;
    private final LongSupplier monotonic;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile CachedKeys cached;
    // These two fields are guarded by refreshLock.
    private boolean attempted;
    private long lastAttempt;

    GoogleOidcIdentityVerifier(RestTemplate transport) {
        this(transport, Clock.systemUTC(), System::nanoTime);
    }

    GoogleOidcIdentityVerifier(RestTemplate transport, Clock clock, LongSupplier monotonic) {
        this.transport = Objects.requireNonNull(transport);
        this.clock = Objects.requireNonNull(clock);
        this.monotonic = Objects.requireNonNull(monotonic);
    }

    record Identity(String subject, String email, boolean emailVerified) {
        @Override public String toString() { return "VerifiedGoogleIdClaims[redacted]"; }
    }

    private record CachedKeys(Map<String, RSAPublicKey> keys, long fetchedAt, long lifetime) {
        boolean fresh(long now) {
            long elapsed = now - fetchedAt;
            return elapsed >= 0 && elapsed < lifetime;
        }
    }
    private record FetchedKeys(Map<String, RSAPublicKey> keys, long cacheSeconds) {}

    Identity verify(String compact, String accessToken, String clientId, String expectedNonce) {
        try {
            require(compact != null && compact.length() <= MAX_JWT_CHARS
                    && validAccessToken(accessToken) && clientId != null && !clientId.isBlank()
                    && clientId.length() <= 512 && AuthTokens.isCanonicalToken(expectedNonce));
            String[] parts = compact.split("\\.", -1);
            require(parts.length == 3);
            byte[] headerBytes = canonicalSegment(parts[0]);
            byte[] claimsBytes = canonicalSegment(parts[1]);
            canonicalSegment(parts[2]);
            JsonNode rawHeader = object(headerBytes);
            var names = new HashSet<String>();
            rawHeader.fieldNames().forEachRemaining(names::add);
            require(ALLOWED_JOSE_HEADERS.containsAll(names)
                    && "RS256".equals(text(rawHeader, "alg", 16, true)));
            String kid = text(rawHeader, "kid", 128, true);
            require(kid.matches("[A-Za-z0-9_-]{1,128}"));
            require(!rawHeader.has("typ") || "JWT".equals(text(rawHeader, "typ", 16, true)));

            SignedJWT jwt = SignedJWT.parse(compact);
            require(JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())
                    && kid.equals(jwt.getHeader().getKeyID()));
            require(jwt.verify(new RSASSAVerifier(resolveKey(kid))));
            // Read strict, non-coercing claim types only after the signature
            // succeeds. Reject duplicate keys/trailing JSON, even signed.
            JsonNode claims = object(claimsBytes);
            require(GOOGLE_ISSUERS.contains(text(claims, "iss", 128, true)));
            JsonNode aud = claims.get("aud");
            boolean audienceMatches = aud != null && ((aud.isTextual() && clientId.equals(aud.textValue()))
                    || (aud.isArray() && aud.size() == 1 && aud.get(0).isTextual()
                        && clientId.equals(aud.get(0).textValue())));
            require(audienceMatches);
            require(!claims.has("azp") || clientId.equals(text(claims, "azp", 512, true)));

            Instant now = clock.instant();
            Instant issued = timestamp(claims, "iat");
            Instant expiry = timestamp(claims, "exp");
            require(now.isBefore(expiry) && expiry.isAfter(issued)
                    && !issued.isAfter(now.plus(CLOCK_SKEW))
                    && !issued.isBefore(now.minus(MAX_ISSUED_AGE))
                    && !expiry.isAfter(issued.plus(MAX_TOKEN_LIFETIME)));
            if (claims.has("nbf")) {
                Instant notBefore = timestamp(claims, "nbf");
                require(!notBefore.isAfter(now.plus(CLOCK_SKEW)) && notBefore.isBefore(expiry));
            }
            String nonce = text(claims, "nonce", 43, true);
            require(AuthTokens.isCanonicalToken(nonce) && constantTime(nonce, expectedNonce));
            if (claims.has("at_hash")) {
                var digest = MessageDigest.getInstance("SHA-256")
                        .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
                String expected = BASE64.encodeToString(Arrays.copyOf(digest, digest.length / 2));
                require(constantTime(text(claims, "at_hash", 64, true), expected));
            }
            String subject = text(claims, "sub", 255, true);
            require(subject.matches("[A-Za-z0-9._:-]{1,255}"));
            String email = text(claims, "email", 320, true);
            require(email.indexOf('@') > 0 && email.indexOf('@') == email.lastIndexOf('@')
                    && email.indexOf('@') < email.length() - 1
                    && email.chars().noneMatch(c -> Character.isISOControl(c) || Character.isWhitespace(c)));
            JsonNode emailVerified = claims.get("email_verified");
            require(emailVerified == null || emailVerified.isBoolean());
            return new Identity(subject, email, emailVerified != null && emailVerified.booleanValue());
        } catch (Exception invalid) {
            // Never attach parser, provider or JOSE messages, which may contain
            // the raw ID token, access token, key headers or identity claims.
            throw unavailable();
        }
    }

    private RSAPublicKey resolveKey(String kid) {
        long now = monotonic.getAsLong();
        CachedKeys snapshot = cached;
        if (snapshot != null && snapshot.fresh(now) && snapshot.keys().containsKey(kid))
            return snapshot.keys().get(kid);
        // Reject concurrent cache misses rather than accumulating blocked request threads.
        if (!refreshLock.tryLock()) {
            throw unavailable();
        }
        try {
            now = monotonic.getAsLong();
            snapshot = cached;
            if (snapshot != null && snapshot.fresh(now) && snapshot.keys().containsKey(kid))
                return snapshot.keys().get(kid);
            if (attempted) {
                long elapsed = now - lastAttempt;
                require(elapsed >= MIN_REFRESH_NANOS);
            }
            attempted = true;
            lastAttempt = now;
            FetchedKeys fetched = fetchKeys();
            require(fetched != null);
            // Cache only within the provider's freshness limit and our hard cap.
            // No stale fallback on failure or unknown kid.
            cached = fetched.cacheSeconds() > 0
                    ? new CachedKeys(fetched.keys(), now, Duration.ofSeconds(fetched.cacheSeconds()).toNanos())
                    : null;
            var key = fetched.keys().get(kid);
            require(key != null);
            return key;
        } finally {
            refreshLock.unlock();
        }
    }

    private FetchedKeys fetchKeys() {
        return transport.execute(JWKS, HttpMethod.GET,
                request -> request.getHeaders().setAccept(List.of(MediaType.APPLICATION_JSON)),
                response -> {
                    require(response.getStatusCode().value() == 200
                            && response.getHeaders().getContentType() != null
                            && "application".equals(response.getHeaders().getContentType().getType())
                            && "json".equals(response.getHeaders().getContentType().getSubtype())
                            && response.getHeaders().getContentLength() <= MAX_JWKS_BYTES);
                    try (var stream = response.getBody()) {
                        byte[] raw = stream.readNBytes(MAX_JWKS_BYTES + 1);
                        require(raw.length > 0 && raw.length <= MAX_JWKS_BYTES);
                        JsonNode source = object(raw);
                        JsonNode keyArray = source.get("keys");
                        require(keyArray != null && keyArray.isArray()
                                && keyArray.size() >= 1 && keyArray.size() <= MAX_JWKS_KEYS);
                        // Reject duplicate key IDs even if an unsupported key type
                        // would subsequently be ignored by the JOSE library.
                        var kids = new HashSet<String>();
                        for (JsonNode row : keyArray) {
                            String kid = text(row, "kid", 128, true);
                            require(kid.matches("[A-Za-z0-9_-]{1,128}") && kids.add(kid));
                        }
                        var set = JWKSet.parse(JSON.writeValueAsString(source));
                        Map<String, RSAPublicKey> keys = new HashMap<>();
                        for (var key : set.getKeys()) {
                            if (!(key instanceof RSAKey rsa) || rsa.isPrivate()
                                    || (key.getKeyUse() != null && !KeyUse.SIGNATURE.equals(key.getKeyUse()))
                                    || (key.getKeyOperations() != null && !key.getKeyOperations().isEmpty()
                                        && !key.getKeyOperations().contains(KeyOperation.VERIFY))
                                    || (key.getAlgorithm() != null && !JWSAlgorithm.RS256.equals(key.getAlgorithm())))
                                continue;
                            require(rsa.size() >= 2048 && rsa.size() <= 8192);
                            require(keys.put(key.getKeyID(), rsa.toRSAPublicKey()) == null);
                        }
                        require(!keys.isEmpty());
                        return new FetchedKeys(Map.copyOf(keys), cacheSeconds(response.getHeaders()));
                    } catch (Exception invalid) {
                        throw unavailable();
                    }
                });
    }

    private static long cacheSeconds(HttpHeaders headers) {
        String cache = headers.getCacheControl();
        if (cache == null) return 0;
        Long ageLimit = null;
        for (String raw : cache.toLowerCase(Locale.ROOT).split(",")) {
            String term = raw.trim();
            if (term.equals("no-store") || term.equals("no-cache") || term.startsWith("no-cache=")) return 0;
            if (term.startsWith("max-age=")) {
                String seconds = term.substring("max-age=".length());
                if (ageLimit != null || !seconds.matches("[0-9]{1,10}")) return 0;
                ageLimit = Long.parseLong(seconds);
            }
        }
        if (ageLimit == null) return 0;
        String age = headers.getFirst("Age");
        if (age != null) {
            if (!age.matches("[0-9]{1,10}")) return 0;
            ageLimit = Math.max(0, ageLimit - Long.parseLong(age));
        }
        return Math.min(MAX_CACHE_SECONDS, ageLimit);
    }

    static boolean validAccessToken(String value) {
        return value != null && !value.isEmpty() && value.length() <= MAX_ACCESS_TOKEN_CHARS
                && value.chars().allMatch(c -> c >= 0x21 && c <= 0x7e);
    }

    private static byte[] canonicalSegment(String value) {
        require(!value.isEmpty() && value.matches("[A-Za-z0-9_-]+"));
        byte[] bytes = Base64.getUrlDecoder().decode(value);
        require(BASE64.encodeToString(bytes).equals(value));
        return bytes;
    }

    private static JsonNode object(byte[] value) throws java.io.IOException {
        JsonNode node = JSON.readTree(value);
        require(node != null && node.isObject());
        return node;
    }

    private static String text(JsonNode object, String key, int limit, boolean nonblank) {
        require(object != null && object.isObject());
        JsonNode node = object.get(key);
        require(node != null && node.isTextual());
        String s = node.textValue();
        require(s.length() <= limit && (!nonblank || !s.isBlank()));
        return s;
    }

    private static Instant timestamp(JsonNode claims, String key) {
        JsonNode node = claims.get(key);
        require(node != null && node.isIntegralNumber() && node.canConvertToLong());
        return Instant.ofEpochSecond(node.longValue());
    }

    private static boolean constantTime(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    private static void require(boolean ok) {
        if (!ok) throw unavailable();
    }

    private static ValidationException unavailable() {
        return new ValidationException("Sign-in could not be completed. Please try again.");
    }
}
