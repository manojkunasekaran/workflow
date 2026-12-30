package com.app.common.model.quota;

import java.time.ZoneId;
import java.util.Objects;

/**
 * Effective finite calendar ceilings for one organization's accepted root executions.
 * The authoritative guard must resolve entitlement and overrides before constructing this
 * value. This is a domain value only: not a persisted policy or request DTO.
 */
public record ExecutionQuotaPolicy(long revision, ZoneId zone, Limits production, Limits test) {
    public ExecutionQuotaPolicy {
        if (revision < 1) {
            throw new IllegalArgumentException("Policy revision must be positive");
        }
        Objects.requireNonNull(zone, "Accounting zone is required");
        if (!ZoneId.getAvailableZoneIds().contains(zone.getId())) {
            throw new IllegalArgumentException("Accounting zone must be a named IANA time zone");
        }
        Objects.requireNonNull(production, "Production limits are required");
        Objects.requireNonNull(test, "Test limits are required");
    }

    /**
     * Called with a server-authorized pool, never a caller-controlled test flag.
     */
    public Limits limitsFor(Pool pool) {
        return switch (Objects.requireNonNull(pool, "Execution pool is required")) {
            case PRODUCTION -> production;
            case TEST -> test;
        };
    }

    public enum Pool {
        PRODUCTION, TEST
    }

    /** Zero denies new roots. Unlimited and absent/inherited values are not represented here. */
    public record Limits(long daily, long monthly) {
        public Limits {
            if (daily < 0 || monthly < 0) {
                throw new IllegalArgumentException("Execution limits must be nonnegative");
            }
        }
    }
}
