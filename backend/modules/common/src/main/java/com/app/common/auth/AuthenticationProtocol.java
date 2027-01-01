package com.app.common.auth;

/** Server-stamped authentication provenance; absent/unknown legacy values are never eligible. */
public enum AuthenticationProtocol {
    OIDC_ID_TOKEN_V1, DEMO_V1;

    public static boolean validOidcGrantEpoch(String epoch) {
        return epoch != null && epoch.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
}
