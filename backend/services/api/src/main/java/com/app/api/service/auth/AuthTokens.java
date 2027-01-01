package com.app.api.service.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Token and hashing primitives for sessions and OAuth (JDK standard library only).
 */
public final class AuthTokens {

    /** 32 random bytes = 256 bits of entropy, encoded as 43 URL-safe characters. */
    private static final int TOKEN_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final java.util.regex.Pattern CANONICAL_TOKEN =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private AuthTokens() {
    }

    /** Returns a new unguessable token. Also used as the PKCE code_verifier (RFC 7636 allows 43 to 128 characters). */
    public static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return URL_ENCODER.encodeToString(bytes);
    }

    /**
     * Exactly 32 bytes of unpadded Base64URL, including zero unused pad bits.
     * Reject alternate spellings, whitespace and oversized values before hashing.
     */
    public static boolean isCanonicalToken(String value) {
        return value != null && value.length() == 43
                && CANONICAL_TOKEN.matcher(value).matches();
    }

    /** Lower-case hex SHA-256 of the UTF-8 bytes of the value. */
    public static String sha256Hex(String value) {
        return HexFormat.of().formatHex(sha256(value.getBytes(StandardCharsets.UTF_8)));
    }

    /** PKCE code_challenge for code_challenge_method=S256 (RFC 7636, section 4.2). */
    public static String s256Challenge(String codeVerifier) {
        return URL_ENCODER.encodeToString(sha256(codeVerifier.getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * Bind the OIDC nonce to the independently random state and secret PKCE verifier.
     * Both existing __Host- proof cookies are required at callback; the nonce is
     * non-reversible and never needs a new browser cookie or persisted credential.
     */
    static String oidcNonce(String state, String codeVerifier) {
        if (!isCanonicalToken(state) || !isCanonicalToken(codeVerifier)) {
            throw new IllegalArgumentException("Invalid sign-in proof");
        }
        String bound = "wap-google-oidc-nonce-v1." + state + "." + codeVerifier;
        return URL_ENCODER.encodeToString(sha256(bound.getBytes(StandardCharsets.US_ASCII)));
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available on this JVM", ex);
        }
    }
}
