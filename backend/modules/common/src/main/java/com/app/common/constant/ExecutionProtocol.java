package com.app.common.constant;

/** Immutable root and transport identities. Missing or unknown values select neither engine. */
public final class ExecutionProtocol {
    public static final String FIELD = "executionProtocol";
    public static final String LEGACY_V1 = "LEGACY_V1";
    public static final String NATIVE_DURABLE_V1 = "NATIVE_DURABLE_V1";

    private ExecutionProtocol() {
    }
}
