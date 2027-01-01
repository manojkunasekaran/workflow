package com.app.api.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Default-off opt-in. The key value itself must come from a mounted secret file. */
@ConfigurationProperties(prefix = "workflow.test-share.external-landing")
public class ExternalTestShareLandingProperties {
    private String publicOrigin;
    private String auditHmacKeyFile;

    public String getPublicOrigin() { return publicOrigin; }
    public void setPublicOrigin(String publicOrigin) { this.publicOrigin = publicOrigin; }
    public String getAuditHmacKeyFile() { return auditHmacKeyFile; }
    public void setAuditHmacKeyFile(String auditHmacKeyFile) { this.auditHmacKeyFile = auditHmacKeyFile; }
}
