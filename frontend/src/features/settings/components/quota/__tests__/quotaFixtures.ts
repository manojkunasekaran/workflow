import type { QuotaUsageProjection, QuotaWindowUsage } from '../quotaUsage';

const dailyStart = '2026-12-30T18:30:00Z';
const dailyReset = '2026-12-31T18:30:00Z';
const monthlyStart = '2026-11-30T18:30:00Z';
const monthlyReset = '2026-12-31T18:30:00Z';

function window(cap: string, accepted: string, remaining: string, monthly = false): QuotaWindowUsage {
    return { cap, accepted, remaining, windowStartUtc: monthly ? monthlyStart : dailyStart,
        nextResetUtc: monthly ? monthlyReset : dailyReset };
}

/** Synthetic test-only fixture; never imported by product code. */
export function quotaFixture(): QuotaUsageProjection {
    return {
        revision: '42', zone: 'Asia/Kolkata', evaluatedAtUtc: '2026-12-31T02:00:00.123456789Z',
        production: { daily: window('1000', '1200', '0'), monthly: window('50000', '28000', '22000', true) },
        test: { daily: window('0', '2', '0'), monthly: window('1000', '20', '980', true) },
    };
}

export function largeQuotaFixture(): QuotaUsageProjection {
    const snapshot = quotaFixture();
    snapshot.revision = '9223372036854775807';
    snapshot.production = {
        daily: window('9223372036854775807', '9007199254740993', '9214364837600034814'),
        monthly: window('9223372036854775807', '9223372036854775807', '0', true),
    };
    return snapshot;
}
