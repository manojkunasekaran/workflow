package com.app.api.dto;

import lombok.Data;

@Data
public class OAuthAuthorizeRequest {
    /** The organization always comes from the caller's session, so no organization id is accepted here. */
    private String clientId;
    private String clientSecret;
    private String scopes;
    private String allowedDomains;
}
