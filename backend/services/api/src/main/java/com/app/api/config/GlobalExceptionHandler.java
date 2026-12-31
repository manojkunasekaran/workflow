package com.app.api.config;

import com.app.api.dto.ApiErrorResponse;
import com.app.api.exception.ManualAdmissionUnavailableException;
import com.app.api.exception.McpInboundException;
import com.app.api.exception.WebhookInboundException;
import com.app.common.constant.ResponseStatus;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ManualAdmissionUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleManualAdmissionUnavailable(ManualAdmissionUnavailableException ex) {
        // Fixed, non-resource-specific response; never log request data or driver details.
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("MANUAL_ADMISSION_UNAVAILABLE")
                .error("Service Unavailable")
                .message("Manual execution admission is unavailable.")
                .build();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleResourceNotFound(ResourceNotFoundException ex) {
        log.warn("Resource not found: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("RESOURCE_NOT_FOUND")
                .error("Not Found")
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<ApiErrorResponse> handleUnauthorized(UnauthorizedException ex) {
        log.warn("Unauthorized: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("UNAUTHORIZED")
                .error("Unauthorized")
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(response);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleAccessDenied(AccessDeniedException ex) {
        log.warn("Forbidden: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("FORBIDDEN")
                .error("Forbidden")
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(response);
    }

    @ExceptionHandler(ValidationException.class)
    public ResponseEntity<ApiErrorResponse> handleValidation(ValidationException ex) {
        log.warn("Validation error: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("VALIDATION_ERROR")
                .error("Bad Request")
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .filter(m -> m != null && !m.isBlank())
                .collect(Collectors.joining("; "));
        if (message.isBlank()) {
            message = "Validation failed";
        }
        log.warn("Request validation failed: {}", message);
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("VALIDATION_ERROR")
                .error("Bad Request")
                .message(message)
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMessageNotReadable(HttpMessageNotReadableException ex) {
        log.warn("Malformed request payload: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message("Malformed JSON request")
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        String paramName = ex.getName() != null ? ex.getName() : "parameter";
        log.warn("Invalid parameter '{}': {}", paramName, ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message("Invalid value for parameter '" + paramName + "'")
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingParam(MissingServletRequestParameterException ex) {
        log.warn("Missing parameter '{}'", ex.getParameterName());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message("Missing required parameter '" + ex.getParameterName() + "'")
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNoResourceFound(NoResourceFoundException ex) {
        log.warn("Resource not found: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("RESOURCE_NOT_FOUND")
                .error("Not Found")
                .message("Not Found")
                .build();
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("Method not allowed: {}", ex.getMethod());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("METHOD_NOT_ALLOWED")
                .error("Method Not Allowed")
                .message("Method not allowed")
                .build();
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(response);
    }

    @ExceptionHandler(McpInboundException.class)
    public ResponseEntity<ApiErrorResponse> handleMcpInbound(McpInboundException ex) {
        log.warn("MCP inbound rejected: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("MCP_INBOUND_REJECTED")
                .error(ex.getStatus().getReasonPhrase())
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(ex.getStatus()).body(response);
    }

    @ExceptionHandler(WebhookInboundException.class)
    public ResponseEntity<ApiErrorResponse> handleWebhookInbound(WebhookInboundException ex) {
        log.warn("Webhook inbound rejected: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("WEBHOOK_INBOUND_REJECTED")
                .error(ex.getStatus().getReasonPhrase())
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(ex.getStatus()).body(response);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorResponse> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("Bad request: {}", ex.getMessage());
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleGeneral(Exception ex) {
        log.error("Unexpected error: {}", ex.getMessage(), ex);
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("INTERNAL_ERROR")
                .error("Internal Server Error")
                .message("An unexpected error occurred")
                .build();
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }
}
