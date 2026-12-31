import { describe, expect, it } from 'vitest';
import { acceptQuotaDashboardResponse, decodeQuotaUsageProjection, formatQuotaCount, quotaMeter } from '../quotaUsage';
import { largeQuotaFixture, quotaFixture } from './quotaFixtures';

describe('quota usage projection boundary', () => {
    it('preserves exact finite long counts and revision, including values above safe integer', () => {
        const input = largeQuotaFixture();
        expect(decodeQuotaUsageProjection(input)).toEqual(input);
        expect(formatQuotaCount(input.production.daily.accepted)).toBe('9,007,199,254,740,993');
        expect(formatQuotaCount(input.revision)).toBe('9,223,372,036,854,775,807');
    });

    it.each([0, 1, null, undefined, '-1', '01', '1.0', '1e3', '9223372036854775808', 'NaN', '9'.repeat(1000)])(
        'rejects noncanonical or overflowing counter %s', (invalid) => {
            const input = quotaFixture();
            const malformed = { ...input, production: { ...input.production, daily: { ...input.production.daily, cap: invalid } } };
            expect(decodeQuotaUsageProjection(malformed)).toBeNull();
        },
    );

    it.each(['0', '9223372036854775808', 42, '003'])('rejects invalid revision %s', (revision) => {
        expect(decodeQuotaUsageProjection({ ...quotaFixture(), revision })).toBeNull();
    });

    it.each(['+01:00', 'Not/AZone', 'Asia/Kolkata <script>', 'A'.repeat(129)])('rejects invalid or offset-only zone %s', (zone) => {
        expect(decodeQuotaUsageProjection({ ...quotaFixture(), zone })).toBeNull();
    });

    it.each(['2026-02-30T00:00:00Z', '2026-12-31T24:00:00Z', '2026-12-31T02:00:00+00:00',
        '2026-12-31T18:30:00Z', '2026-12-30T18:29:59.999999999Z'])(
        'rejects invalid or outside-window evaluation instant %s', (evaluatedAtUtc) => {
            expect(decodeQuotaUsageProjection({ ...quotaFixture(), evaluatedAtUtc })).toBeNull();
        },
    );

    it('preserves half-open nanosecond time comparison and 23/25 hour DST calendar windows', () => {
        expect(decodeQuotaUsageProjection({ ...quotaFixture(), evaluatedAtUtc: '2026-12-31T18:29:59.999999999Z' })).not.toBeNull();
        const input = quotaFixture();
        input.zone = 'America/New_York';
        input.evaluatedAtUtc = '2026-03-08T16:00:00Z';
        for (const pool of [input.production, input.test]) {
            pool.daily.windowStartUtc = '2026-03-08T05:00:00Z';
            pool.daily.nextResetUtc = '2026-03-09T04:00:00Z';
            pool.monthly.windowStartUtc = '2026-03-01T05:00:00Z';
            pool.monthly.nextResetUtc = '2026-04-01T04:00:00Z';
        }
        expect(decodeQuotaUsageProjection(input)).not.toBeNull();
        input.evaluatedAtUtc = '2026-11-01T16:00:00Z';
        for (const pool of [input.production, input.test]) {
            pool.daily.windowStartUtc = '2026-11-01T04:00:00Z';
            pool.daily.nextResetUtc = '2026-11-02T05:00:00Z';
            pool.monthly.windowStartUtc = '2026-11-01T04:00:00Z';
            pool.monthly.nextResetUtc = '2026-12-01T05:00:00Z';
        }
        expect(decodeQuotaUsageProjection(input)).not.toBeNull();
    });

    it('rejects mismatched remaining, unknown pool and inconsistent window identity', () => {
        const input = quotaFixture();
        expect(decodeQuotaUsageProjection({ ...input, test: null })).toBeNull();
        expect(decodeQuotaUsageProjection({ ...input, production: { ...input.production,
            daily: { ...input.production.daily, remaining: '1' } } })).toBeNull();
        expect(decodeQuotaUsageProjection({ ...input, test: { ...input.test,
            daily: { ...input.test.daily, nextResetUtc: '2026-12-31T18:31:00Z' } } })).toBeNull();
        expect(decodeQuotaUsageProjection({ ...input, production: { ...input.production,
            daily: { ...input.production.daily, accepted: '50001' } } })).toBeNull();
    });

    it('clamps over-cap ratios, never divides by zero, does not claim rounded-up capacity exhaustion', () => {
        const fixture = quotaFixture();
        expect(quotaMeter(fixture.production.daily)).toEqual({ capacity: 'above-cap', ratio: 100, label: 'Above cap' });
        expect(quotaMeter(fixture.test.daily)).toEqual({ capacity: 'zero-cap', ratio: null, label: 'Zero cap' });
        expect(quotaMeter(fixture.production.monthly)).toEqual({ capacity: 'available', ratio: 56, label: '56%' });
        const large = largeQuotaFixture();
        expect(quotaMeter(large.production.monthly)).toEqual({ capacity: 'exhausted', ratio: 100, label: '100%' });
        expect(quotaMeter({ ...large.production.daily, accepted: '1' }).label).toBe('<0.1%');
        expect(quotaMeter({ ...large.production.daily, accepted: '9223372036854775806' }).ratio).toBe(99.9);
    });
});

describe('closed quota dashboard wire state', () => {
    const generation = Symbol('request');
    it('accepts only the current scoped generation and never leaks denied/unavailable counts', () => {
        const response = { status: 'available', snapshot: quotaFixture() };
        expect(acceptQuotaDashboardResponse(response, generation, Symbol('new request'))).toBeNull();
        expect(acceptQuotaDashboardResponse(response, generation, generation)).toEqual(response);
        expect(acceptQuotaDashboardResponse({ status: 'denied' }, generation, generation)).toEqual({ status: 'denied' });
        expect(acceptQuotaDashboardResponse({ status: 'unavailable' }, generation, generation)).toEqual({ status: 'unavailable' });
        expect(acceptQuotaDashboardResponse({ status: 'denied', snapshot: quotaFixture() }, generation, generation)).toEqual({ status: 'unavailable' });
        expect(acceptQuotaDashboardResponse({ status: 'empty' }, generation, generation)).toEqual({ status: 'unavailable' });
    });
    it('rejects all extra fields at every layer instead of selecting a partial projection', () => {
        const snapshot = quotaFixture();
        for (const malformed of [
            { ...snapshot, organizationId: 'not allowed' },
            { ...snapshot, production: { ...snapshot.production, organizationId: 'not allowed' } },
            { ...snapshot, test: { ...snapshot.test, daily: { ...snapshot.test.daily, secret: 'not allowed' } } },
        ]) expect(decodeQuotaUsageProjection(malformed)).toBeNull();
    });
});
