package com.app.api.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.app.api.dto.ApiErrorResponse;
import com.app.common.constant.ResponseStatus;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void workflowSourceInterlockReturnsFixedNoStore503() {
        var response = handler.handleWorkflowSourceWriterUnavailable();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().getErrorCode()).isEqualTo("SOURCE_WRITER_UNAVAILABLE");
        assertThat(response.getBody().getMessage()).isEqualTo("Workflow source changes are unavailable.");
    }

    @Test
    void webhookErrorResponseNeverEchoesCallerOrProviderDiagnostic() {
        var response = handler.handleWebhookInbound(new com.app.api.exception.WebhookInboundException(
                HttpStatus.FORBIDDEN, "synthetic-private-token"));
        assertThat(response.getBody().getMessage()).isEqualTo("Webhook verification failed");
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void handlesValidationAndBadRequestExceptionsCleanly() throws Exception {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "req");
        bindingResult.addError(new FieldError("req", "changeNote", "size must be between 0 and 500"));
        MethodParameter param = new MethodParameter(
                GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyTarget", String.class), 0);

        ResponseEntity<ApiErrorResponse> methodArgRes =
                handler.handleMethodArgumentNotValid(new MethodArgumentNotValidException(param, bindingResult));
        assertThat(methodArgRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(methodArgRes.getBody().getStatus()).isEqualTo(ResponseStatus.FAILURE);
        assertThat(methodArgRes.getBody().getErrorCode()).isEqualTo("VALIDATION_ERROR");
        assertThat(methodArgRes.getBody().getMessage()).contains("500");

        ResponseEntity<ApiErrorResponse> jsonRes = handler.handleMessageNotReadable(
                new HttpMessageNotReadableException("bad json", mock(HttpInputMessage.class)));
        assertThat(jsonRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jsonRes.getBody().getMessage()).isEqualTo("Malformed JSON request");

        ResponseEntity<ApiErrorResponse> mismatchRes = handler.handleTypeMismatch(
                new MethodArgumentTypeMismatchException("bad", Integer.class, "version", param, null));
        assertThat(mismatchRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mismatchRes.getBody().getMessage()).contains("version");

        ResponseEntity<ApiErrorResponse> missingParamRes = handler.handleMissingParam(
                new MissingServletRequestParameterException("id", "String"));
        assertThat(missingParamRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missingParamRes.getBody().getMessage()).contains("id");
    }

    @Test
    void handlesSecurityAndGenericExceptionsWithoutLeakingInternals() {
        assertThat(handler.handleResourceNotFound(new ResourceNotFoundException("Workflow", "1")).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(handler.handleUnauthorized(new UnauthorizedException("auth required")).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(handler.handleAccessDenied(new AccessDeniedException("admin only")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(handler.handleValidation(new ValidationException("bad")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(handler.handleMethodNotSupported(new HttpRequestMethodNotSupportedException("DELETE"))
                .getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);

        ResponseEntity<ApiErrorResponse> general = handler.handleGeneral(
                new RuntimeException("SQL syntax error in com.app.internal.Table"));
        assertThat(general.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(general.getBody().getMessage()).isEqualTo("An unexpected error occurred");
        assertThat(general.getBody().getMessage()).doesNotContain("SQL");
        assertThat(general.getBody().getMessage()).doesNotContain("com.app.");
    }

    @Test
    void requestAdviceSuppressesSecretsAndRawCausesInLogsAndResponses() throws Exception {
        String secret = "synthetic-credential\r\nforged log";
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            var mvc = MockMvcBuilders.standaloneSetup(new DiagnosticTestController())
                    .setControllerAdvice(handler).build();
            // Request JSON explicitly (same as axios), not an unspecified negotiated format.
            mvc.perform(post("/diagnostic").contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.APPLICATION_JSON)
                            .content("{\"token\": \"synthetic-credential\""))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message").value("Malformed JSON request"))
                    .andExpect(content().string(not(containsString("synthetic-credential"))));

            MethodParameter param = new MethodParameter(
                    GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyTarget", String.class), 0);
            var badParam = handler.handleTypeMismatch(new MethodArgumentTypeMismatchException(
                    secret, Integer.class, "version", param, new IllegalArgumentException(secret)));
            assertThat(badParam.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(badParam.getBody().getMessage()).isEqualTo("Invalid value for parameter 'version'");
            var injectedName = handler.handleTypeMismatch(new MethodArgumentTypeMismatchException(
                    secret, Integer.class, secret, param, null));
            assertThat(injectedName.getBody().getMessage()).isEqualTo("Invalid parameter value");

            var binding = new BeanPropertyBindingResult(new Object(), "request");
            binding.addError(new FieldError("request", "password", secret, false, null, null, secret));
            binding.addError(new FieldError("request", "changeNote", "changeNote must not exceed 500 characters"));
            var validation = handler.handleMethodArgumentNotValid(new MethodArgumentNotValidException(param, binding));
            assertThat(validation.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(validation.getBody().getMessage()).isEqualTo(
                    "Validation failed; changeNote must not exceed 500 characters");
            var illegal = handler.handleIllegalArgument(new IllegalArgumentException(secret));
            assertThat(illegal.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(illegal.getBody().getMessage()).isEqualTo("Invalid request");
            var generic = handler.handleGeneral(new RuntimeException(secret, new IllegalStateException(secret)));
            assertThat(generic.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(generic.getBody().getMessage()).isEqualTo("An unexpected error occurred");

            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                    "Malformed request payload", "Invalid parameter", "Invalid parameter",
                    "Request validation failed", "Bad request", "Unexpected request error");
            assertThat(appender.list).allSatisfy(event -> {
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).doesNotContain("synthetic-credential", "forged log");
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @RestController
    static class DiagnosticTestController {
        @PostMapping("/diagnostic")
        public void receive(@RequestBody DiagnosticPayload payload) {}
    }

    record DiagnosticPayload(String token) {}

    @SuppressWarnings("unused")
    private static void dummyTarget(String arg) {
    }
}
