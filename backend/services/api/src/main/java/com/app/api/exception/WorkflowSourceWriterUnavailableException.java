package com.app.api.exception;

/** Fixed denial while coordinated workflow source mutation is unavailable. */
public final class WorkflowSourceWriterUnavailableException extends RuntimeException {
    public WorkflowSourceWriterUnavailableException() {
        super("Workflow source changes are unavailable.");
    }
}
