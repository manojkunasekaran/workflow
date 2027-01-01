package com.app.tests.e2e.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Transport-agnostic HTTP/JSON response returned by {@link E2eApiClient}.
 */
public final class E2eResponse {

    private final int status;
    private final String body;
    private final Map<String, List<String>> headers;
    private final Map<String, String> cookies;
    private final ObjectMapper objectMapper;

    public E2eResponse(
            int status,
            String body,
            Map<String, List<String>> headers,
            Map<String, String> cookies,
            ObjectMapper objectMapper) {
        this.status = status;
        this.body = body != null ? body : "";
        this.headers = headers != null ? headers : Map.of();
        this.cookies = cookies != null ? cookies : Map.of();
        this.objectMapper = objectMapper;
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }

    public Map<String, List<String>> headers() {
        return headers;
    }

    public Map<String, String> cookies() {
        return cookies;
    }

    public String header(String name) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                List<String> values = entry.getValue();
                return (values != null && !values.isEmpty()) ? values.get(0) : null;
            }
        }
        return null;
    }

    public String cookie(String name) {
        return cookies.get(name);
    }

    public boolean is2xx() {
        return status >= 200 && status < 300;
    }

    public JsonNode json() {
        try {
            return objectMapper.readTree(body);
        } catch (Exception ex) {
            throw new AssertionError("Expected valid JSON body for status " + status + " but got: " + body, ex);
        }
    }

    public <T> T as(Class<T> type) {
        try {
            return objectMapper.readValue(body, type);
        } catch (Exception ex) {
            throw new AssertionError("Failed to deserialize response into " + type.getSimpleName() + ": " + body, ex);
        }
    }

    public <T> T as(TypeReference<T> typeRef) {
        try {
            return objectMapper.readValue(body, typeRef);
        } catch (Exception ex) {
            throw new AssertionError("Failed to deserialize response: " + body, ex);
        }
    }

    /**
     * Resolves a dot/bracket path like {@code "workflow.status"} or {@code "content[0].action"}.
     */
    public JsonNode path(String dotPath) {
        JsonNode current = json();
        if (dotPath == null || dotPath.isBlank()) {
            return current;
        }
        for (String segment : dotPath.split("\\.")) {
            if (current == null || current.isMissingNode() || current.isNull()) {
                return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
            }
            int bracketIdx = segment.indexOf('[');
            if (bracketIdx >= 0 && segment.endsWith("]")) {
                String fieldName = segment.substring(0, bracketIdx);
                int index = Integer.parseInt(segment.substring(bracketIdx + 1, segment.length() - 1));
                if (!fieldName.isEmpty()) {
                    current = current.path(fieldName);
                }
                current = current.path(index);
            } else {
                current = current.path(segment);
            }
        }
        return current;
    }

    public String str(String dotPath) {
        JsonNode node = path(dotPath);
        return (node.isMissingNode() || node.isNull()) ? null : node.asText();
    }

    public Integer intVal(String dotPath) {
        JsonNode node = path(dotPath);
        return (node.isMissingNode() || node.isNull()) ? null : node.asInt();
    }

    public Boolean boolVal(String dotPath) {
        JsonNode node = path(dotPath);
        return (node.isMissingNode() || node.isNull()) ? null : node.asBoolean();
    }

    public boolean isNullOrMissing(String dotPath) {
        JsonNode node = path(dotPath);
        return node.isMissingNode() || node.isNull();
    }

    public boolean bodyContainsLower(String needle) {
        return body.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }
}
