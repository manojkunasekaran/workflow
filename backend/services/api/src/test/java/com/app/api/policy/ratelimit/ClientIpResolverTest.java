package com.app.api.policy.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientIpResolverTest {

    @Test
    void usesHeaderWhenPresent() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Real-IP", "203.0.113.5");

        assertEquals("203.0.113.5", ClientIpResolver.resolve(request, "X-Real-IP"));
    }

    @Test
    void usesFirstEntryOfAListedHeader() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Real-IP", " 203.0.113.5 , 10.0.0.2");

        assertEquals("203.0.113.5", ClientIpResolver.resolve(request, "X-Real-IP"));
    }

    @Test
    void fallsBackToRemoteAddressWhenHeaderAbsent() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.7");

        assertEquals("198.51.100.7", ClientIpResolver.resolve(request, "X-Real-IP"));
    }

    @Test
    void fallsBackToRemoteAddressWhenHeaderNameIsBlankOrNull() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.7");
        request.addHeader("X-Real-IP", "203.0.113.5");

        assertEquals("198.51.100.7", ClientIpResolver.resolve(request, " "));
        assertEquals("198.51.100.7", ClientIpResolver.resolve(request, null));
    }
}
