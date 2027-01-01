package com.app.api.exception;

/** Fixed denial thrown before any public form JSON conversion or execution. */
public final class PublicFormPayloadTooLargeException extends RuntimeException {
    public PublicFormPayloadTooLargeException() {
        super("Form response is too large.");
    }
}
