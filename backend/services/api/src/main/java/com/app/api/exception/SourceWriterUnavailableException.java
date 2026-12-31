package com.app.api.exception;

/** Fixed denial while the guarded member writer is not available. */
public final class SourceWriterUnavailableException extends RuntimeException {
    public SourceWriterUnavailableException() {
        super("Organization member changes are unavailable.");
    }
}
