package com.app.api.exception;

/** Fixed rejection for unavailable or saturated execution stream admission. */
public final class ExecutionStreamUnavailableException extends RuntimeException {
    public ExecutionStreamUnavailableException() {
        super("Execution stream unavailable.");
    }
}
