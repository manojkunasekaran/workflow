package com.app.api.exception;

/**
 * Manual durable admission is required by policy but is not available.
 * Deliberately carries no caller, tenant, resource, payload or secret details.
 */
public final class ManualAdmissionUnavailableException extends RuntimeException {

    public ManualAdmissionUnavailableException() {
        super("Manual execution admission is unavailable.");
    }
}
