import { useRef, type ReactNode } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ArrowRight, ChevronLeft, ChevronRight, ChevronsLeft, ListChecks, Loader2, RefreshCw } from 'lucide-react';
import { PageHeader } from '@/layouts/PageHeader';
import { Button } from '@/components/ui/button';
import { ErrorBanner } from '@/components/ui/error-banner';
import { Skeleton } from '@/components/ui/skeleton';
import { StatusBadge } from '@/components/ui/status-badge';
import { useAuthStore } from '@/auth/authStore';
import { useIsMobile } from '@/hooks/use-mobile';
import { ExecutionStatusBadge } from './ExecutionStatusBadge';
import { getExecutionScope } from './lib/executionScope';
import {
    MAX_HISTORY_PAGE, fallbackWorkflowName, historyDuration, historyStarted,
    type DefinitionMetadata, type DefinitionMetadataMap, type HistoryPage, type HistoryRow,
} from './lib/executionHistoryModel';
import { useExecutionHistory } from './lib/useExecutionHistory';

type RowProps = { row: HistoryRow; definition: DefinitionMetadata | null | undefined };
const controlClass = 'min-h-11 min-w-11 focus-visible:ring-2 focus-visible:ring-offset-2 focus-visible:ring-offset-background aria-disabled:cursor-not-allowed aria-disabled:opacity-50';
const cellClass = 'border-b border-border px-3 py-[var(--density-table-cell-p)] align-middle text-sm text-muted-foreground';
const headerClass = 'border-b border-border px-3 py-[var(--density-table-cell-p)] text-left text-xs font-medium text-muted-foreground';

function executionPath(row: HistoryRow): string {
    return `/executions/${encodeURIComponent(row.id)}`;
}

function WorkflowIdentity({ row, definition }: RowProps) {
    const name = definition?.name ?? (definition === null ? fallbackWorkflowName(row) : 'Workflow');
    const version = row.version === null ? 'Draft' : `v${row.version}`;
    const label = `${name} — ${version}, ${historyStarted(row)}. View execution details`;
    return (
        <div className="min-w-0">
            <div className="flex min-w-0 items-center gap-2">
                <Link
                    to={executionPath(row)}
                    data-testid={`open-execution-link-${row.id}`}
                    aria-label={label}
                    onClick={event => event.stopPropagation()}
                    className="flex min-h-11 min-w-11 flex-1 items-center gap-2 rounded-md px-2 text-sm font-semibold text-foreground hover:bg-accent hover:text-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
                >
                    <div
                        data-testid={`execution-workflow-name-${row.id}`}
                        className="min-w-0 flex-1 break-words [overflow-wrap:anywhere]"
                        title={definition?.name}
                    >
                        {definition === undefined
                            ? <Skeleton className="h-4 w-28 max-w-full" aria-label="Loading workflow name" />
                            : definition === null
                                ? <span className="font-medium text-muted-foreground">{name}</span>
                                : name}
                    </div>
                    <ArrowRight aria-hidden className="h-4 w-4 shrink-0 text-muted-foreground" />
                </Link>
                {row.version !== null ? (
                    <StatusBadge
                        data-testid={`execution-version-badge-${row.id}`}
                        variant="info"
                        size="sm"
                        className="shrink-0 font-mono normal-case tabular-nums"
                    >
                        {version}
                    </StatusBadge>
                ) : (
                    <StatusBadge data-testid={`execution-draft-badge-${row.id}`} variant="neutral" size="sm" className="shrink-0">
                        Draft
                    </StatusBadge>
                )}
            </div>
            {row.version === null && (
                <p className="px-2 text-xs leading-relaxed text-muted-foreground">Current draft name · no published version</p>
            )}
        </div>
    );
}

function RecordedTasks({ row, definition }: RowProps) {
    if (row.version === null) return <span>{row.completedIds.size} recorded done</span>;
    if (definition === undefined) return <Skeleton className="h-4 w-16" aria-label="Loading recorded task counts" />;
    if (definition === null || definition.definedCount === null) return <span>Unavailable</span>;
    if (definition.definedCount === 0) return <span>—</span>;
    let completed = 0;
    for (const id of row.completedIds) {
        if (definition.observedDefinedCompleted.has(id)) completed++;
    }
    return (
        <span
            className="tabular-nums"
            title="Distinct recorded completed steps / defined non-tool steps. Branches may not run."
            aria-label={`${completed} recorded completed steps of ${definition.definedCount} defined non-tool steps`}
        >
            {completed} / {definition.definedCount}
        </span>
    );
}

function CurrentStep({ row, definition }: RowProps) {
    if (row.stepId === null) {
        if (row.status === 'COMPLETED' || row.status === 'SUCCESS') return 'Completed';
        if (row.status === 'QUEUED' || row.status === 'PENDING') return 'Waiting to start';
        return '—';
    }
    if (row.version === null) {
        // The mutable draft cannot authenticate a historical step label.
        return <span className="break-words [overflow-wrap:anywhere]">Recorded ID: {row.stepId}</span>;
    }
    if (definition === undefined) return <Skeleton className="h-4 w-24" aria-label="Loading step name" />;
    const step = definition?.stepLabels.get(row.stepId);
    if (!step) return <span>Step unavailable</span>;
    return <span className={row.status === 'FAILED' ? 'text-destructive break-words [overflow-wrap:anywhere]' : 'break-words [overflow-wrap:anywhere]'}>{step}</span>;
}

function HistoryTable({ rows, metadata }: { rows: HistoryRow[]; metadata: DefinitionMetadataMap }) {
    const navigate = useNavigate();
    return (
        <section
            role="region"
            aria-label="Execution history"
            tabIndex={0}
            data-testid="executions-table-container"
            className="min-h-0 min-w-0 flex-1 overflow-auto rounded-xl border border-border bg-card focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
        >
            <table aria-label="Executions" className="w-full min-w-[1020px] table-fixed border-separate border-spacing-0">
                <thead className="sticky top-0 z-[1] bg-muted">
                    <tr>
                        <th scope="col" className={`w-[30%] ${headerClass}`}>Workflow</th>
                        <th scope="col" className={`w-[12%] ${headerClass}`}>Status</th>
                        <th scope="col" className={`w-[9%] ${headerClass}`}>Trigger</th>
                        <th scope="col" className={`w-[12%] ${headerClass}`}>Recorded / defined</th>
                        <th scope="col" className={`w-[15%] ${headerClass}`}>Started</th>
                        <th scope="col" className={`w-[8%] ${headerClass}`}>Duration</th>
                        <th scope="col" className={`w-[14%] ${headerClass}`}>Current / Failed Step</th>
                    </tr>
                </thead>
                <tbody>
                    {rows.map(row => {
                        const definition = metadata.get(row.definitionKey);
                        return (
                            <tr key={row.id} onClick={() => navigate(executionPath(row))} className="cursor-pointer motion-safe:transition-colors hover:bg-muted/40">
                                <td data-testid={`execution-row-${row.id}`} className={cellClass}>
                                    <WorkflowIdentity row={row} definition={definition} />
                                </td>
                                <td data-testid={`execution-status-cell-${row.id}`} className={cellClass}><ExecutionStatusBadge status={row.status} size="lg" /></td>
                                <td className={cellClass}>{row.triggeredBy}</td>
                                <td className={cellClass}><RecordedTasks row={row} definition={definition} /></td>
                                <td data-testid={`execution-timestamp-${row.id}`} className={`${cellClass} tabular-nums`}>{historyStarted(row)}</td>
                                <td data-testid={`execution-duration-${row.id}`} className={`${cellClass} tabular-nums`}>{historyDuration(row)}</td>
                                <td data-testid={`execution-failed-step-${row.id}`} className={cellClass}><CurrentStep row={row} definition={definition} /></td>
                            </tr>
                        );
                    })}
                </tbody>
            </table>
        </section>
    );
}

function CardFact({ label, children, testId }: { label: string; children: ReactNode; testId?: string }) {
    return (
        <div className="min-w-0">
            <dt className="mb-0.5 text-xs text-muted-foreground">{label}</dt>
            <dd data-testid={testId} className="min-w-0 break-words text-sm font-medium text-card-foreground [overflow-wrap:anywhere]">{children}</dd>
        </div>
    );
}

function HistoryCards({ rows, metadata }: { rows: HistoryRow[]; metadata: DefinitionMetadataMap }) {
    const navigate = useNavigate();
    return (
        <section
            role="region"
            aria-label="Execution history"
            tabIndex={0}
            data-testid="executions-table-container"
            className="min-h-0 min-w-0 flex-1 overflow-y-auto overflow-x-hidden rounded-lg focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
        >
            <ul className="space-y-3 pb-1">
                {rows.map(row => {
                    const definition = metadata.get(row.definitionKey);
                    return (
                        <li
                            key={row.id}
                            data-testid={`execution-row-${row.id}`}
                            onClick={() => navigate(executionPath(row))}
                            className="min-w-0 cursor-pointer space-y-3 rounded-xl border border-border bg-card p-3 text-card-foreground shadow-sm"
                        >
                            <WorkflowIdentity row={row} definition={definition} />
                            <div className="flex flex-wrap items-center justify-between gap-2 border-y border-border/70 py-2">
                                <span data-testid={`execution-status-cell-${row.id}`}><ExecutionStatusBadge status={row.status} size="md" /></span>
                                <span className="text-xs text-muted-foreground">{row.triggeredBy}</span>
                            </div>
                            <dl className="grid grid-cols-2 gap-3 px-1">
                                <CardFact label="Started" testId={`execution-timestamp-${row.id}`}>{historyStarted(row)}</CardFact>
                                <CardFact label="Duration" testId={`execution-duration-${row.id}`}>{historyDuration(row)}</CardFact>
                                <CardFact label="Recorded / defined"><RecordedTasks row={row} definition={definition} /></CardFact>
                                <CardFact label="Current / failed step" testId={`execution-failed-step-${row.id}`}><CurrentStep row={row} definition={definition} /></CardFact>
                            </dl>
                        </li>
                    );
                })}
            </ul>
        </section>
    );
}

function summary(page: HistoryPage): string {
    if (page.rows.length === 0) return page.totalElements === 0 ? 'No recorded executions' : 'No results on this page';
    const start = page.number * page.size + 1;
    const end = start + page.rows.length - 1;
    return end <= page.totalElements
        ? `Showing ${start.toLocaleString()}–${end.toLocaleString()} of ${page.totalElements.toLocaleString()} executions`
        : `${page.rows.length} records on this page`;
}

export default function ExecutionsList() {
    const scope = useAuthStore(state => getExecutionScope(state.me));
    if (scope === null) {
        return (
            <div className="flex h-full min-h-0 flex-col bg-background">
                <PageHeader title={<h1 data-testid="executions-list-heading" className="text-sm font-semibold">Executions</h1>} />
                <div className="flex flex-1 items-center justify-center p-6 text-center">
                    <p role="alert" className="text-sm text-muted-foreground">Execution history requires an active signed-in organization.</p>
                </div>
            </div>
        );
    }
    return <ScopedExecutionsList key={scope} scope={scope} />;
}

function ScopedExecutionsList({ scope }: { scope: string }) {
    const { state, pageIndex, sort, metadata, requestPage } = useExecutionHistory(scope);
    const mobile = useIsMobile();
    const refreshRef = useRef<HTMLButtonElement>(null);
    const loading = state.status === 'loading';
    const page = state.status === 'ready' ? state.page : null;
    const accessiblePages = page ? Math.min(page.totalPages, MAX_HISTORY_PAGE + 1) : null;
    const canPrevious = !loading && pageIndex > 0;
    const canNext = !loading && page !== null && accessiblePages !== null
        && page.rows.length > 0 && pageIndex + 1 < accessiblePages;
    const refresh = () => { if (!loading) requestPage(pageIndex, sort); };

    return (
        <div className="flex h-full min-h-0 min-w-0 flex-col bg-background">
            <PageHeader
                title={<h1 data-testid="executions-list-heading" className="text-sm font-semibold">Executions</h1>}
                actions={
                    <Button ref={refreshRef} type="button" data-testid="refresh-executions-btn" variant="outline" size="sm"
                        aria-disabled={loading} onClick={refresh} className={controlClass} title="Refresh current history page">
                        <RefreshCw aria-hidden className={loading ? 'h-4 w-4 motion-safe:animate-spin' : 'h-4 w-4'} /> Refresh
                    </Button>
                }
            />
            <div className="flex min-h-0 min-w-0 flex-1 flex-col gap-3 overflow-hidden p-[var(--density-page-p)]">
                <div className="flex shrink-0 flex-wrap items-end justify-between gap-x-4 gap-y-2">
                    <div className="min-w-0 space-y-1">
                        <h2 className="text-base font-semibold tracking-tight text-foreground">Execution history</h2>
                        <p className="text-xs leading-relaxed text-muted-foreground">
                            Recorded runs in this organization. Open a run for its details and live monitoring when active.
                        </p>
                        {state.status === 'ready' && (
                            <p className="text-xs text-muted-foreground tabular-nums">
                                Page refreshed <time dateTime={state.receivedAt}>{new Date(state.receivedAt).toLocaleTimeString()}</time>
                            </p>
                        )}
                    </div>
                    <label className="flex shrink-0 items-center gap-2 text-xs font-medium text-muted-foreground">
                        Order
                        <select aria-label="Execution order" value={sort}
                            onChange={event => {
                                const next = event.target.value;
                                if ((next === 'desc' || next === 'asc') && next !== sort) requestPage(0, next, true);
                            }}
                            className="min-h-11 rounded-md border border-input bg-background px-3 text-sm text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
                            <option value="desc">Newest first</option>
                            <option value="asc">Oldest first</option>
                        </select>
                    </label>
                </div>

                {state.status === 'loading' ? (
                    <div role="status" className="flex min-h-0 flex-1 items-center justify-center gap-2 rounded-xl border border-border bg-card p-4 text-center text-sm text-muted-foreground">
                        <Loader2 aria-hidden className="h-5 w-5 motion-safe:animate-spin" />
                        Loading executions
                    </div>
                ) : state.status === 'error' ? (
                    <div className="min-h-0 flex-1 overflow-auto">
                        <ErrorBanner data-testid="executions-error-banner" message="We couldn't load executions right now."
                            className="[&_button]:min-h-11 [&_button]:min-w-11"
                            onRetry={() => {
                                refreshRef.current?.focus({ preventScroll: true });
                                refresh();
                            }} />
                    </div>
                ) : page && page.rows.length > 0 ? (
                    mobile ? <HistoryCards rows={page.rows} metadata={metadata} /> : <HistoryTable rows={page.rows} metadata={metadata} />
                ) : (
                    <div data-testid="executions-empty-state" className="flex min-h-0 flex-1 flex-col items-center justify-center gap-3 overflow-auto rounded-xl border border-dashed border-border bg-card p-5 text-center">
                        <ListChecks aria-hidden className="h-8 w-8 text-muted-foreground" />
                        <div role="status" className="space-y-2">
                            <p className="text-sm font-semibold text-foreground">{page?.totalElements === 0 ? 'No executions found' : 'No executions on this page'}</p>
                            <p className="max-w-sm text-sm text-muted-foreground">
                                {page?.totalElements === 0 ? 'Run a workflow to see recorded executions here.' : 'History may have changed. Refresh or go to another page.'}
                            </p>
                        </div>
                        {page?.totalElements === 0 && <Button variant="outline" asChild className="min-h-11"><Link to="/workflows">Browse workflows</Link></Button>}
                    </div>
                )}

                <nav aria-label="Execution history pagination" className="flex shrink-0 flex-wrap items-center justify-between gap-2 rounded-lg border border-border bg-card px-3 py-2">
                    <p role="status" data-testid="execution-page-summary" className="text-xs text-muted-foreground tabular-nums">
                        {loading ? `Loading page ${pageIndex + 1}` : page ? summary(page) : `Page ${pageIndex + 1} unavailable`}
                    </p>
                    <div className="flex flex-wrap items-center gap-1.5">
                        <Button type="button" size="sm" variant="outline" aria-label="First page"
                            aria-disabled={!canPrevious} className={controlClass}
                            onClick={() => { if (canPrevious) requestPage(0, sort); }}>
                            <ChevronsLeft aria-hidden className="h-4 w-4" />
                        </Button>
                        <Button type="button" size="sm" variant="outline" aria-label="Previous page"
                            aria-disabled={!canPrevious} className={controlClass}
                            onClick={() => { if (canPrevious) requestPage(pageIndex - 1, sort); }}>
                            <ChevronLeft aria-hidden className="h-4 w-4" />
                        </Button>
                        <span className="px-1 text-xs font-medium text-foreground tabular-nums">
                            Page {pageIndex + 1}{accessiblePages !== null && accessiblePages > 0
                                ? pageIndex + 1 > accessiblePages ? ' no longer available' : ` of ${accessiblePages.toLocaleString()}`
                                : ''}
                        </span>
                        <Button type="button" size="sm" variant="outline" aria-label="Next page"
                            aria-disabled={!canNext} className={controlClass}
                            onClick={() => { if (canNext) requestPage(pageIndex + 1, sort); }}>
                            <ChevronRight aria-hidden className="h-4 w-4" />
                        </Button>
                    </div>
                    {page && page.totalPages > MAX_HISTORY_PAGE + 1 && (
                        <p className="basis-full text-xs text-muted-foreground">Deep history navigation is bounded by the server. Switch order to inspect the other end of history.</p>
                    )}
                </nav>
            </div>
        </div>
    );
}
