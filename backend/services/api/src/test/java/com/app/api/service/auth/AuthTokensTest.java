package com.app.api.service.auth;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class AuthTokensTest {

    @Test
    void newToken_isUrlSafeWithoutPaddingAndCarries256Bits() {
        String token = AuthTokens.newToken();

        assertThat(token).hasSize(43).matches("[A-Za-z0-9_-]+");
        assertThat(Base64.getUrlDecoder().decode(token)).hasSize(32);
        assertThat(AuthTokens.newToken()).isNotEqualTo(token);
    }

    @Test
    void canonicalTokenRequiresExactLengthAlphabetAndZeroPadBits() {
        assertThat(AuthTokens.isCanonicalToken(AuthTokens.newToken())).isTrue();
        assertThat(AuthTokens.isCanonicalToken("A".repeat(43))).isTrue();
        for (String invalid : new String[]{"", "A".repeat(42), "A".repeat(44),
                "A".repeat(42) + "B", "A".repeat(42) + "=", " A" + "A".repeat(41), "A".repeat(42) + "+"}) {
            assertThat(AuthTokens.isCanonicalToken(invalid)).isFalse();
        }
        assertThat(AuthTokens.isCanonicalToken(null)).isFalse();
    }

    @Test
    void sha256Hex_matchesKnownVector() {
        assertThat(AuthTokens.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void s256Challenge_matchesRfc7636AppendixBVector() {
        assertThat(AuthTokens.s256Challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
                .isEqualTo("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
    }
}
