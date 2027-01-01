package com.app.api.config;

import com.app.api.controller.PublicFormController;
import com.app.api.dto.ApiErrorResponse;
import com.app.api.exception.ManualAdmissionUnavailableException;
import com.app.api.exception.RootAdmissionUnavailableException;
import com.app.api.exception.PublicFormPayloadTooLargeException;
import com.app.common.constant.ResponseStatus;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * The anonymous PROD and TEST form endpoints must not disclose exception text,
 * field errors, workflow/task IDs, tokens or rejected values. Deliberately
 * scoped to this controller; authenticated API validation remains unchanged.
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = PublicFormController.class)
public class PublicFormExceptionHandler {

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> notFound() {
        return fixed(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Form or session unavailable.");
    }

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<ApiErrorResponse> unauthorized() {
        return fixed(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Form or session unavailable.");
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> forbidden() {
        return fixed(HttpStatus.FORBIDDEN, "FORBIDDEN", "Form or session unavailable.");
    }

    @ExceptionHandler({ValidationException.class, MethodArgumentNotValidException.class})
    public ResponseEntity<ApiErrorResponse> validation() {
        // A validation exception can also be raised after persistence/dispatch.
        return fixed(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Unable to confirm the form request.");
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, IllegalArgumentException.class})
    public ResponseEntity<ApiErrorResponse> malformed() {
        return fixed(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Unable to confirm the form request.");
    }

    @ExceptionHandler(PublicFormPayloadTooLargeException.class)
    public ResponseEntity<ApiErrorResponse> payloadTooLarge() {
        return fixed(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Form response is too large.");
    }

    @ExceptionHandler(RootAdmissionUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> rootUnavailable() {
        return fixed(HttpStatus.SERVICE_UNAVAILABLE, "ROOT_ADMISSION_UNAVAILABLE",
                "New workflow execution admission is unavailable.");
    }

    @ExceptionHandler(ManualAdmissionUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> manualUnavailable() {
        return fixed(HttpStatus.SERVICE_UNAVAILABLE, "MANUAL_ADMISSION_UNAVAILABLE",
                "Manual execution admission is unavailable.");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> unexpected() {
        return fixed(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "Unable to confirm the form request.");
    }

    private ResponseEntity<ApiErrorResponse> fixed(HttpStatus status, String code, String message) {
        // Only closed, server-defined values. Never log a throwable or context values here.
        if (status.is5xxServerError()) {
            log.error("Public form request failed: {}", code);
        } else {
            log.warn("Public form request rejected: {}", code);
        }
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(ApiErrorResponse.builder().status(ResponseStatus.FAILURE)
                        .errorCode(code).error(status.getReasonPhrase()).message(message).build());
    }
}
