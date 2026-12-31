package com.app.api.oauth;

import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;

/** Closed, metadata-only diagnostics for OAuth token refresh. Never render provider input or a cause. */
public final class OAuthRefreshDiagnostics {
    private OAuthRefreshDiagnostics() {}

    public static String describe(Exception failure) {
        if (failure instanceof HttpStatusCodeException httpFailure) {
            int status = httpFailure.getStatusCode().value();
            return status >= 100 && status <= 599 ? "HTTP " + status : "HTTP_FAILURE";
        }
        if (failure instanceof ResourceAccessException) {
            return "NETWORK_FAILURE";
        }
        return "REFRESH_FAILURE";
    }
}
