import { useId } from 'react';
import { CalendarDays, Clock3, FlaskConical, Gauge, LockKeyhole, RefreshCw, Workflow } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { EmptyState } from '@/components/ui/empty-state';
import { ErrorBanner } from '@/components/ui/error-banner';
import { Skeleton } from '@/components/ui/skeleton';
import { StatusBadge } from '@/components/ui/status-badge';
import { cn } from '@/lib/utils';
import {
    decodeQuotaUsageProjection,
    formatQuotaCount,
    formatQuotaLocalTime,
    quotaMeter,
    type QuotaDashboardState,
    type QuotaPoolUsage,
    type QuotaWindowUsage,
} from './quotaUsage';

export interface QuotaUsageDashboardProps {
    state: QuotaDashboardState;
    /** Optional caller-supplied read-only refresh. Not a request or policy mutation. */
    onRefresh?: () => void;
}

function QuotaWindow({ title, poolLabel, window, zone }: {
    title: 'Daily' | 'Monthly'; poolLabel: 'Production' | 'Test'; window: QuotaWindowUsage; zone: string;
}) {
    const heading = useId();
    const reset = useId();
    const { capacity, ratio, label } = quotaMeter(window);
    const used = formatQuotaCount(window.accepted);
    const cap = formatQuotaCount(window.cap);
    const remaining = formatQuotaCount(window.remaining);
    const capacityLabel = {
        available: 'Capacity remaining',
        exhausted: 'At cap',
        'above-cap': 'Above cap',
        'zero-cap': 'Zero cap',
    }[capacity];
    const blocking = capacity !== 'available';
    return (
        <section aria-labelledby={heading} className="min-w-0 rounded-lg border bg-card p-[var(--density-card-p)] space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
                <h4 id={heading} className="flex items-center gap-2 text-sm font-semibold">
                    <CalendarDays aria-hidden className="h-4 w-4 text-muted-foreground" />
                    {title}
                </h4>
                <StatusBadge variant={blocking ? 'danger' : 'neutral'} size="lg" className="normal-case tracking-normal text-foreground">
                    {capacityLabel}
                </StatusBadge>
            </div>
            <div>
                <p className="text-xs font-medium text-muted-foreground">Accepted executions</p>
                <p className="mt-1 break-all text-2xl font-semibold tracking-tight tabular-nums">{used}</p>
            </div>
            {ratio !== null ? (
                <div>
                    <div className="mb-1.5 flex justify-between gap-2 text-xs text-muted-foreground">
                        <span>{capacity === 'above-cap' ? 'Utilization above 100%' : `${label} utilized`}</span>
                        <span className="text-right">Finite cap</span>
                    </div>
                    <meter
                        aria-label={`${poolLabel} ${title.toLowerCase()} quota utilization`}
                        min={0}
                        max={100}
                        value={ratio}
                        aria-valuetext={`${used} accepted of ${cap} cap; ${remaining} remaining; ${capacityLabel}`}
                        className={cn(
                            'block h-2 w-full appearance-none overflow-hidden rounded-full bg-muted [&::-webkit-meter-bar]:rounded-full [&::-webkit-meter-bar]:border-0 [&::-webkit-meter-bar]:bg-muted',
                            blocking
                                ? '[&::-webkit-meter-optimum-value]:bg-danger [&::-webkit-meter-suboptimum-value]:bg-danger [&::-webkit-meter-even-less-good-value]:bg-danger [&::-moz-meter-bar]:bg-danger'
                                : '[&::-webkit-meter-optimum-value]:bg-primary [&::-webkit-meter-suboptimum-value]:bg-primary [&::-webkit-meter-even-less-good-value]:bg-primary [&::-moz-meter-bar]:bg-primary'
                        )}
                    >
                        {ratio}%
                    </meter>
                </div>
            ) : (
                <p className="rounded-md border border-danger/30 bg-danger-muted px-3 py-2 text-sm text-foreground">
                    No new executions allowed by this cap.{BigInt(window.accepted) > 0n ? ' Earlier accepted executions remain counted.' : ''}
                </p>
            )}
            <dl className="grid grid-cols-2 gap-3 border-t pt-3 tabular-nums">
                <div className="min-w-0">
                    <dt className="text-xs text-muted-foreground">Cap</dt>
                    <dd className="mt-1 break-all text-lg font-semibold">{cap}</dd>
                </div>
                <div className="min-w-0">
                    <dt className="text-xs text-muted-foreground">Remaining</dt>
                    <dd className="mt-1 break-all text-lg font-semibold">{remaining}</dd>
                </div>
            </dl>
            {capacity === 'above-cap' && (
                <p className="text-xs text-foreground">Accepted usage is retained after a cap reduction. No new executions are allowed by this window.</p>
            )}
            <div className="border-t pt-3 min-w-0">
                <p id={reset} className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
                    <Clock3 className="h-3.5 w-3.5" aria-hidden /> Next reset
                </p>
                <p className="mt-1 text-sm font-medium break-words">
                    {formatQuotaLocalTime(window.nextResetUtc, zone)}
                </p>
                <p aria-describedby={reset} className="mt-1 break-all text-xs text-muted-foreground tabular-nums">
                    <time dateTime={window.nextResetUtc}>{window.nextResetUtc}</time> (UTC)
                </p>
            </div>
        </section>
    );
}

function PoolSection({ pool, usage, zone }: { pool: 'production' | 'test'; usage: QuotaPoolUsage; zone: string }) {
    const heading = useId();
    const iconClass = 'h-5 w-5 text-muted-foreground';
    const poolLabel = pool === 'production' ? 'Production' : 'Test';
    const dailyBlocked = usage.daily.remaining === '0';
    const monthlyBlocked = usage.monthly.remaining === '0';
    const summary = dailyBlocked && monthlyBlocked ? 'Both windows have no remaining quota'
        : dailyBlocked ? 'Daily window has no remaining quota'
        : monthlyBlocked ? 'Monthly window has no remaining quota'
        : 'Both windows have quota remaining';
    return (
        <section aria-labelledby={heading} className="min-w-0 rounded-xl border bg-muted/20 p-[var(--density-card-p)] space-y-3">
            <div className="flex items-start gap-3">
                <span className="rounded-lg border bg-card p-2 shrink-0">
                    {pool === 'production' ? <Workflow className={iconClass} aria-hidden /> : <FlaskConical className={iconClass} aria-hidden />}
                </span>
                <div>
                    <h3 id={heading} className="text-base font-semibold">{poolLabel} pool</h3>
                    <p className="text-xs text-muted-foreground mt-0.5">
                        {pool === 'production' ? 'Accepted production roots' : 'Accepted test roots; separate accounting'}
                    </p>
                    <p className="mt-1 text-xs font-medium text-foreground">{summary}.</p>
                </div>
            </div>
            <div className="grid gap-3 sm:grid-cols-2 min-w-0">
                <QuotaWindow title="Daily" poolLabel={poolLabel} window={usage.daily} zone={zone} />
                <QuotaWindow title="Monthly" poolLabel={poolLabel} window={usage.monthly} zone={zone} />
            </div>
        </section>
    );
}

/**
 * Read-only, reusable settings component. Intentionally has no active app route,
 * backend call, role inference or policy edit action until authorized integration.
 */
export function QuotaUsageDashboard({ state, onRefresh }: QuotaUsageDashboardProps) {
    const title = useId();
    const loading = state.status === 'loading';
    // Also validate at the rendering boundary; do not display partially malformed values.
    const snapshot = state.status === 'available' ? decodeQuotaUsageProjection(state.snapshot) : null;
    const unavailable = state.status === 'unavailable' || (state.status === 'available' && !snapshot);
    return (
        <section aria-labelledby={title} className="space-y-5 min-w-0">
            <header className="flex flex-col sm:flex-row sm:items-start sm:justify-between gap-3">
                <div className="min-w-0">
                    <h2 id={title} className="text-xl font-semibold tracking-tight">Organization execution quotas</h2>
                    <p className="mt-1 text-sm text-muted-foreground">
                        Review accepted workflow executions against daily and monthly limits for each pool.
                    </p>
                </div>
                {onRefresh && state.status !== 'denied' && !unavailable && (
                    <Button type="button" variant="outline" onClick={onRefresh} disabled={loading} className="min-h-11 self-start focus-visible:ring-2 focus-visible:ring-offset-2">
                        <RefreshCw className="h-4 w-4" aria-hidden /> Refresh
                    </Button>
                )}
            </header>

            {loading && (
                <div role="status" className="space-y-3">
                    <p className="text-sm text-muted-foreground">Loading quota snapshot…</p>
                    <div className="grid gap-3 sm:grid-cols-2" aria-hidden aria-busy="true">
                        <Skeleton className="h-48 motion-reduce:animate-none" />
                        <Skeleton className="h-48 motion-reduce:animate-none" />
                    </div>
                </div>
            )}
            {state.status === 'denied' && (
                <div role="status">
                    <EmptyState icon={LockKeyhole} className="p-6" title="Permission required"
                        description="You do not have permission to view organization quota information. Contact an authorized administrator." />
                </div>
            )}
            {state.status === 'empty' && (
                <div role="status">
                    <EmptyState icon={Gauge} className="p-6" title="No quota snapshot"
                        description="No authoritative quota snapshot has been returned. Usage and limits are not known." />
                </div>
            )}
            {unavailable && (
                <ErrorBanner title="Quota snapshot unavailable" message="Current usage and limits could not be verified. Try again later." onRetry={onRefresh} retryLabel="Retry" className="break-words [&_button]:min-h-11 [&_button]:focus-visible:ring-2 [&_button]:focus-visible:ring-offset-2" />
            )}
            {snapshot && (
                <>
                    <div className="rounded-xl border bg-card p-[var(--density-card-p)] grid gap-3 sm:grid-cols-3">
                        <div className="min-w-0">
                            <p className="text-xs text-muted-foreground">Accounting timezone</p>
                            <p className="mt-1 break-all text-sm font-semibold">{snapshot.zone}</p>
                        </div>
                        <div className="min-w-0">
                            <p className="text-xs text-muted-foreground">Snapshot evaluated at</p>
                            <p className="mt-1 break-all text-sm font-semibold tabular-nums">
                                <time dateTime={snapshot.evaluatedAtUtc}>{snapshot.evaluatedAtUtc}</time> (UTC)
                            </p>
                        </div>
                        <div className="min-w-0">
                            <p className="text-xs text-muted-foreground">Effective policy revision</p>
                            <p className="mt-1 break-all text-sm font-semibold tabular-nums">{formatQuotaCount(snapshot.revision)}</p>
                        </div>
                    </div>
                    <PoolSection pool="production" usage={snapshot.production} zone={snapshot.zone} />
                    <PoolSection pool="test" usage={snapshot.test} zone={snapshot.zone} />
                    <section aria-label="Quota policy" className="rounded-xl border bg-card p-[var(--density-card-p)] space-y-2">
                        <div className="flex items-center gap-2 flex-wrap">
                            <LockKeyhole className="h-4 w-4 text-muted-foreground" aria-hidden />
                            <h3 className="text-base font-semibold">Quota policy</h3>
                            <StatusBadge size="md" variant="neutral" className="normal-case tracking-normal">Read only</StatusBadge>
                        </div>
                        <p className="text-sm">Current policy changes are tightening only. Lowering a cap does not reset accepted usage; zero denies new roots. The same pool must have remaining daily and monthly capacity to admit an execution.</p>
                        <p className="text-sm text-muted-foreground">
                            Editing is unavailable until authoritative permissions and audited policy updates are connected. Displayed counts are accepted roots as of the snapshot, not completed tasks or live concurrency.
                        </p>
                    </section>
                </>
            )}
        </section>
    );
}
