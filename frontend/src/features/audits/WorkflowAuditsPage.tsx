import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import {
    ChevronDown,
    ChevronLeft,
    ChevronRight,
    ChevronUp,
    Clock,
    FilterX,
    Loader2,
    RefreshCw,
    ShieldCheck,
} from 'lucide-react';
import { getApiErrorMessage } from '@/api/apiErrors';
import { workflowApi } from '@/api/workflowApi';
import { workflowAuditApi } from '@/api/workflowAuditApi';
import type {
    PageResponse,
    WorkflowAuditAction,
    WorkflowAuditLog,
    WorkflowDefinition,
} from '@/types/api';
import { PageHeader } from '@/layouts/PageHeader';
import { Button } from '@/components/ui/button';
import { EmptyState } from '@/components/ui/empty-state';
import { ErrorBanner } from '@/components/ui/error-banner';
import { Input } from '@/components/ui/input';
import { StatusBadge } from '@/components/ui/status-badge';
import {
    Table,
    TableBody,
    TableCell,
    TableHead,
    TableHeader,
    TableRow,
} from '@/components/ui/table';
import {
    AUDIT_ACTION_LABELS,
    auditActionBadgeVariant,
    formatVersionTimestamp,
} from '@/features/workflow-studio/lib/versionFormatters';
import {
    AUDIT_ACTION_OPTIONS,
    AUDIT_PAGE_SIZE,
    INITIAL_AUDIT_FILTERS,
    applyAuditFilterPatch,
    buildWorkflowFilterOptions,
    toAuditQueryParams,
    type AuditFilterState,
} from '@/features/audits/lib/auditFilters';
import { cn } from '@/lib/utils';

const ACTOR_DEBOUNCE_MS = 150;

export default function WorkflowAuditsPage() {
    const [filters, setFilters] = useState<AuditFilterState>(INITIAL_AUDIT_FILTERS);
    const [actorInput, setActorInput] = useState('');
    const [auditsPage, setAuditsPage] = useState<PageResponse<WorkflowAuditLog> | null>(null);
    const [isLoadingAudits, setIsLoadingAudits] = useState(true);
    const [auditsError, setAuditsError] = useState<string | null>(null);
    const [workflows, setWorkflows] = useState<WorkflowDefinition[]>([]);
    const [workflowsLoaded, setWorkflowsLoaded] = useState(false);
    const [expandedAuditIds, setExpandedAuditIds] = useState<Record<string, boolean>>({});

    const auditsReqRef = useRef(0);
    const workflowsReqRef = useRef(0);

    const fetchWorkflows = useCallback(async () => {
        const reqId = ++workflowsReqRef.current;
        try {
            const list = await workflowApi.getAll();
            if (reqId !== workflowsReqRef.current) return;
            setWorkflows(list);
            setWorkflowsLoaded(true);
        } catch (err) {
            if (reqId !== workflowsReqRef.current) return;
            console.warn('Failed to load workflows for audit filter dropdown', err);
            setWorkflows([]);
            setWorkflowsLoaded(false);
        }
    }, []);

    const executeAuditFetch = useCallback(async (currentFilters: AuditFilterState) => {
        const reqId = ++auditsReqRef.current;
        try {
            const page = await workflowAuditApi.getOrgAudits(
                toAuditQueryParams(currentFilters, AUDIT_PAGE_SIZE),
            );
            if (reqId !== auditsReqRef.current) return;
            setAuditsError(null);
            setAuditsPage(page);
        } catch (err) {
            if (reqId !== auditsReqRef.current) return;
            setAuditsError(getApiErrorMessage(err, 'Failed to load workflow audit logs'));
            setAuditsPage(null);
        } finally {
            if (reqId === auditsReqRef.current) {
                setIsLoadingAudits(false);
            }
        }
    }, []);

    const updateFilters = useCallback(
        (updater: (prev: AuditFilterState) => AuditFilterState) => {
            setIsLoadingAudits(true);
            setAuditsError(null);
            setFilters(updater);
        },
        [],
    );

    useEffect(() => {
        const reqId = ++workflowsReqRef.current;
        void workflowApi
            .getAll()
            .then((list) => {
                if (reqId !== workflowsReqRef.current) return;
                setWorkflows(list);
                setWorkflowsLoaded(true);
            })
            .catch((err) => {
                if (reqId !== workflowsReqRef.current) return;
                console.warn('Failed to load workflows for audit filter dropdown', err);
                setWorkflows([]);
                setWorkflowsLoaded(false);
            });
    }, []);

    useEffect(() => {
        if (actorInput === filters.actor) return;
        const timer = window.setTimeout(() => {
            updateFilters((prev) => applyAuditFilterPatch(prev, { actor: actorInput }));
        }, ACTOR_DEBOUNCE_MS);
        return () => window.clearTimeout(timer);
    }, [actorInput, filters.actor, updateFilters]);

    useEffect(() => {
        const reqId = ++auditsReqRef.current;
        void workflowAuditApi
            .getOrgAudits(toAuditQueryParams(filters, AUDIT_PAGE_SIZE))
            .then((page) => {
                if (reqId !== auditsReqRef.current) return;
                setAuditsError(null);
                setAuditsPage(page);
            })
            .catch((err) => {
                if (reqId !== auditsReqRef.current) return;
                setAuditsError(getApiErrorMessage(err, 'Failed to load workflow audit logs'));
                setAuditsPage(null);
            })
            .finally(() => {
                if (reqId === auditsReqRef.current) {
                    setIsLoadingAudits(false);
                }
            });
    }, [filters]);

    const audits = useMemo(() => auditsPage?.content ?? [], [auditsPage]);
    const totalPages = Math.max(1, auditsPage?.totalPages ?? 1);
    const totalElements = auditsPage?.totalElements ?? 0;

    const activeWorkflowIds = useMemo(
        () =>
            new Set(
                workflows
                    .map((workflow) => workflow.id?.trim())
                    .filter((id): id is string => Boolean(id)),
            ),
        [workflows],
    );

    const workflowFilterOptions = useMemo(
        () => buildWorkflowFilterOptions(workflows, audits, filters.workflowDefinitionId),
        [workflows, audits, filters.workflowDefinitionId],
    );

    const hasActiveFilters = Boolean(
        filters.action ||
            filters.workflowDefinitionId ||
            filters.actor ||
            actorInput ||
            filters.fromDate ||
            filters.toDate,
    );

    const handleRefresh = () => {
        setIsLoadingAudits(true);
        setAuditsError(null);
        void fetchWorkflows();
        void executeAuditFetch(filters);
    };

    const handleClearFilters = () => {
        setActorInput('');
        updateFilters(() => INITIAL_AUDIT_FILTERS);
    };

    const toggleAuditExpanded = (auditId: string) => {
        setExpandedAuditIds((prev) => ({
            ...prev,
            [auditId]: !prev[auditId],
        }));
    };

    return (
        <div className="flex h-full flex-col bg-background">
            <PageHeader
                title={
                    <h1 data-testid="audits-page-heading" className="text-sm font-semibold">
                        Workflow Audits
                    </h1>
                }
                actions={
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        data-testid="audits-refresh-btn"
                        disabled={isLoadingAudits}
                        onClick={handleRefresh}
                    >
                        <RefreshCw className={cn('h-4 w-4', isLoadingAudits && 'animate-spin')} />
                        Refresh
                    </Button>
                }
            />

            <div className="flex-1 overflow-auto p-[var(--density-page-p)]">
                <div className="mb-4 rounded-lg border border-border bg-card p-3 sm:p-4">
                    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-5">
                        <div className="flex min-w-0 flex-col gap-1">
                            <label
                                htmlFor="audits-filter-action"
                                className="text-xs font-medium text-muted-foreground"
                            >
                                Action
                            </label>
                            <select
                                id="audits-filter-action"
                                data-testid="audits-filter-action"
                                aria-label="Filter by audit action"
                                value={filters.action}
                                onChange={(e) => {
                                    const nextAction = e.target.value as WorkflowAuditAction | '';
                                    updateFilters((prev) =>
                                        applyAuditFilterPatch(prev, { action: nextAction }),
                                    );
                                }}
                                className="h-[var(--density-control-h)] w-full rounded-md border border-input bg-background px-2.5 text-sm text-foreground shadow-sm focus:outline-none focus:ring-1 focus:ring-ring"
                            >
                                <option value="">All actions</option>
                                {AUDIT_ACTION_OPTIONS.map((action) => (
                                    <option key={action} value={action}>
                                        {AUDIT_ACTION_LABELS[action]}
                                    </option>
                                ))}
                            </select>
                        </div>

                        <div className="flex min-w-0 flex-col gap-1">
                            <label
                                htmlFor="audits-filter-workflow"
                                className="text-xs font-medium text-muted-foreground"
                            >
                                Workflow
                            </label>
                            <select
                                id="audits-filter-workflow"
                                data-testid="audits-filter-workflow"
                                aria-label="Filter by workflow"
                                value={filters.workflowDefinitionId}
                                onChange={(e) => {
                                    const nextWorkflowId = e.target.value;
                                    updateFilters((prev) =>
                                        applyAuditFilterPatch(prev, {
                                            workflowDefinitionId: nextWorkflowId,
                                        }),
                                    );
                                }}
                                className="h-[var(--density-control-h)] w-full rounded-md border border-input bg-background px-2.5 text-sm text-foreground shadow-sm focus:outline-none focus:ring-1 focus:ring-ring"
                            >
                                <option value="">All workflows</option>
                                {workflowFilterOptions.map((option) => (
                                    <option key={option.id} value={option.id}>
                                        {option.label}
                                    </option>
                                ))}
                            </select>
                        </div>

                        <div className="flex min-w-0 flex-col gap-1">
                            <label
                                htmlFor="audits-filter-actor"
                                className="text-xs font-medium text-muted-foreground"
                            >
                                Actor
                            </label>
                            <Input
                                id="audits-filter-actor"
                                type="search"
                                data-testid="audits-filter-actor"
                                aria-label="Filter by actor email or ID"
                                placeholder="Email or user ID..."
                                value={actorInput}
                                onChange={(e) => setActorInput(e.target.value)}
                                onKeyDown={(e) => {
                                    if (e.key === 'Enter') {
                                        e.preventDefault();
                                        updateFilters((prev) =>
                                            applyAuditFilterPatch(prev, { actor: actorInput }),
                                        );
                                    }
                                }}
                            />
                        </div>

                        <div className="flex min-w-0 flex-col gap-1">
                            <label
                                htmlFor="audits-filter-from"
                                className="text-xs font-medium text-muted-foreground"
                            >
                                From date
                            </label>
                            <Input
                                id="audits-filter-from"
                                type="date"
                                data-testid="audits-filter-from"
                                aria-label="Filter from date"
                                value={filters.fromDate}
                                onChange={(e) => {
                                    const fromDate = e.target.value;
                                    updateFilters((prev) =>
                                        applyAuditFilterPatch(prev, { fromDate }),
                                    );
                                }}
                            />
                        </div>

                        <div className="flex min-w-0 flex-col gap-1">
                            <label
                                htmlFor="audits-filter-to"
                                className="text-xs font-medium text-muted-foreground"
                            >
                                To date
                            </label>
                            <Input
                                id="audits-filter-to"
                                type="date"
                                data-testid="audits-filter-to"
                                aria-label="Filter to date"
                                value={filters.toDate}
                                onChange={(e) => {
                                    const toDate = e.target.value;
                                    updateFilters((prev) =>
                                        applyAuditFilterPatch(prev, { toDate }),
                                    );
                                }}
                            />
                        </div>
                    </div>

                    {hasActiveFilters ? (
                        <div className="mt-3 flex items-center justify-between border-t border-border pt-2.5 text-xs text-muted-foreground">
                            <span>
                                Showing {totalElements} matching{' '}
                                {totalElements === 1 ? 'event' : 'events'}
                            </span>
                            <Button
                                type="button"
                                variant="ghost"
                                size="sm"
                                data-testid="audits-clear-filters-btn"
                                onClick={handleClearFilters}
                                className="h-7 gap-1.5 px-2 text-xs"
                            >
                                <FilterX className="h-3.5 w-3.5" aria-hidden />
                                Clear filters
                            </Button>
                        </div>
                    ) : null}
                </div>

                {auditsError ? (
                    <ErrorBanner
                        data-testid="audits-error-banner"
                        message={auditsError}
                        onRetry={handleRefresh}
                    />
                ) : isLoadingAudits && auditsPage === null ? (
                    <div
                        data-testid="audits-loading-state"
                        className="flex items-center justify-center rounded-lg border border-border bg-card py-16"
                    >
                        <Loader2 className="h-7 w-7 animate-spin text-muted-foreground" />
                    </div>
                ) : audits.length === 0 ? (
                    <div data-testid="audits-empty-state">
                        <EmptyState
                            icon={ShieldCheck}
                            title="No audit events found"
                            description={
                                hasActiveFilters
                                    ? 'No workflow audit events match your current filters.'
                                    : 'Audit events will appear here as workflows are created, edited, published, or restored.'
                            }
                        />
                    </div>
                ) : (
                    <div
                        data-testid="audits-table-container"
                        className="overflow-x-auto rounded-lg border border-border bg-card"
                    >
                        <Table>
                            <TableHeader className="bg-muted/50">
                                <TableRow>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Timestamp
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Action
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Workflow
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Version
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Actor
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Summary &amp; Changes
                                    </TableHead>
                                </TableRow>
                            </TableHeader>
                            <TableBody>
                                {audits.map((audit) => {
                                    const workflowDisplayName =
                                        audit.workflowName?.trim() || audit.workflowDefinitionId;
                                    const isActiveWorkflow =
                                        workflowsLoaded &&
                                        activeWorkflowIds.has(audit.workflowDefinitionId) &&
                                        audit.action !== 'DELETED';
                                    const isRemovedWorkflow =
                                        audit.action === 'DELETED' ||
                                        (workflowsLoaded &&
                                            !activeWorkflowIds.has(audit.workflowDefinitionId));
                                    const actorLabel =
                                        audit.actorEmail?.trim() ||
                                        audit.actorUserId?.trim() ||
                                        'System';
                                    const hasChanges = (audit.changes?.length ?? 0) > 0;
                                    const isExpanded = Boolean(expandedAuditIds[audit.id]);

                                    return (
                                        <TableRow
                                            key={audit.id}
                                            data-testid={`audit-row-${audit.id}`}
                                            className="align-top"
                                        >
                                            <TableCell className="whitespace-nowrap px-4 py-3 text-xs text-muted-foreground tabular-nums">
                                                <span className="inline-flex items-center gap-1.5">
                                                    <Clock className="h-3.5 w-3.5 shrink-0" aria-hidden />
                                                    {formatVersionTimestamp(audit.timestamp)}
                                                </span>
                                            </TableCell>

                                            <TableCell className="whitespace-nowrap px-4 py-3">
                                                <StatusBadge
                                                    data-testid={`audit-action-badge-${audit.id}`}
                                                    variant={auditActionBadgeVariant(audit.action)}
                                                    size="sm"
                                                >
                                                    {AUDIT_ACTION_LABELS[audit.action] ?? audit.action}
                                                </StatusBadge>
                                            </TableCell>

                                            <TableCell className="px-4 py-3">
                                                {isActiveWorkflow ? (
                                                    <Link
                                                        to={`/workflows/${audit.workflowDefinitionId}`}
                                                        title={workflowDisplayName}
                                                        className="block max-w-[14rem] truncate text-sm font-medium text-foreground hover:text-primary hover:underline"
                                                    >
                                                        {workflowDisplayName}
                                                    </Link>
                                                ) : (
                                                    <div className="flex min-w-0 max-w-[14rem] items-center gap-1.5">
                                                        <span
                                                            title={workflowDisplayName}
                                                            className="truncate text-sm font-medium text-foreground"
                                                        >
                                                            {workflowDisplayName}
                                                        </span>
                                                        {isRemovedWorkflow ? (
                                                            <span className="shrink-0 rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">
                                                                Removed
                                                            </span>
                                                        ) : null}
                                                    </div>
                                                )}
                                            </TableCell>

                                            <TableCell className="whitespace-nowrap px-4 py-3">
                                                <div className="flex flex-wrap items-center gap-1">
                                                    {audit.version != null ? (
                                                        <span className="rounded bg-muted px-1.5 py-0.5 font-mono text-[11px] font-medium text-foreground tabular-nums">
                                                            {`v${audit.version}`}
                                                        </span>
                                                    ) : null}
                                                    {audit.publishedVersion != null ? (
                                                        <span className="rounded bg-success-muted px-1.5 py-0.5 font-mono text-[11px] font-medium text-success tabular-nums">
                                                            {`Live v${audit.publishedVersion}`}
                                                        </span>
                                                    ) : null}
                                                    {audit.restoredFromVersion != null ? (
                                                        <span className="rounded bg-info-muted px-1.5 py-0.5 font-mono text-[11px] font-medium text-info tabular-nums">
                                                            {`From v${audit.restoredFromVersion}`}
                                                        </span>
                                                    ) : null}
                                                    {audit.version == null &&
                                                    audit.publishedVersion == null &&
                                                    audit.restoredFromVersion == null ? (
                                                        <span className="text-xs text-muted-foreground">
                                                            —
                                                        </span>
                                                    ) : null}
                                                </div>
                                            </TableCell>

                                            <TableCell className="px-4 py-3">
                                                <span
                                                    title={actorLabel}
                                                    className="block max-w-[12rem] truncate text-xs font-medium text-foreground"
                                                >
                                                    {actorLabel}
                                                </span>
                                            </TableCell>

                                            <TableCell className="min-w-[16rem] px-4 py-3">
                                                <p className="break-words text-sm text-foreground">
                                                    {audit.summary}
                                                </p>

                                                {hasChanges ? (
                                                    <div className="mt-1.5">
                                                        <button
                                                            type="button"
                                                            data-testid={`audit-diff-toggle-${audit.id}`}
                                                            aria-expanded={isExpanded}
                                                            onClick={() => toggleAuditExpanded(audit.id)}
                                                            className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline"
                                                        >
                                                            <span>
                                                                {isExpanded
                                                                    ? 'Hide changes'
                                                                    : `View ${audit.changes?.length} change${audit.changes?.length === 1 ? '' : 's'}`}
                                                            </span>
                                                            {isExpanded ? (
                                                                <ChevronUp className="h-3.5 w-3.5" aria-hidden />
                                                            ) : (
                                                                <ChevronDown className="h-3.5 w-3.5" aria-hidden />
                                                            )}
                                                        </button>

                                                        {isExpanded ? (
                                                            <div
                                                                data-testid={`audit-diff-panel-${audit.id}`}
                                                                className="mt-2 max-h-60 space-y-1.5 overflow-y-auto rounded-md border border-border/70 bg-muted/30 p-2.5 text-xs"
                                                            >
                                                                {audit.changes?.map((change, idx) => (
                                                                    <div
                                                                        key={`${change.field}-${idx}`}
                                                                        className="flex flex-wrap items-baseline gap-2"
                                                                    >
                                                                        <span className="break-all font-mono font-semibold text-foreground">
                                                                            {change.field}
                                                                        </span>
                                                                        <span className="shrink-0 rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium uppercase text-muted-foreground">
                                                                            {change.changeType}
                                                                        </span>
                                                                        {change.detail ? (
                                                                            <span className="min-w-0 break-words text-muted-foreground">
                                                                                {change.detail}
                                                                            </span>
                                                                        ) : null}
                                                                    </div>
                                                                ))}
                                                            </div>
                                                        ) : null}
                                                    </div>
                                                ) : null}
                                            </TableCell>
                                        </TableRow>
                                    );
                                })}
                            </TableBody>
                        </Table>

                        <div className="flex flex-wrap items-center justify-between gap-3 border-t border-border bg-muted/20 px-4 py-2.5 text-xs">
                            <span className="text-muted-foreground tabular-nums">
                                Page {filters.page + 1} of {totalPages} · {totalElements} total{' '}
                                {totalElements === 1 ? 'event' : 'events'}
                            </span>
                            <div className="flex items-center gap-1.5">
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="audits-pagination-prev"
                                    disabled={filters.page <= 0 || isLoadingAudits}
                                    onClick={() =>
                                        updateFilters((prev) => ({
                                            ...prev,
                                            page: Math.max(0, prev.page - 1),
                                        }))
                                    }
                                    className="h-7 px-2"
                                >
                                    <ChevronLeft className="h-3.5 w-3.5" aria-hidden />
                                    <span>Prev</span>
                                </Button>
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="audits-pagination-next"
                                    disabled={filters.page + 1 >= totalPages || isLoadingAudits}
                                    onClick={() =>
                                        updateFilters((prev) => ({
                                            ...prev,
                                            page: prev.page + 1,
                                        }))
                                    }
                                    className="h-7 px-2"
                                >
                                    <span>Next</span>
                                    <ChevronRight className="h-3.5 w-3.5" aria-hidden />
                                </Button>
                            </div>
                        </div>
                    </div>
                )}
            </div>
        </div>
    );
}
