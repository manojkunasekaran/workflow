package com.app.api.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OAuthSignInTransportTest {
    @Test
    void dedicatedTransportDoesNotFollowAnyProviderRedirectForGetOrPost() throws Exception {
        // Actual HTTP client boundary without contacting any external service or using credentials.
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger targetCalls = new AtomicInteger();
        server.createContext("/start", exchange -> {
            try {
                exchange.getRequestBody().close();
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(302, -1);
            } finally {
                exchange.close();
            }
        });
        server.createContext("/target", exchange -> {
            targetCalls.incrementAndGet();
            try {
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var template = new RestTemplateConfig().oauthSignInRestTemplate(new RestTemplateBuilder());
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/start";
            assertEquals(HttpStatus.FOUND, template.exchange(url, HttpMethod.GET,
                    HttpEntity.EMPTY, String.class).getStatusCode());
            assertEquals(HttpStatus.FOUND, template.exchange(url, HttpMethod.POST,
                    HttpEntity.EMPTY, String.class).getStatusCode());
            assertEquals(0, targetCalls.get());
        } finally {
            server.stop(0);
        }
    }
}
