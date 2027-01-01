package com.app.api.config;

import com.app.api.config.properties.WorkflowSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WebConfigCorsTest {

    private static MockHttpServletResponse get(WorkflowSecurityProperties properties, String origin) throws Exception {
        FilterRegistrationBean<CorsFilter> bean = new WebConfig().corsFilterRegistrationBean(properties);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/rest/workflows");
        request.addHeader("Origin", origin);
        MockHttpServletResponse response = new MockHttpServletResponse();
        bean.getFilter().doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void noOriginsConfiguredMeansNoCrossOriginAccess() throws Exception {
        assertFalse(new WebConfig().corsFilterRegistrationBean(new WorkflowSecurityProperties()).isEnabled());
        MockHttpServletResponse response = get(new WorkflowSecurityProperties(), "https://evil.example");

        assertNull(response.getHeader("Access-Control-Allow-Origin"));
        assertNull(response.getHeader("Access-Control-Allow-Credentials"));
    }

    @Test
    void listedOriginGetsItsOwnOriginAndCredentials() throws Exception {
        WorkflowSecurityProperties properties = new WorkflowSecurityProperties();
        properties.getCors().setAllowedOrigins(List.of("https://partner.example"));

        MockHttpServletResponse allowed = get(properties, "https://partner.example");
        assertEquals("https://partner.example", allowed.getHeader("Access-Control-Allow-Origin"));
        assertEquals("true", allowed.getHeader("Access-Control-Allow-Credentials"));

        MockHttpServletResponse other = get(properties, "https://evil.example");
        assertNull(other.getHeader("Access-Control-Allow-Origin"));
        assertNull(other.getHeader("Access-Control-Allow-Credentials"));
    }

    @Test
    void externalLandingRejectsEvenGloballyAllowlistedCrossOriginWithoutChangingProdSlug() throws Exception {
        WorkflowSecurityProperties properties = new WorkflowSecurityProperties();
        properties.getCors().setAllowedOrigins(List.of("https://partner.example"));
        var cors = new WebConfig().corsFilterRegistrationBean(properties).getFilter();
        MockHttpServletRequest preflight = new MockHttpServletRequest("OPTIONS", "/rest/forms/public/test-share/landing/intake");
        preflight.setContextPath("/rest");
        preflight.addHeader("Origin", "https://partner.example");
        preflight.addHeader("Access-Control-Request-Method", "GET");
        preflight.addHeader("Access-Control-Request-Headers", "Authorization");
        var denied = new MockHttpServletResponse();
        cors.doFilter(preflight, denied, new MockFilterChain());
        assertEquals(403, denied.getStatus());
        assertNull(denied.getHeader("Access-Control-Allow-Origin"));
        for (String path : List.of("/rest/forms/public/test-share", "/rest/forms/public/test-share/submit")) {
            var request = new MockHttpServletRequest("GET", path);
            request.setContextPath("/rest");
            request.addHeader("Origin", "https://partner.example");
            var response = new MockHttpServletResponse();
            cors.doFilter(request, response, new MockFilterChain());
            assertEquals("https://partner.example", response.getHeader("Access-Control-Allow-Origin"));
        }
    }

    @Test
    void wildcardOriginIsRefusedAtStartup() {
        WorkflowSecurityProperties properties = new WorkflowSecurityProperties();
        properties.getCors().setAllowedOrigins(List.of("*"));

        assertThrows(IllegalArgumentException.class, () -> new WebConfig().corsFilterRegistrationBean(properties));
    }
}
