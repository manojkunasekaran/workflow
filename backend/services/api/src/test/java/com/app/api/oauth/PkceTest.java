package com.app.api.oauth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PkceTest {

    /** Test vector from RFC 7636, Appendix B. */
    @Test
    void s256ChallengeMatchesRfcVector() {
        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";

        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challengeS256(verifier));
    }

    @Test
    void newVerifierIsUnreservedAndHas43Characters() {
        String verifier = Pkce.newVerifier();

        assertEquals(43, verifier.length());
        assertTrue(verifier.matches("[A-Za-z0-9_-]+"), verifier);
        assertNotEquals(verifier, Pkce.newVerifier());
    }
}
