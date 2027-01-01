package com.app.api.config.properties;

import com.app.api.config.AuthProperties;
import com.app.common.auth.AuthMode;

/** Explicit isolated legacy-root fixture; never part of application code. */
public final class DemoRootAdmissionFixture {
    private DemoRootAdmissionFixture() {}

    public static WorkflowApiProperties properties() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        useMode(properties, AuthMode.DEMO);
        return properties;
    }

    public static void useMode(WorkflowApiProperties properties, AuthMode mode) {
        AuthProperties auth = new AuthProperties();
        auth.setMode(mode);
        properties.bindRootAdmissionAuthentication(auth);
    }
}
