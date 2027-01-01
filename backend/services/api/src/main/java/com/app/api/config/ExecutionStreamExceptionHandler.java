package com.app.api.config;

import com.app.api.controller.WorkflowExecutionController;
import com.app.api.exception.ExecutionStreamUnavailableException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** SSE clients cannot consume the application's ordinary JSON error contract. */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = WorkflowExecutionController.class)
public class ExecutionStreamExceptionHandler {
    @ExceptionHandler(ExecutionStreamUnavailableException.class)
    public ResponseEntity<Void> unavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore()).build();
    }
}
