package com.app.api.service.mcp;

import com.app.api.config.properties.WorkflowMcpProperties;
import com.app.api.context.AuthContext;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiMcpStdioPolicyTest {

    @AfterEach
    void clearAuthContext() {
        AuthContext.clear();
    }

    @Test
    void stdioIsDeniedByDefaultEvenForPlatformAdmin() {
        ApiMcpStdioPolicy policy = new ApiMcpStdioPolicy(new WorkflowMcpProperties());
        AuthContext.set(new ObjectId(), "session-1", true);

        assertFalse(policy.isStdioPermitted());
    }

    @Test
    void stdioIsDeniedForMemberEvenWhenEnabled() {
        WorkflowMcpProperties properties = new WorkflowMcpProperties();
        properties.setStdioEnabled(true);
        ApiMcpStdioPolicy policy = new ApiMcpStdioPolicy(properties);
        AuthContext.set(new ObjectId(), "session-1", false);

        assertFalse(policy.isStdioPermitted());
    }

    @Test
    void stdioIsPermittedOnlyWhenEnabledAndPlatformAdmin() {
        WorkflowMcpProperties properties = new WorkflowMcpProperties();
        properties.setStdioEnabled(true);
        ApiMcpStdioPolicy policy = new ApiMcpStdioPolicy(properties);
        AuthContext.set(new ObjectId(), "session-1", true);

        assertTrue(policy.isStdioPermitted());
    }

    @Test
    void stdioIsDeniedWithoutAuthenticatedCaller() {
        WorkflowMcpProperties properties = new WorkflowMcpProperties();
        properties.setStdioEnabled(true);
        ApiMcpStdioPolicy policy = new ApiMcpStdioPolicy(properties);

        assertFalse(policy.isStdioPermitted());
    }
}
