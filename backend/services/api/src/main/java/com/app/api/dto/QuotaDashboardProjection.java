package com.app.api.dto;

import com.app.persistence.admission.OrganizationQuotaUsageStore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;

/**
 * Dormant outbound dashboard adapter. Input must originate from the authorized
 * primary-snapshot quota store. This class grants no permission and has no route.
 */
public final class QuotaDashboardProjection {
    private static final Set<String> NAMED_ZONES = ZoneId.getAvailableZoneIds();
    private QuotaDashboardProjection() {}

    public static final class Response {
        private final String status;
        private final Snapshot snapshot;
        private Response(String status, Snapshot snapshot) {
            this.status = status;
            this.snapshot = snapshot;
        }
        @JsonProperty("status") public String status() { return status; }
        @JsonProperty("snapshot") @JsonInclude(JsonInclude.Include.NON_NULL)
        public Snapshot snapshot() { return snapshot; }
    }

    public record Snapshot(String revision, String zone, String evaluatedAtUtc,
                           Pool production, Pool test) {}
    public record Pool(Window daily, Window monthly) {}
    public record Window(String cap, String accepted, String remaining,
                         String windowStartUtc, String nextResetUtc) {}

    public static Response fromOutcome(OrganizationQuotaUsageStore.Outcome outcome) {
        if (outcome == null || outcome.decision() == null) return unavailable();
        if (outcome.decision() == OrganizationQuotaUsageStore.Decision.DENIED)
            return new Response("denied", null);
        if (outcome.decision() != OrganizationQuotaUsageStore.Decision.AVAILABLE) return unavailable();
        var usage = outcome.usage();
        if (usage == null || usage.revision() <= 0 || !namedZone(usage.zone()) || !wireInstant(usage.evaluatedAtUtc()))
            return unavailable();
        Instant now = usage.evaluatedAtUtc();
        if (!validPool(usage.production(), now) || !validPool(usage.test(), now)
                || !sameWindow(usage.production().daily(), usage.test().daily())
                || !sameWindow(usage.production().monthly(), usage.test().monthly())) return unavailable();
        return new Response("available", new Snapshot(Long.toString(usage.revision()), usage.zone(),
                now.toString(), pool(usage.production()), pool(usage.test())));
    }

    private static Response unavailable() { return new Response("unavailable", null); }

    private static boolean namedZone(String zone) {
        return zone != null && zone.length() <= 128
                && zone.matches("[A-Za-z][A-Za-z0-9._+-]*(?:/[A-Za-z0-9._+-]+)*")
                && NAMED_ZONES.contains(zone);
    }

    private static boolean wireInstant(Instant instant) {
        // Browser ISO subset: four-digit year, UTC, up to nine fractional digits.
        return instant != null && instant.toString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z");
    }

    private static boolean validWindow(OrganizationQuotaUsageStore.WindowUsage window, Instant now) {
        return window != null && window.cap() >= 0 && window.accepted() >= 0 && window.remaining() >= 0
                && window.remaining() == (window.cap() > window.accepted() ? window.cap() - window.accepted() : 0)
                && wireInstant(window.windowStartUtc()) && wireInstant(window.nextResetUtc())
                && !now.isBefore(window.windowStartUtc()) && now.isBefore(window.nextResetUtc());
    }

    private static boolean validPool(OrganizationQuotaUsageStore.PoolUsage pool, Instant now) {
        if (pool == null || !validWindow(pool.daily(), now) || !validWindow(pool.monthly(), now)) return false;
        return !pool.monthly().windowStartUtc().isAfter(pool.daily().windowStartUtc())
                && !pool.daily().nextResetUtc().isAfter(pool.monthly().nextResetUtc())
                && pool.daily().accepted() <= pool.monthly().accepted();
    }

    private static boolean sameWindow(OrganizationQuotaUsageStore.WindowUsage a, OrganizationQuotaUsageStore.WindowUsage b) {
        return a.windowStartUtc().equals(b.windowStartUtc()) && a.nextResetUtc().equals(b.nextResetUtc());
    }

    private static Pool pool(OrganizationQuotaUsageStore.PoolUsage usage) {
        return new Pool(window(usage.daily()), window(usage.monthly()));
    }

    private static Window window(OrganizationQuotaUsageStore.WindowUsage usage) {
        return new Window(Long.toString(usage.cap()), Long.toString(usage.accepted()), Long.toString(usage.remaining()),
                usage.windowStartUtc().toString(), usage.nextResetUtc().toString());
    }
}
