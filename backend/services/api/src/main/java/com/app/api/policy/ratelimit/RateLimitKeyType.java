package com.app.api.policy.ratelimit;

/** How the bucket key of a policy is derived from a request. */
public enum RateLimitKeyType {
    /** The client IP address. */
    CLIENT_IP,
    /** The client IP plus the first path segment after the policy prefix (for example a webhook id). */
    CLIENT_IP_AND_RESOURCE,
    /** A hash of the session cookie when present, otherwise the client IP. */
    SESSION_OR_CLIENT_IP
}
