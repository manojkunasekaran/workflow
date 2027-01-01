package com.app.api.exception;

/** Fixed, non-resource-specific denial while global API durable root admission is unavailable. */
public final class RootAdmissionUnavailableException extends RuntimeException {
    public RootAdmissionUnavailableException() {
        super("New workflow execution admission is unavailable.");
    }
}
