/**
 * Dormant view contract corresponding to OrganizationQuotaUsageStore.UsageProjection.
 * Every Java long is a canonical decimal string, never a JSON number. A future
 * authorized server DTO must preserve all 64 bits (including the revision).
 * The UI cannot obtain or mutate a snapshot by itself.
 */
export interface QuotaWindowUsage {
    cap: string;
    accepted: string;
    remaining: string;
    windowStartUtc: string;
    nextResetUtc: string;
}

export interface QuotaPoolUsage {
    daily: QuotaWindowUsage;
    monthly: QuotaWindowUsage;
}

export interface QuotaUsageProjection {
    revision: string;
    zone: string;
    evaluatedAtUtc: string;
    production: QuotaPoolUsage;
    test: QuotaPoolUsage;
}

export type QuotaDashboardState =
    | { status: 'loading' }
    | { status: 'denied' }
    | { status: 'unavailable' }
    | { status: 'empty' }
    | { status: 'available'; snapshot: QuotaUsageProjection };

const LONG_MAX = 9_223_372_036_854_775_807n;
const EXACT_INTEGER = /^(0|[1-9][0-9]{0,18})$/;
const UTC_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/;
const NAMED_ZONE = /^[A-Za-z][A-Za-z0-9._+-]*(?:\/[A-Za-z0-9._+-]+)*$/;
const countFormat = new Intl.NumberFormat('en-US');

function record(value: unknown, keys: readonly string[]): Record<string, unknown> | null {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) return null;
    if (Object.keys(value).length !== keys.length || !keys.every(key => Object.prototype.hasOwnProperty.call(value, key))) return null;
    return value as Record<string, unknown>;
}

function counter(value: unknown): string | null {
    if (typeof value !== 'string' || !EXACT_INTEGER.test(value)) return null;
    return BigInt(value) <= LONG_MAX ? value : null;
}

/** Standard bounded ISO UTC notation; reject malformed/rolling dates and offset-only strings. */
function utcInstant(value: unknown): string | null {
    if (typeof value !== 'string' || !UTC_INSTANT.test(value)) return null;
    const parsed = new Date(value);
    if (!Number.isFinite(parsed.getTime())) return null;
    // Date normalizes, for example, invalid February dates and hour 24.
    return parsed.toISOString().slice(0, 19) === value.slice(0, 19) ? value : null;
}

/** Expand a validated instant's fractional seconds so lexical comparison preserves nanos. */
function instantKey(value: string): string {
    const seconds = value.slice(0, 19);
    const nanos = value.slice(19, -1).replace('.', '').padEnd(9, '0');
    return seconds + '.' + nanos;
}

function zoneName(value: unknown): string | null {
    if (typeof value !== 'string' || value.length > 128 || !NAMED_ZONE.test(value)) return null;
    try {
        // Browser support is a view prerequisite; server computes authoritative calendar boundaries.
        new Intl.DateTimeFormat('en-US', { timeZone: value });
        return value;
    } catch {
        return null;
    }
}

function decodeWindow(value: unknown, evaluatedAtUtc: string): QuotaWindowUsage | null {
    const fields = record(value, ['cap', 'accepted', 'remaining', 'windowStartUtc', 'nextResetUtc']);
    if (!fields) return null;
    const cap = counter(fields.cap);
    const accepted = counter(fields.accepted);
    const remaining = counter(fields.remaining);
    const windowStartUtc = utcInstant(fields.windowStartUtc);
    const nextResetUtc = utcInstant(fields.nextResetUtc);
    if (cap === null || accepted === null || remaining === null || !windowStartUtc || !nextResetUtc) return null;
    const expectedRemaining = BigInt(cap) > BigInt(accepted) ? BigInt(cap) - BigInt(accepted) : 0n;
    if (BigInt(remaining) !== expectedRemaining) return null;
    const evaluated = instantKey(evaluatedAtUtc);
    if (instantKey(windowStartUtc) > evaluated || evaluated >= instantKey(nextResetUtc)) return null;
    return { cap, accepted, remaining, windowStartUtc, nextResetUtc };
}

function decodePool(value: unknown, evaluatedAtUtc: string): QuotaPoolUsage | null {
    const fields = record(value, ['daily', 'monthly']);
    if (!fields) return null;
    const daily = decodeWindow(fields.daily, evaluatedAtUtc);
    const monthly = decodeWindow(fields.monthly, evaluatedAtUtc);
    if (!daily || !monthly) return null;
    // Within one snapshot, today's accepts are necessarily included in the month's window.
    if (instantKey(monthly.windowStartUtc) > instantKey(daily.windowStartUtc)
        || instantKey(daily.nextResetUtc) > instantKey(monthly.nextResetUtc)
        || BigInt(daily.accepted) > BigInt(monthly.accepted)) return null;
    return { daily, monthly };
}

function sameInterval(a: QuotaWindowUsage, b: QuotaWindowUsage): boolean {
    return instantKey(a.windowStartUtc) === instantKey(b.windowStartUtc)
        && instantKey(a.nextResetUtc) === instantKey(b.nextResetUtc);
}

/** Fail closed over the entire projection rather than display partial/guessed quota values. */
export function decodeQuotaUsageProjection(value: unknown): QuotaUsageProjection | null {
    const fields = record(value, ['revision', 'zone', 'evaluatedAtUtc', 'production', 'test']);
    if (!fields) return null;
    const revision = counter(fields.revision);
    const zone = zoneName(fields.zone);
    const evaluatedAtUtc = utcInstant(fields.evaluatedAtUtc);
    if (revision === null || revision === '0' || !zone || !evaluatedAtUtc) return null;
    const production = decodePool(fields.production, evaluatedAtUtc);
    const test = decodePool(fields.test, evaluatedAtUtc);
    if (!production || !test
        || !sameInterval(production.daily, test.daily)
        || !sameInterval(production.monthly, test.monthly)) return null;
    return { revision, zone, evaluatedAtUtc, production, test };
}

/** Exact count formatting, including values greater than Number.MAX_SAFE_INTEGER. */
export function formatQuotaCount(value: string): string {
    return countFormat.format(BigInt(value));
}

export type QuotaCapacity = 'available' | 'exhausted' | 'above-cap' | 'zero-cap';

export interface QuotaMeter {
    capacity: QuotaCapacity;
    /** Clamped 0..100; null when zero denies new roots and a ratio has no meaning. */
    ratio: number | null;
    label: string;
}

export function quotaMeter(window: QuotaWindowUsage): QuotaMeter {
    const used = BigInt(window.accepted);
    const cap = BigInt(window.cap);
    if (cap === 0n) return { capacity: 'zero-cap', ratio: null, label: 'Zero cap' };
    if (used > cap) return { capacity: 'above-cap', ratio: 100, label: 'Above cap' };
    if (used === cap) return { capacity: 'exhausted', ratio: 100, label: '100%' };
    // The conversion is performed only after bounding the integer at 1000.
    const tenths = Number(used * 1000n / cap);
    return {
        capacity: 'available',
        ratio: tenths / 10,
        label: used > 0n && tenths === 0 ? '<0.1%' : `${tenths / 10}%`,
    };
}

export function formatQuotaLocalTime(instant: string, zone: string): string {
    return new Intl.DateTimeFormat('en-US', {
        timeZone: zone, year: 'numeric', month: 'short', day: 'numeric',
        hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
        timeZoneName: 'short',
    }).format(new Date(instant));
}

/**
 * Only accepts the closed server response for the same caller-owned request generation.
 * The generation is a new in-memory symbol on actor/org/request change (never wire data).
 * A stale completion returns null: caller must ignore it, not replace current state.
 * Immediately clear the previous view on context change before starting a new read.
 */
export function acceptQuotaDashboardResponse(value: unknown, requested: symbol, current: symbol): QuotaDashboardState | null {
    if (requested !== current) return null;
    const deniedOrUnavailable = record(value, ['status']);
    if (deniedOrUnavailable?.status === 'denied') return { status: 'denied' };
    if (deniedOrUnavailable?.status === 'unavailable') return { status: 'unavailable' };
    const available = record(value, ['status', 'snapshot']);
    const snapshot = available?.status === 'available' ? decodeQuotaUsageProjection(available.snapshot) : null;
    return snapshot ? { status: 'available', snapshot } : { status: 'unavailable' };
}
