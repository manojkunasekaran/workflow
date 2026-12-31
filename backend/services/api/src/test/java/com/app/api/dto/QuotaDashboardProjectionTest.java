package com.app.api.dto;

import com.app.persistence.admission.OrganizationQuotaUsageStore.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QuotaDashboardProjectionTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-03-08T07:00:00.123456789Z");
    private static final Instant DAILY_START = Instant.parse("2026-03-08T05:00:00Z");
    private static final Instant DAILY_END = Instant.parse("2026-03-09T04:00:00Z");
    private static final Instant MONTHLY_START = Instant.parse("2026-03-01T05:00:00Z");
    private static final Instant MONTHLY_END = Instant.parse("2026-04-01T04:00:00Z");

    private static WindowUsage day(long cap, long count) {
        return new WindowUsage(cap, count, Math.max(0, cap - count), DAILY_START, DAILY_END);
    }
    private static WindowUsage month(long cap, long count) {
        return new WindowUsage(cap, count, Math.max(0, cap - count), MONTHLY_START, MONTHLY_END);
    }
    private static UsageProjection usage() {
        return new UsageProjection(Long.MAX_VALUE, "America/New_York", NOW,
                new PoolUsage(day(Long.MAX_VALUE, 9_007_199_254_740_993L), month(Long.MAX_VALUE, Long.MAX_VALUE)),
                new PoolUsage(day(0, 2), month(1, 3)));
    }
    private static Outcome available(UsageProjection usage) { return new Outcome(Decision.AVAILABLE, usage); }

    @Test
    void exactWireProjectionPreservesLongsAndUtcDstAndEmitsCrossLanguageQaFixture() throws Exception {
        var result = QuotaDashboardProjection.fromOutcome(available(usage()));
        var wire = mapper.valueToTree(result);
        assertEquals(2, wire.size());
        assertEquals("available", wire.get("status").asText());
        assertEquals(5, wire.get("snapshot").size());
        assertEquals("9223372036854775807", wire.at("/snapshot/revision").textValue());
        assertEquals("America/New_York", wire.at("/snapshot/zone").textValue());
        assertEquals("2026-03-08T07:00:00.123456789Z", wire.at("/snapshot/evaluatedAtUtc").textValue());
        assertEquals(5, wire.at("/snapshot/production/daily").size());
        assertEquals("9007199254740993", wire.at("/snapshot/production/daily/accepted").textValue());
        assertEquals("9214364837600034814", wire.at("/snapshot/production/daily/remaining").textValue());
        assertEquals("2026-03-09T04:00:00Z", wire.at("/snapshot/production/daily/nextResetUtc").textValue());
        assertEquals("3", wire.at("/snapshot/test/monthly/accepted").textValue());
        assertEquals("0", wire.at("/snapshot/test/monthly/remaining").textValue());
        assertEquals("0", wire.at("/snapshot/test/daily/cap").textValue());
        var denied = QuotaDashboardProjection.fromOutcome(new Outcome(Decision.DENIED, usage()));
        var unavailable = QuotaDashboardProjection.fromOutcome(new Outcome(Decision.UNAVAILABLE, usage()));
        // Generated only in build target, consumed by QA-only real frontend decoder test.
        Path file = Path.of("target", "quota-dashboard-wire-contract.json");
        Files.createDirectories(file.getParent());
        mapper.writeValue(file.toFile(), List.of(result, denied, unavailable));
    }

    @Test
    void deniedAndUnavailableNeverSerializeSuppliedSnapshot() throws Exception {
        assertEquals(mapper.readTree("{\"status\":\"denied\"}"), mapper.valueToTree(
                QuotaDashboardProjection.fromOutcome(new Outcome(Decision.DENIED, usage()))));
        assertEquals(mapper.readTree("{\"status\":\"unavailable\"}"), mapper.valueToTree(
                QuotaDashboardProjection.fromOutcome(new Outcome(Decision.UNAVAILABLE, usage()))));
        assertNull(QuotaDashboardProjection.fromOutcome(null).snapshot());
    }

    @Test
    void malformedAndInconsistentAvailableOutcomesFailClosed() {
        var u = usage();
        for (var bad : List.of(
                new UsageProjection(0, u.zone(), NOW, u.production(), u.test()),
                new UsageProjection(1, "+05:30", NOW, u.production(), u.test()),
                new UsageProjection(1, u.zone(), DAILY_END, u.production(), u.test()),
                new UsageProjection(1, u.zone(), NOW, new PoolUsage(day(10, 5), month(10, 4)), u.test()),
                new UsageProjection(1, u.zone(), NOW, new PoolUsage(
                        new WindowUsage(10, 5, 3, DAILY_START, DAILY_END), month(10, 7)), u.test()),
                new UsageProjection(1, u.zone(), NOW, u.production(), new PoolUsage(
                        new WindowUsage(10, 5, 5, DAILY_START, DAILY_END.plusSeconds(1)), month(10, 7))))) {
            var result = QuotaDashboardProjection.fromOutcome(available(bad));
            assertEquals("unavailable", result.status());
            assertNull(result.snapshot());
        }
        assertEquals("unavailable", QuotaDashboardProjection.fromOutcome(available(null)).status());
    }
}
