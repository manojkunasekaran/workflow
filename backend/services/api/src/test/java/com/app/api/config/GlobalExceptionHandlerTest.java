package com.app.api.config;

import com.app.api.dto.ApiErrorResponse;
import com.app.common.constant.ResponseStatus;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;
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
import static org.mockito.Mockito.mock;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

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

    @SuppressWarnings("unused")
    private static void dummyTarget(String arg) {
    }
}
