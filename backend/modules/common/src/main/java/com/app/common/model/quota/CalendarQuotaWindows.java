package com.app.common.model.quota;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Normal local calendar periods stored as half-open UTC instant intervals.
 * No policy revision or ceiling enters the interval identity. Scope, metric, pool and
 * zone semantics are additionally required for a persisted bucket identity.
 */
public final class CalendarQuotaWindows {
    private final Window daily;
    private final Window monthly;

    private CalendarQuotaWindows(Window daily, Window monthly) {
        this.daily = daily;
        this.monthly = monthly;
    }

    public Window daily() {
        return daily;
    }

    public Window monthly() {
        return monthly;
    }

    /**
     * Derive both windows from the same trusted transaction evaluation instant.
     * A fresh whole-transaction retry must re-evaluate time; a commit retry must not.
     * This method handles normal calendar windows only, not staged timezone cutovers.
     */
    public static CalendarQuotaWindows at(ExecutionQuotaPolicy policy, Instant evaluatedAt) {
        Objects.requireNonNull(policy, "Effective policy is required");
        Objects.requireNonNull(evaluatedAt, "Evaluation instant is required");
        ZoneId zone = policy.zone();
        LocalDate today = evaluatedAt.atZone(zone).toLocalDate();
        LocalDate monthStart = today.withDayOfMonth(1);

        // atStartOfDay chooses the earliest valid zoned time, including midnight gaps
        // and overlaps. Do not assume a day lasts exactly 24 hours.
        Window daily = containingWindow(today, today.plusDays(1), today.plusDays(2), zone, evaluatedAt);
        Window monthly = containingWindow(monthStart, monthStart.plusMonths(1),
                monthStart.plusMonths(2), zone, evaluatedAt);
        if (!daily.contains(evaluatedAt) || !monthly.contains(evaluatedAt)) {
            throw new IllegalStateException("Calendar window does not contain evaluation instant");
        }
        return new CalendarQuotaWindows(daily, monthly);
    }

    private static Window containingWindow(LocalDate start, LocalDate end, LocalDate followingEnd,
                                           ZoneId zone, Instant evaluatedAt) {
        Instant endBoundary = end.atStartOfDay(zone).toInstant();
        // Some historical overlaps cross midnight after the next date has already started.
        // Once its earliest boundary passes, do not reopen the previous period even if the
        // wall clock briefly displays the previous local date or month again.
        if (!evaluatedAt.isBefore(endBoundary)) {
            return new Window(endBoundary, followingEnd.atStartOfDay(zone).toInstant());
        }
        return new Window(start.atStartOfDay(zone).toInstant(), endBoundary);
    }

    public record Window(Instant startInclusive, Instant endExclusive) {
        public Window {
            Objects.requireNonNull(startInclusive, "Window start is required");
            Objects.requireNonNull(endExclusive, "Window end is required");
            if (!startInclusive.isBefore(endExclusive)) {
                throw new IllegalArgumentException("Window must have positive duration");
            }
        }

        public boolean contains(Instant instant) {
            Objects.requireNonNull(instant, "Instant is required");
            return !instant.isBefore(startInclusive) && instant.isBefore(endExclusive);
        }
    }
}
