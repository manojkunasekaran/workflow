package com.app.api.config;

import com.app.api.controller.WorkflowExecutionController;
import com.app.api.dto.HumanTaskResponse;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.util.Map;

/** Closed approval decision only; limit raw bytes before JSON materializes an untrusted map. */
@Order(Ordered.HIGHEST_PRECEDENCE)
@ControllerAdvice(assignableTypes = WorkflowExecutionController.class)
public class HumanTaskResponseBodyAdvice extends RequestBodyAdviceAdapter {
    static final int MAX_BODY_BYTES = 4096;

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return WorkflowExecutionController.class.isAssignableFrom(parameter.getContainingClass())
                && parameter.getParameterType() == HumanTaskResponse.class;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter,
                                           Type targetType, Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        if (input.getHeaders().getContentLength() > MAX_BODY_BYTES) throw new TooLarge();
        byte[] bytes = input.getBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) throw new TooLarge();
        InputStream bounded = new ByteArrayInputStream(bytes);
        return new HttpInputMessage() {
            @Override public InputStream getBody() { return bounded; }
            @Override public HttpHeaders getHeaders() { return input.getHeaders(); }
        };
    }

    @ExceptionHandler(TooLarge.class)
    public ResponseEntity<Map<String, String>> handleTooLarge() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("message", "Human approval request too large."));
    }

    static final class TooLarge extends RuntimeException {}
}
