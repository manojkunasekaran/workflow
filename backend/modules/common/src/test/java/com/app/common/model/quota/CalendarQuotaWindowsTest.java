package com.app.common.model.quota;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class CalendarQuotaWindowsTest {
    private static ExecutionQuotaPolicy policy(String zone) {
        return new ExecutionQuotaPolicy(1, ZoneId.of(zone),
                new ExecutionQuotaPolicy.Limits(50, 1000), new ExecutionQuotaPolicy.Limits(10, 100));
    }

    @Test
    void halfOpenUtcWindowsAndYearTransition() {
        var policy = policy("UTC");
        var atEnd = CalendarQuotaWindows.at(policy, Instant.parse("2026-12-31T23:59:59.999999999Z"));
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"), atEnd.daily().startInclusive());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), atEnd.monthly().startInclusive());
        Instant boundary = Instant.parse("2027-01-01T00:00:00Z");
        assertEquals(boundary, atEnd.daily().endExclusive());
        assertEquals(boundary, atEnd.monthly().endExclusive());
        assertFalse(atEnd.daily().contains(boundary));
        var next = CalendarQuotaWindows.at(policy, boundary);
        assertEquals(boundary, next.daily().startInclusive());
        assertEquals(boundary, next.monthly().startInclusive());
        assertTrue(next.daily().contains(boundary));
    }

    @Test
    void localMidnightUsesOffsetAndLeapMonth() {
        var windows = CalendarQuotaWindows.at(policy("Asia/Kolkata"), Instant.parse("2024-02-29T18:29:59Z"));
        assertEquals(Instant.parse("2024-02-28T18:30:00Z"), windows.daily().startInclusive());
        assertEquals(Instant.parse("2024-01-31T18:30:00Z"), windows.monthly().startInclusive());
        assertEquals(Instant.parse("2024-02-29T18:30:00Z"), windows.monthly().endExclusive());
        assertEquals(Duration.ofDays(29), Duration.between(windows.monthly().startInclusive(),
                windows.monthly().endExclusive()));
    }

    @Test
    void springForwardAndFallBackUseCalendarNotFixedDuration() {
        var policy = policy("America/New_York");
        var spring = CalendarQuotaWindows.at(policy, Instant.parse("2026-03-08T15:00:00Z"));
        assertEquals(Duration.ofHours(23), Duration.between(spring.daily().startInclusive(), spring.daily().endExclusive()));
        var fall = CalendarQuotaWindows.at(policy, Instant.parse("2026-11-01T15:00:00Z"));
        assertEquals(Duration.ofHours(25), Duration.between(fall.daily().startInclusive(), fall.daily().endExclusive()));
        assertEquals(Instant.parse("2026-03-01T05:00:00Z"), spring.monthly().startInclusive());
        assertEquals(Instant.parse("2026-04-01T04:00:00Z"), spring.monthly().endExclusive());
    }

    @Test
    void midnightGapStartsAtFirstValidInstant() {
        var windows = CalendarQuotaWindows.at(policy("America/Sao_Paulo"), Instant.parse("2018-11-04T12:00:00Z"));
        assertEquals(Instant.parse("2018-11-04T03:00:00Z"), windows.daily().startInclusive());
        assertEquals(Duration.ofHours(23), Duration.between(windows.daily().startInclusive(), windows.daily().endExclusive()));
    }

    @Test
    void midnightOverlapUsesEarlierOffsetForBothOccurrences() {
        var policy = policy("America/Havana");
        var first = CalendarQuotaWindows.at(policy, Instant.parse("2020-11-01T04:30:00Z"));
        var second = CalendarQuotaWindows.at(policy, Instant.parse("2020-11-01T05:30:00Z"));
        assertEquals(Instant.parse("2020-11-01T04:00:00Z"), first.daily().startInclusive());
        assertEquals(Duration.ofHours(25), Duration.between(first.daily().startInclusive(), first.daily().endExclusive()));
        assertEquals(first.daily(), second.daily());
        assertEquals(first.monthly(), second.monthly());
    }

    @Test
    void midnightRollbackDoesNotReopenPreviousDayOrMonth() {
        var policy = policy("America/St_Johns");
        Instant boundary = Instant.parse("2009-11-01T02:30:00Z");
        Instant rollback = boundary.plusSeconds(60);
        // This historical TZDB rule rolled local Nov 1 00:01 back to Oct 31 23:01.
        assertEquals(10, rollback.atZone(policy.zone()).getMonthValue());

        var previous = CalendarQuotaWindows.at(policy, boundary.minusNanos(1));
        var next = CalendarQuotaWindows.at(policy, boundary);
        assertEquals(previous.daily().endExclusive(), next.daily().startInclusive());
        assertEquals(previous.monthly().endExclusive(), next.monthly().startInclusive());
        assertEquals(boundary, next.daily().startInclusive());
        assertEquals(boundary, next.monthly().startInclusive());

        for (Instant instant : new Instant[]{boundary.plusSeconds(30), rollback,
                boundary.plusSeconds(1800), boundary.plusSeconds(3600)}) {
            var result = CalendarQuotaWindows.at(policy, instant);
            assertEquals(next.daily(), result.daily());
            assertEquals(next.monthly(), result.monthly());
            assertTrue(result.daily().contains(instant));
            assertTrue(result.monthly().contains(instant));
        }
    }

    @Test
    void windowCannotBeEmptyOrReversed() {
        Instant now = Instant.parse("2026-12-30T18:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> new CalendarQuotaWindows.Window(now, now));
        assertThrows(IllegalArgumentException.class,
                () -> new CalendarQuotaWindows.Window(now, now.minusSeconds(1)));
    }

    @Test
    void skippedLocalDayDoesNotCreateGapOrEmptyBucket() {
        var policy = policy("Pacific/Apia");
        Instant cutover = Instant.parse("2011-12-30T10:00:00Z");
        var before = CalendarQuotaWindows.at(policy, cutover.minusNanos(1));
        var after = CalendarQuotaWindows.at(policy, cutover);
        assertEquals(before.daily().endExclusive(), after.daily().startInclusive());
        assertEquals(cutover, after.daily().startInclusive());
        assertEquals(Duration.ofHours(24), Duration.between(after.daily().startInclusive(), after.daily().endExclusive()));
        assertEquals(before.monthly(), after.monthly());
    }

    @Test
    void ordinaryPolicyEditDoesNotResetWindow() {
        var first = policy("UTC");
        var edited = new ExecutionQuotaPolicy(2, first.zone(), new ExecutionQuotaPolicy.Limits(0, 5), first.test());
        Instant now = Instant.parse("2026-12-30T18:00:00Z");
        assertEquals(CalendarQuotaWindows.at(first, now).daily(), CalendarQuotaWindows.at(edited, now).daily());
        assertEquals(CalendarQuotaWindows.at(first, now).monthly(), CalendarQuotaWindows.at(edited, now).monthly());
    }

    @Test
    void limitsAreFinitePoolSpecificAndValidated() {
        var policy = policy("UTC");
        assertEquals(50, policy.limitsFor(ExecutionQuotaPolicy.Pool.PRODUCTION).daily());
        assertEquals(10, policy.limitsFor(ExecutionQuotaPolicy.Pool.TEST).daily());
        assertEquals(0, new ExecutionQuotaPolicy.Limits(0, 0).daily());
        assertThrows(IllegalArgumentException.class, () -> new ExecutionQuotaPolicy.Limits(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionQuotaPolicy.Limits(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionQuotaPolicy(0, policy.zone(), policy.production(), policy.test()));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionQuotaPolicy(1, ZoneOffset.ofHours(5), policy.production(), policy.test()));
        assertThrows(NullPointerException.class, () -> new ExecutionQuotaPolicy(1, policy.zone(), null, policy.test()));
        assertThrows(NullPointerException.class, () -> policy.limitsFor(null));
    }
}
