package com.app.api.exception;

/** Closed error vocabulary: never carry driver/provider diagnostics or credential fields. */
public final class CredentialMutationRejected extends RuntimeException {

    public enum Reason {
        CONFLICT, UNAVAILABLE
    }

    private final Reason reason;

    public CredentialMutationRejected(Reason reason) {
        super(switch (reason) {
            case CONFLICT -> "The credential changed. Refresh before trying again.";
            case UNAVAILABLE -> "Credential changes are temporarily unavailable.";
        });
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
