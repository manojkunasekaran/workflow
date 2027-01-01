package com.app.api.config;

import com.app.api.dto.ApiErrorResponse;
import com.app.api.exception.CredentialMutationRejected;
import com.app.api.exception.ManualAdmissionUnavailableException;
import com.app.api.exception.RootAdmissionUnavailableException;
import com.app.api.exception.SourceWriterUnavailableException;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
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
import org.springframework.http.MediaType;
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

import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    // Never serialize binding errors themselves: rejected values and validator messages
    // may contain submitted credentials. Preserve only reviewed static messages.
    private static final Set<String> SAFE_VALIDATION_MESSAGES = Set.of(
            "changeNote must not exceed 500 characters",
            "note must not exceed 500 characters",
            "must not be blank", "must not be null", "must not be empty",
            "must be a well-formed email address", "must be greater than 0",
            "must be greater than or equal to 0", "must be less than or equal to 0",
            "size must be between 0 and 500");
    private static final Pattern PARAMETER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");

    private static String safeValidationMessage(String message) {
        if (message != null && message.length() <= 80
                && SAFE_VALIDATION_MESSAGES.contains(message)) {
            return message;
        }
        return "Validation failed";
    }

    private static String safeParameterName(String name) {
        return name != null && PARAMETER_NAME.matcher(name).matches() ? name : null;
    }


    @ExceptionHandler(SourceWriterUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleSourceWriterUnavailable(SourceWriterUnavailableException ex) {
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("SOURCE_WRITER_UNAVAILABLE")
                .error("Service Unavailable")
                .message("Organization member changes are unavailable.")
                .build();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response);
    }

    @ExceptionHandler(WorkflowSourceWriterUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleWorkflowSourceWriterUnavailable() {
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("SOURCE_WRITER_UNAVAILABLE")
                .error("Service Unavailable")
                .message("Workflow source changes are unavailable.")
                .build();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response);
    }

    @ExceptionHandler(RootAdmissionUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleRootAdmissionUnavailable(RootAdmissionUnavailableException ex) {
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("ROOT_ADMISSION_UNAVAILABLE")
                .error("Service Unavailable")
                .message("New workflow execution admission is unavailable.")
                .build();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response);
    }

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
        log.warn("Resource not found");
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
        log.warn("Unauthorized request");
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
        log.warn("Forbidden request");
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
        log.warn("Validation error");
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
                .map(GlobalExceptionHandler::safeValidationMessage)
                .distinct()
                .limit(5)
                .collect(Collectors.joining("; "));
        if (message.isBlank()) {
            message = "Validation failed";
        }
        log.warn("Request validation failed");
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
        log.warn("Malformed request payload");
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
        String paramName = safeParameterName(ex.getName());
        log.warn("Invalid parameter");
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message(paramName == null ? "Invalid parameter value" : "Invalid value for parameter '" + paramName + "'")
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingParam(MissingServletRequestParameterException ex) {
        String paramName = safeParameterName(ex.getParameterName());
        log.warn("Missing required parameter");
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message(paramName == null ? "Missing required parameter" : "Missing required parameter '" + paramName + "'")
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNoResourceFound(NoResourceFoundException ex) {
        log.warn("Resource not found");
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
        log.warn("Method not allowed");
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
        log.warn("MCP inbound rejected");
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
        log.warn("Webhook inbound rejected");
        String message = switch (ex.getStatus()) {
            case NOT_FOUND -> "Webhook not found";
            case UNAUTHORIZED, FORBIDDEN -> "Webhook verification failed";
            case PAYLOAD_TOO_LARGE -> "Webhook payload too large";
            case METHOD_NOT_ALLOWED -> "Webhook method not supported";
            case SERVICE_UNAVAILABLE -> "Webhook unavailable";
            default -> "Webhook request rejected";
        };
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("WEBHOOK_INBOUND_REJECTED")
                .error(ex.getStatus().getReasonPhrase())
                .message(message)
                .build();
        return ResponseEntity.status(ex.getStatus()).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Content-Type-Options", "nosniff")
                .header("Referrer-Policy", "no-referrer")
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .body(response);
    }

    @ExceptionHandler(CredentialMutationRejected.class)
    public ResponseEntity<ApiErrorResponse> handleCredentialMutationRejected(CredentialMutationRejected ex) {
        HttpStatus status = ex.reason() == CredentialMutationRejected.Reason.CONFLICT
                ? HttpStatus.CONFLICT : HttpStatus.SERVICE_UNAVAILABLE;
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("CREDENTIAL_WRITE_" + ex.reason().name())
                .error(status.getReasonPhrase())
                .message(ex.getMessage())
                .build();
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(response);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorResponse> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("Bad request");
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("BAD_REQUEST")
                .error("Bad Request")
                .message("Invalid request")
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleGeneral(Exception ex) {
        log.error("Unexpected request error");
        ApiErrorResponse response = ApiErrorResponse.builder()
                .status(ResponseStatus.FAILURE)
                .errorCode("INTERNAL_ERROR")
                .error("Internal Server Error")
                .message("An unexpected error occurred")
                .build();
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }
}
