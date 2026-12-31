package com.app.api.config;

import com.app.api.controller.PublicFormController;
import com.app.api.dto.form.FormSubmitRequest;
import com.app.api.exception.PublicFormPayloadTooLargeException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

/**
 * Bound raw bytes in anonymous PROD/TEST form POSTs before a JSON converter
 * materializes arbitrary answer maps. MVC handler scoping avoids raw URL matching.
 */
@ControllerAdvice(assignableTypes = PublicFormController.class)
public class PublicFormBodyLimitAdvice extends RequestBodyAdviceAdapter {

    static final int ABSOLUTE_MAX_BODY_BYTES = 4 * 1024 * 1024;
    private final int maxBodyBytes;

    public PublicFormBodyLimitAdvice(@Value("${workflow.api.form.max-body-bytes:1048576}") int maxBodyBytes) {
        // Reject invalid configuration at startup rather than silently allowing unbounded reads.
        if (maxBodyBytes <= 0 || maxBodyBytes > ABSOLUTE_MAX_BODY_BYTES) {
            throw new IllegalArgumentException("Public form body limit must be between 1 byte and 4 MiB");
        }
        this.maxBodyBytes = maxBodyBytes;
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return PublicFormController.class.isAssignableFrom(parameter.getContainingClass())
                && parameter.getParameterType() == FormSubmitRequest.class;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage, MethodParameter parameter,
                                           Type targetType,
                                           Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        // Content-Length alone is not trustworthy or present on every request.
        if (inputMessage.getHeaders().getContentLength() > maxBodyBytes) {
            throw new PublicFormPayloadTooLargeException();
        }
        byte[] bytes = inputMessage.getBody().readNBytes(maxBodyBytes + 1);
        if (bytes.length > maxBodyBytes) {
            throw new PublicFormPayloadTooLargeException();
        }
        // Only the bounded body can reach the converter; retain normal encoding/header semantics.
        InputStream bounded = new ByteArrayInputStream(bytes);
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return bounded;
            }

            @Override
            public HttpHeaders getHeaders() {
                return inputMessage.getHeaders();
            }
        };
    }
}
