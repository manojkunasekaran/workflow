import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { acceptQuotaDashboardResponse, formatQuotaCount, quotaMeter } from '../quotaUsage';

const wire: unknown = JSON.parse(readFileSync('../backend/services/api/target/quota-dashboard-real-source-wire.json', 'utf8'));
describe('real Mongo source to actual browser decoder', () => {
    it('accepts genuine charged counts in exact DST interval and refuses foreign, revoked or stale results', () => {
        expect(Array.isArray(wire)).toBe(true);
        const messages = wire as unknown[];
        expect(messages).toHaveLength(7);
        const request = Symbol('current org request');
        const available = (index: number) => {
            const state = acceptQuotaDashboardResponse(messages[index], request, request);
            expect(state?.status).toBe('available');
            if (state?.status !== 'available') throw new Error('Expected actual fixture snapshot');
            return state.snapshot;
        };
        const initial = available(0);
        const current = available(1);
        const other = available(2);
        const nextDay = available(5);
        expect(initial.production.daily.accepted).toBe('1');
        expect(formatQuotaCount(initial.production.daily.cap)).toBe('9,223,372,036,854,775,807');
        expect(initial.production.daily.remaining).toBe('9223372036854775806');
        expect(initial.evaluatedAtUtc).toBe('2026-03-08T07:00:00.123456789Z');
        expect(initial.production.daily.nextResetUtc).toBe('2026-03-09T04:00:00Z');
        expect(current.revision).toBe('2');
        expect(current.production.daily.accepted).toBe('2');
        expect(current.production.daily.remaining).toBe('0');
        expect(quotaMeter(current.production.daily).capacity).toBe('above-cap');
        expect(quotaMeter(current.test.daily).capacity).toBe('zero-cap');
        expect(other.zone).toBe('UTC');
        expect(other.production.daily.accepted).toBe('1');
        expect(messages[3]).toEqual({ status: 'denied' });
        expect(messages[4]).toEqual({ status: 'denied' });
        expect(acceptQuotaDashboardResponse(messages[3], request, request)).toEqual({ status: 'denied' });
        expect(acceptQuotaDashboardResponse(messages[4], request, request)).toEqual({ status: 'denied' });
        expect(acceptQuotaDashboardResponse(messages[0], request, Symbol('new org'))).toBeNull();
        expect(nextDay.production.daily.accepted).toBe('0');
        expect(nextDay.production.monthly.accepted).toBe('2');
        expect(messages[6]).toEqual({ status: 'unavailable' });
        expect(acceptQuotaDashboardResponse(messages[6], request, request)).toEqual({ status: 'unavailable' });
    });
});
