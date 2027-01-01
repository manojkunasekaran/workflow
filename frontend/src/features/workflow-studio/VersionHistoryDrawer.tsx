import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    ChevronDown,
    ChevronLeft,
    ChevronRight,
    ChevronUp,
    Clock,
    GitCompare,
    History,
    Layers,
    RefreshCw,
    RotateCcw,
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
    WorkflowVersionDetail,
    WorkflowVersionSummary,
} from '@/types/api';
import { Button } from '@/components/ui/button';
import { EmptyState } from '@/components/ui/empty-state';
import { ErrorBanner } from '@/components/ui/error-banner';
import {
    Sheet,
    SheetContent,
    SheetDescription,
    SheetHeader,
    SheetTitle,
} from '@/components/ui/sheet';
import { Skeleton } from '@/components/ui/skeleton';
import { StatusBadge } from '@/components/ui/status-badge';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
    AUDIT_ACTION_LABELS,
    auditActionBadgeVariant,
    formatVersionTimestamp,
    snapshotTypeBadgeVariant,
    snapshotTypeLabel,
} from '@/features/workflow-studio/lib/versionFormatters';
import {
    computeWorkflowVersionDiff,
    resolveSnapshotTaskName,
} from '@/features/workflow-studio/lib/workflowVersionDiff';
import { cn } from '@/lib/utils';

const PAGE_SIZE = 10;

const AUDIT_ACTION_OPTIONS: WorkflowAuditAction[] = [
    'CREATED',
    'DRAFT_UPDATED',
    'PUBLISHED',
    'UNPUBLISHED',
    'VERSION_RESTORED',
    'INTEGRATION_ASSIGNED',
    'INTEGRATION_REMOVED',
    'DELETED',
];

export interface VersionHistoryDrawerProps {
    open: boolean;
    onOpenChange: (open: boolean) => void;
    workflowId: string | null;
    currentDraft: WorkflowDefinition | null;
    isDirty: boolean;
    refreshKey?: number;
    onRequestRestore: (version: WorkflowVersionSummary) => void;
}

interface VersionHistoryDrawerBodyProps extends VersionHistoryDrawerProps {
    activeTab: 'versions' | 'audits';
    onTabChange: (tab: 'versions' | 'audits') => void;
}

function VersionHistoryDrawerBody({
    open,
    workflowId,
    currentDraft,
    isDirty,
    refreshKey = 0,
    onRequestRestore,
    activeTab,
    onTabChange,
}: VersionHistoryDrawerBodyProps) {
    // Versions state
    const [versionsPage, setVersionsPage] = useState<PageResponse<WorkflowVersionSummary> | null>(null);
    const [versionsPageNum, setVersionsPageNum] = useState(0);
    const [includeBackups, setIncludeBackups] = useState(true);
    const [isLoadingVersions, setIsLoadingVersions] = useState(false);
    const [versionsError, setVersionsError] = useState<string | null>(null);
    const [selectedVersionNum, setSelectedVersionNum] = useState<number | null>(null);
    const [selectedDetail, setSelectedDetail] = useState<WorkflowVersionDetail | null>(null);
    const [isLoadingDetail, setIsLoadingDetail] = useState(false);
    const [detailError, setDetailError] = useState<string | null>(null);

    // Audits state
    const [auditsPage, setAuditsPage] = useState<PageResponse<WorkflowAuditLog> | null>(null);
    const [auditsPageNum, setAuditsPageNum] = useState(0);
    const [auditActionFilter, setAuditActionFilter] = useState<WorkflowAuditAction | ''>('');
    const [isLoadingAudits, setIsLoadingAudits] = useState(false);
    const [auditsError, setAuditsError] = useState<string | null>(null);
    const [expandedAuditIds, setExpandedAuditIds] = useState<Record<string, boolean>>({});

    const selectedVersionNumRef = useRef<number | null>(null);
    const versionsReqRef = useRef(0);
    const detailReqRef = useRef(0);
    const auditsReqRef = useRef(0);

    const fetchVersions = useCallback(
        async (id: string, pageNum: number, backups: boolean) => {
            const reqId = ++versionsReqRef.current;
            setIsLoadingVersions(true);
            setVersionsError(null);
            try {
                const page = await workflowApi.listVersions(id, {
                    page: pageNum,
                    size: PAGE_SIZE,
                    includeBackups: backups,
                });
                if (reqId !== versionsReqRef.current) return;
                setVersionsPage(page);
                const prevSelected = selectedVersionNumRef.current;
                const nextSelected =
                    prevSelected != null && page.content.some((v) => v.version === prevSelected)
                        ? prevSelected
                        : (page.content[0]?.version ?? null);
                selectedVersionNumRef.current = nextSelected;
                setSelectedVersionNum(nextSelected);
                if (nextSelected == null) {
                    detailReqRef.current += 1;
                    setSelectedDetail(null);
                    setDetailError(null);
                    setIsLoadingDetail(false);
                }
            } catch (error) {
                if (reqId !== versionsReqRef.current) return;
                setVersionsError(getApiErrorMessage(error, 'Failed to load workflow versions'));
                setVersionsPage(null);
                selectedVersionNumRef.current = null;
                setSelectedVersionNum(null);
                detailReqRef.current += 1;
                setSelectedDetail(null);
                setDetailError(null);
                setIsLoadingDetail(false);
            } finally {
                if (reqId === versionsReqRef.current) {
                    setIsLoadingVersions(false);
                }
            }
        },
        [],
    );

    const fetchVersionDetail = useCallback(async (id: string, version: number) => {
        const reqId = ++detailReqRef.current;
        setIsLoadingDetail(true);
        setDetailError(null);
        try {
            const detail = await workflowApi.getVersion(id, version);
            if (reqId !== detailReqRef.current) return;
            setSelectedDetail(detail);
        } catch (error) {
            if (reqId !== detailReqRef.current) return;
            setDetailError(getApiErrorMessage(error, `Failed to load snapshot v${version}`));
            setSelectedDetail(null);
        } finally {
            if (reqId === detailReqRef.current) {
                setIsLoadingDetail(false);
            }
        }
    }, []);

    const fetchAudits = useCallback(
        async (id: string, pageNum: number, action: WorkflowAuditAction | '') => {
            const reqId = ++auditsReqRef.current;
            setIsLoadingAudits(true);
            setAuditsError(null);
            try {
                const page = await workflowAuditApi.getWorkflowAudits(id, {
                    page: pageNum,
                    size: PAGE_SIZE,
                    ...(action ? { action } : {}),
                });
                if (reqId !== auditsReqRef.current) return;
                setAuditsPage(page);
            } catch (error) {
                if (reqId !== auditsReqRef.current) return;
                setAuditsError(getApiErrorMessage(error, 'Failed to load audit logs'));
                setAuditsPage(null);
            } finally {
                if (reqId === auditsReqRef.current) {
                    setIsLoadingAudits(false);
                }
            }
        },
        [],
    );

    // Load versions when drawer opens or versions query parameters change
    useEffect(() => {
        if (!open || !workflowId || activeTab !== 'versions') return;
        let cancelled = false;
        void Promise.resolve().then(() => {
            if (!cancelled) {
                void fetchVersions(workflowId, versionsPageNum, includeBackups);
            }
        });
        return () => {
            cancelled = true;
        };
    }, [open, workflowId, activeTab, versionsPageNum, includeBackups, refreshKey, fetchVersions]);

    // Load selected version snapshot detail
    useEffect(() => {
        if (!open || !workflowId || activeTab !== 'versions' || selectedVersionNum == null) {
            return;
        }
        let cancelled = false;
        void Promise.resolve().then(() => {
            if (!cancelled) {
                void fetchVersionDetail(workflowId, selectedVersionNum);
            }
        });
        return () => {
            cancelled = true;
        };
    }, [open, workflowId, activeTab, selectedVersionNum, refreshKey, fetchVersionDetail]);

    // Load audits when drawer opens on audits tab or audit query parameters change
    useEffect(() => {
        if (!open || !workflowId || activeTab !== 'audits') return;
        let cancelled = false;
        void Promise.resolve().then(() => {
            if (!cancelled) {
                void fetchAudits(workflowId, auditsPageNum, auditActionFilter);
            }
        });
        return () => {
            cancelled = true;
        };
    }, [open, workflowId, activeTab, auditsPageNum, auditActionFilter, refreshKey, fetchAudits]);

    const visibleDetail =
        selectedVersionNum != null && selectedDetail?.version === selectedVersionNum
            ? selectedDetail
            : null;
    const visibleDetailError = selectedVersionNum != null ? detailError : null;

    const versionDiff = useMemo(() => {
        if (!visibleDetail) return null;
        return computeWorkflowVersionDiff(visibleDetail, currentDraft);
    }, [visibleDetail, currentDraft]);

    const versions = versionsPage?.content ?? [];
    const versionsTotalPages = Math.max(1, versionsPage?.totalPages ?? 0);
    const audits = auditsPage?.content ?? [];
    const auditsTotalPages = Math.max(1, auditsPage?.totalPages ?? 0);

    const toggleAuditExpanded = (auditId: string) => {
        setExpandedAuditIds((prev) => ({
            ...prev,
            [auditId]: !prev[auditId],
        }));
    };

    return (
        <>
            <SheetHeader className="border-b border-border px-4 py-4 pr-12 text-left sm:px-6">
                    <SheetTitle className="flex items-center gap-2 text-base">
                        <History className="h-4 w-4 text-primary" aria-hidden />
                        <span>Version History &amp; Audit Log</span>
                    </SheetTitle>
                    <SheetDescription className="text-xs">
                        Inspect immutable snapshots, compare against your current draft, restore a
                        previous version, or review every change.
                    </SheetDescription>
                </SheetHeader>

                <Tabs
                    value={activeTab}
                    onValueChange={(next) => onTabChange(next as 'versions' | 'audits')}
                    className="flex min-h-0 flex-1 flex-col"
                >
                    <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-muted/20 px-4 py-2.5 sm:px-6">
                        <TabsList>
                            <TabsTrigger value="versions" data-testid="history-tab-versions">
                                Versions
                            </TabsTrigger>
                            <TabsTrigger value="audits" data-testid="history-tab-audits">
                                Audit Log
                            </TabsTrigger>
                        </TabsList>

                        {isDirty ? (
                            <span className="rounded-md border border-warning/30 bg-warning-muted/30 px-2 py-1 text-[11px] font-medium text-foreground">
                                Local canvas has unsaved edits
                            </span>
                        ) : null}
                    </div>

                    <TabsContent
                        value="versions"
                        className="mt-0 flex min-h-0 flex-1 flex-col overflow-hidden"
                    >
                        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-2.5 sm:px-6">
                            <label className="inline-flex cursor-pointer items-center gap-2 text-xs text-muted-foreground">
                                <input
                                    type="checkbox"
                                    data-testid="versions-include-backups-toggle"
                                    checked={includeBackups}
                                    onChange={(e) => {
                                        setIncludeBackups(e.target.checked);
                                        setVersionsPageNum(0);
                                    }}
                                    className="h-3.5 w-3.5 rounded border-input accent-primary"
                                />
                                <span>Include pre-restore backups</span>
                            </label>

                            <div className="flex items-center gap-2">
                                {versionsPage ? (
                                    <span className="text-xs text-muted-foreground tabular-nums">
                                        {versionsPage.totalElements} version
                                        {versionsPage.totalElements === 1 ? '' : 's'}
                                    </span>
                                ) : null}
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="versions-refresh-btn"
                                    disabled={isLoadingVersions || !workflowId}
                                    onClick={() => {
                                        if (workflowId) {
                                            void fetchVersions(workflowId, versionsPageNum, includeBackups);
                                        }
                                    }}
                                >
                                    <RefreshCw
                                        className={cn('h-3.5 w-3.5', isLoadingVersions && 'animate-spin')}
                                    />
                                    <span>Refresh</span>
                                </Button>
                            </div>
                        </div>

                        {versionsError ? (
                            <div className="p-4 sm:p-6">
                                <ErrorBanner
                                    data-testid="versions-error-banner"
                                    message={versionsError}
                                    onRetry={
                                        workflowId
                                            ? () =>
                                                  void fetchVersions(
                                                      workflowId,
                                                      versionsPageNum,
                                                      includeBackups,
                                                  )
                                            : undefined
                                    }
                                />
                            </div>
                        ) : isLoadingVersions && versions.length === 0 ? (
                            <div className="space-y-3 p-4 sm:p-6" data-testid="version-list-loading">
                                <Skeleton className="h-20 w-full" />
                                <Skeleton className="h-20 w-full" />
                                <Skeleton className="h-20 w-full" />
                            </div>
                        ) : versions.length === 0 ? (
                            <div className="p-4 sm:p-6" data-testid="versions-empty-state">
                                <EmptyState
                                    icon={Layers}
                                    title="No versions published yet"
                                    description="Publish this workflow to create an immutable version snapshot."
                                />
                            </div>
                        ) : (
                            <div className="grid min-h-0 flex-1 grid-cols-1 grid-rows-[auto_minmax(0,1fr)] overflow-hidden lg:grid-cols-12 lg:grid-rows-1">
                                <div className="flex min-h-0 max-h-[42vh] flex-col border-b border-border lg:col-span-5 lg:max-h-none lg:border-b-0 lg:border-r">
                                    <div className="min-h-0 flex-1 space-y-2 overflow-y-auto p-3.5 scrollbar-thin sm:p-4">
                                        {versions.map((v) => {
                                            const isSelected = selectedVersionNum === v.version;
                                            const isLive =
                                                currentDraft?.status === 'PUBLISHED' &&
                                                currentDraft?.publishedVersion === v.version &&
                                                v.snapshotType === 'PUBLISHED';

                                            return (
                                                <div
                                                    key={v.id}
                                                    data-testid={`version-row-${v.version}`}
                                                    onClick={() => {
                                                        selectedVersionNumRef.current = v.version;
                                                        setSelectedVersionNum(v.version);
                                                    }}
                                                    className={cn(
                                                        'group cursor-pointer rounded-lg border p-3 transition-colors',
                                                        isSelected
                                                            ? 'border-primary bg-primary/5 ring-1 ring-primary/40'
                                                            : 'border-border bg-card hover:bg-muted/40',
                                                    )}
                                                >
                                                    <div className="flex items-start justify-between gap-2">
                                                        <div className="flex flex-wrap items-center gap-1.5">
                                                            <span className="font-mono text-xs font-semibold text-foreground">
                                                                v{v.version}
                                                            </span>
                                                            <StatusBadge
                                                                variant={snapshotTypeBadgeVariant(
                                                                    v.snapshotType,
                                                                )}
                                                                size="sm"
                                                            >
                                                                {snapshotTypeLabel(v.snapshotType)}
                                                            </StatusBadge>
                                                            {isLive ? (
                                                                <StatusBadge
                                                                    data-testid={`version-live-badge-${v.version}`}
                                                                    variant="info"
                                                                    size="sm"
                                                                >
                                                                    Live
                                                                </StatusBadge>
                                                            ) : null}
                                                        </div>

                                                        <Button
                                                            type="button"
                                                            variant="outline"
                                                            size="sm"
                                                            data-testid={`restore-version-btn-${v.version}`}
                                                            onClick={(e) => {
                                                                e.stopPropagation();
                                                                onRequestRestore(v);
                                                            }}
                                                            className="h-7 px-2 text-[11px]"
                                                        >
                                                            <RotateCcw className="h-3 w-3" />
                                                            <span>Restore</span>
                                                        </Button>
                                                    </div>

                                                    <p className="mt-1.5 truncate text-xs font-medium text-foreground">
                                                        {v.name}
                                                    </p>

                                                    <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-[11px] text-muted-foreground">
                                                        <span>
                                                            {v.taskCount} task{v.taskCount === 1 ? '' : 's'}
                                                        </span>
                                                        {v.triggerType ? (
                                                            <span>· {v.triggerType}</span>
                                                        ) : null}
                                                        {v.restoredFromVersion != null ? (
                                                            <span className="rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium text-foreground">
                                                                From v{v.restoredFromVersion}
                                                            </span>
                                                        ) : null}
                                                    </div>

                                                    {v.changeNote ? (
                                                        <p className="mt-1.5 line-clamp-2 rounded bg-muted/60 px-2 py-1 text-[11px] text-foreground/90">
                                                            {v.changeNote}
                                                        </p>
                                                    ) : null}

                                                    <div className="mt-2 flex items-center justify-between gap-2 text-[10px] text-muted-foreground">
                                                        <span className="truncate">
                                                            {v.publishedByEmail || v.publishedBy || 'System'}
                                                        </span>
                                                        <span className="shrink-0 tabular-nums">
                                                            {formatVersionTimestamp(v.publishedAt)}
                                                        </span>
                                                    </div>
                                                </div>
                                            );
                                        })}
                                    </div>

                                    <div className="flex items-center justify-between border-t border-border bg-muted/20 px-4 py-2 text-xs">
                                        <span className="text-muted-foreground tabular-nums">
                                            Page {versionsPageNum + 1} of {versionsTotalPages}
                                        </span>
                                        <div className="flex items-center gap-1.5">
                                            <Button
                                                type="button"
                                                variant="outline"
                                                size="sm"
                                                data-testid="versions-pagination-prev"
                                                disabled={versionsPageNum <= 0 || isLoadingVersions}
                                                onClick={() =>
                                                    setVersionsPageNum((p) => Math.max(0, p - 1))
                                                }
                                                className="h-7 px-2"
                                            >
                                                <ChevronLeft className="h-3.5 w-3.5" />
                                                <span>Prev</span>
                                            </Button>
                                            <Button
                                                type="button"
                                                variant="outline"
                                                size="sm"
                                                data-testid="versions-pagination-next"
                                                disabled={
                                                    versionsPageNum + 1 >= versionsTotalPages ||
                                                    isLoadingVersions
                                                }
                                                onClick={() => setVersionsPageNum((p) => p + 1)}
                                                className="h-7 px-2"
                                            >
                                                <span>Next</span>
                                                <ChevronRight className="h-3.5 w-3.5" />
                                            </Button>
                                        </div>
                                    </div>
                                </div>

                                <div
                                    data-testid="version-preview-panel"
                                    className="min-h-0 overflow-y-auto bg-muted/10 p-4 scrollbar-thin sm:p-5 lg:col-span-7"
                                >
                                    {selectedVersionNum == null ? (
                                        <p className="text-xs text-muted-foreground">
                                            Select a version from the list to inspect its snapshot and
                                            diff against your current draft.
                                        </p>
                                    ) : isLoadingDetail ? (
                                        <div className="space-y-3">
                                            <Skeleton className="h-12 w-full" />
                                            <Skeleton className="h-28 w-full" />
                                            <Skeleton className="h-32 w-full" />
                                        </div>
                                    ) : visibleDetailError ? (
                                        <ErrorBanner
                                            data-testid="version-detail-error-banner"
                                            message={visibleDetailError}
                                            onRetry={
                                                workflowId && selectedVersionNum != null
                                                    ? () =>
                                                          void fetchVersionDetail(
                                                              workflowId,
                                                              selectedVersionNum,
                                                          )
                                                    : undefined
                                            }
                                        />
                                    ) : visibleDetail ? (
                                        <div className="space-y-4">
                                            <div className="flex flex-wrap items-start justify-between gap-3 border-b border-border pb-3">
                                                <div>
                                                    <div className="flex items-center gap-2">
                                                        <h3 className="text-sm font-semibold text-foreground">
                                                            Snapshot v{visibleDetail.version}
                                                        </h3>
                                                        <StatusBadge
                                                            variant={snapshotTypeBadgeVariant(
                                                                visibleDetail.snapshotType,
                                                            )}
                                                            size="sm"
                                                        >
                                                            {snapshotTypeLabel(
                                                                visibleDetail.snapshotType,
                                                            )}
                                                        </StatusBadge>
                                                    </div>
                                                    <p className="mt-1 text-xs text-muted-foreground">
                                                        {visibleDetail.name} ·{' '}
                                                        {visibleDetail.trigger?.type ??
                                                            visibleDetail.triggerType ??
                                                            'MANUAL'}{' '}
                                                        trigger · {visibleDetail.tasks.length} task
                                                        {visibleDetail.tasks.length === 1 ? '' : 's'}
                                                    </p>
                                                </div>
                                                <Button
                                                    type="button"
                                                    size="sm"
                                                    onClick={() => onRequestRestore(visibleDetail)}
                                                >
                                                    <RotateCcw className="h-3.5 w-3.5" />
                                                    <span>Restore v{visibleDetail.version}</span>
                                                </Button>
                                            </div>

                                            <div
                                                data-testid="version-diff-summary"
                                                className="space-y-2.5 rounded-lg border border-border bg-card p-3.5"
                                            >
                                                <div className="flex items-center justify-between gap-2">
                                                    <span className="inline-flex items-center gap-1.5 text-xs font-semibold text-foreground">
                                                        <GitCompare
                                                            className="h-3.5 w-3.5 text-muted-foreground"
                                                            aria-hidden
                                                        />
                                                        Comparison vs Current Draft
                                                    </span>
                                                    {versionDiff?.draftAvailable ? (
                                                        <StatusBadge
                                                            variant={
                                                                versionDiff.hasChanges
                                                                    ? 'warning'
                                                                    : 'success'
                                                            }
                                                            size="sm"
                                                        >
                                                            {versionDiff.hasChanges
                                                                ? 'Differs from draft'
                                                                : 'Matches draft'}
                                                        </StatusBadge>
                                                    ) : null}
                                                </div>

                                                {versionDiff && !versionDiff.draftAvailable ? (
                                                    <p className="text-xs text-muted-foreground">
                                                        Draft comparison unavailable.
                                                    </p>
                                                ) : versionDiff && !versionDiff.hasChanges ? (
                                                    <p className="text-xs text-muted-foreground">
                                                        Your current draft matches snapshot v
                                                        {visibleDetail.version}.
                                                    </p>
                                                ) : versionDiff ? (
                                                    <div className="space-y-2 text-xs">
                                                        {versionDiff.metadataChanges.map((item) => (
                                                            <div
                                                                key={item.field}
                                                                className="rounded-md border border-border/70 bg-muted/30 px-2.5 py-1.5"
                                                            >
                                                                <span className="font-medium text-foreground">
                                                                    {item.label}:
                                                                </span>{' '}
                                                                <span className="text-muted-foreground">
                                                                    v{visibleDetail.version}:{' '}
                                                                    {item.snapshotValue}
                                                                </span>{' '}
                                                                <span className="text-muted-foreground">
                                                                    → Draft: {item.draftValue}
                                                                </span>
                                                            </div>
                                                        ))}

                                                        {versionDiff.tasksAdded.map((t) => (
                                                            <div
                                                                key={`added-${t.taskId}`}
                                                                className="flex items-center justify-between gap-2 rounded-md border border-success/30 bg-success-muted/40 px-2.5 py-1.5 text-foreground"
                                                            >
                                                                <span className="truncate">
                                                                    + Added in draft: {t.displayName} (
                                                                    {t.type})
                                                                </span>
                                                                <StatusBadge variant="success" size="sm">
                                                                    Added
                                                                </StatusBadge>
                                                            </div>
                                                        ))}

                                                        {versionDiff.tasksRemoved.map((t) => (
                                                            <div
                                                                key={`removed-${t.taskId}`}
                                                                className="flex items-center justify-between gap-2 rounded-md border border-danger/30 bg-danger-muted/40 px-2.5 py-1.5 text-foreground"
                                                            >
                                                                <span className="truncate">
                                                                    − Removed from draft: {t.displayName}{' '}
                                                                    ({t.type})
                                                                </span>
                                                                <StatusBadge variant="danger" size="sm">
                                                                    Removed
                                                                </StatusBadge>
                                                            </div>
                                                        ))}

                                                        {versionDiff.tasksModified.map((t) => (
                                                            <div
                                                                key={`mod-${t.taskId}`}
                                                                className="flex items-center justify-between gap-2 rounded-md border border-warning/30 bg-warning-muted/30 px-2.5 py-1.5 text-foreground"
                                                            >
                                                                <span className="truncate">
                                                                    ~ Modified: {t.displayName} (
                                                                    {t.changedFields.join(', ')})
                                                                </span>
                                                                <StatusBadge variant="warning" size="sm">
                                                                    Modified
                                                                </StatusBadge>
                                                            </div>
                                                        ))}

                                                        {versionDiff.tasksReordered ? (
                                                            <div className="rounded-md border border-info/30 bg-info-muted/30 px-2.5 py-1.5 text-foreground">
                                                                Task execution order differs from snapshot v
                                                                {visibleDetail.version}.
                                                            </div>
                                                        ) : null}
                                                    </div>
                                                ) : null}
                                            </div>

                                            <div className="space-y-2 rounded-lg border border-border bg-card p-3.5">
                                                <h4 className="text-xs font-semibold text-foreground">
                                                    Tasks in v{visibleDetail.version} (
                                                    {visibleDetail.tasks.length})
                                                </h4>
                                                {visibleDetail.tasks.length === 0 ? (
                                                    <p className="text-xs text-muted-foreground">
                                                        No tasks in this snapshot.
                                                    </p>
                                                ) : (
                                                    <ul className="space-y-1.5">
                                                        {visibleDetail.tasks.map((task, idx) => (
                                                            <li
                                                                key={task.taskId}
                                                                className="flex items-center justify-between gap-2 rounded-md border border-border/60 bg-muted/25 px-2.5 py-1.5 text-xs"
                                                            >
                                                                <div className="flex min-w-0 items-center gap-2">
                                                                    <span className="font-mono text-[10px] text-muted-foreground">
                                                                        {idx + 1}.
                                                                    </span>
                                                                    <span className="truncate font-medium text-foreground">
                                                                        {resolveSnapshotTaskName(
                                                                            task,
                                                                            visibleDetail.layout,
                                                                        )}
                                                                    </span>
                                                                    <span className="font-mono text-[10px] text-muted-foreground">
                                                                        ({task.taskId})
                                                                    </span>
                                                                </div>
                                                                <span className="shrink-0 rounded bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
                                                                    {task.type}
                                                                </span>
                                                            </li>
                                                        ))}
                                                    </ul>
                                                )}
                                            </div>
                                        </div>
                                    ) : null}
                                </div>
                            </div>
                        )}
                    </TabsContent>

                    <TabsContent
                        value="audits"
                        className="mt-0 flex min-h-0 flex-1 flex-col overflow-hidden"
                    >
                        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-2.5 sm:px-6">
                            <div className="flex items-center gap-2">
                                <label
                                    htmlFor="studio-audit-action-filter"
                                    className="text-xs font-medium text-muted-foreground"
                                >
                                    Action
                                </label>
                                <select
                                    id="studio-audit-action-filter"
                                    data-testid="audit-action-filter"
                                    aria-label="Filter audit logs by action"
                                    value={auditActionFilter}
                                    onChange={(e) => {
                                        setAuditActionFilter(
                                            e.target.value as WorkflowAuditAction | '',
                                        );
                                        setAuditsPageNum(0);
                                    }}
                                    className="h-[var(--density-control-h-sm)] rounded-md border border-input bg-background px-2.5 text-xs text-foreground shadow-sm focus:outline-none focus:ring-1 focus:ring-ring"
                                >
                                    <option value="">All actions</option>
                                    {AUDIT_ACTION_OPTIONS.map((action) => (
                                        <option key={action} value={action}>
                                            {AUDIT_ACTION_LABELS[action]}
                                        </option>
                                    ))}
                                </select>
                            </div>

                            <div className="flex items-center gap-2">
                                {auditsPage ? (
                                    <span className="text-xs text-muted-foreground tabular-nums">
                                        {auditsPage.totalElements} event
                                        {auditsPage.totalElements === 1 ? '' : 's'}
                                    </span>
                                ) : null}
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="audits-refresh-btn"
                                    disabled={isLoadingAudits || !workflowId}
                                    onClick={() => {
                                        if (workflowId) {
                                            void fetchAudits(
                                                workflowId,
                                                auditsPageNum,
                                                auditActionFilter,
                                            );
                                        }
                                    }}
                                >
                                    <RefreshCw
                                        className={cn('h-3.5 w-3.5', isLoadingAudits && 'animate-spin')}
                                    />
                                    <span>Refresh</span>
                                </Button>
                            </div>
                        </div>

                        <div className="min-h-0 flex-1 overflow-y-auto p-4 scrollbar-thin sm:p-6">
                            {auditsError ? (
                                <ErrorBanner
                                    data-testid="audits-error-banner"
                                    message={auditsError}
                                    onRetry={
                                        workflowId
                                            ? () =>
                                                  void fetchAudits(
                                                      workflowId,
                                                      auditsPageNum,
                                                      auditActionFilter,
                                                  )
                                            : undefined
                                    }
                                />
                            ) : isLoadingAudits && audits.length === 0 ? (
                                <div className="space-y-3" data-testid="audits-list-loading">
                                    <Skeleton className="h-16 w-full" />
                                    <Skeleton className="h-16 w-full" />
                                    <Skeleton className="h-16 w-full" />
                                </div>
                            ) : audits.length === 0 ? (
                                <div data-testid="audits-empty-state">
                                    <EmptyState
                                        icon={ShieldCheck}
                                        title="No audit events found"
                                        description={
                                            auditActionFilter
                                                ? 'No audit events match the selected action filter.'
                                                : 'Audit events will appear here as this workflow is edited, published, or restored.'
                                        }
                                    />
                                </div>
                            ) : (
                                <div className="space-y-2.5">
                                    {audits.map((audit) => {
                                        const hasChanges = (audit.changes?.length ?? 0) > 0;
                                        const isExpanded = Boolean(expandedAuditIds[audit.id]);

                                        return (
                                            <div
                                                key={audit.id}
                                                data-testid={`audit-row-${audit.id}`}
                                                className="rounded-lg border border-border bg-card p-3.5"
                                            >
                                                <div className="flex flex-wrap items-start justify-between gap-2">
                                                    <div className="flex flex-wrap items-center gap-2">
                                                        <StatusBadge
                                                            variant={auditActionBadgeVariant(
                                                                audit.action,
                                                            )}
                                                            size="sm"
                                                        >
                                                            {AUDIT_ACTION_LABELS[audit.action] ??
                                                                audit.action}
                                                        </StatusBadge>
                                                        {audit.version != null ? (
                                                            <span className="rounded bg-muted px-1.5 py-0.5 font-mono text-[10px] font-medium text-foreground">
                                                                Draft v{audit.version}
                                                            </span>
                                                        ) : null}
                                                        {audit.publishedVersion != null ? (
                                                            <span className="rounded bg-success-muted px-1.5 py-0.5 font-mono text-[10px] font-medium text-success">
                                                                Live v{audit.publishedVersion}
                                                            </span>
                                                        ) : null}
                                                        {audit.restoredFromVersion != null ? (
                                                            <span className="rounded bg-info-muted px-1.5 py-0.5 font-mono text-[10px] font-medium text-info">
                                                                From v{audit.restoredFromVersion}
                                                            </span>
                                                        ) : null}
                                                    </div>

                                                    <span className="inline-flex items-center gap-1 text-[11px] text-muted-foreground tabular-nums">
                                                        <Clock className="h-3 w-3" aria-hidden />
                                                        {formatVersionTimestamp(audit.timestamp)}
                                                    </span>
                                                </div>

                                                <p className="mt-2 text-xs font-medium text-foreground">
                                                    {audit.summary}
                                                </p>

                                                <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground">
                                                    <span>
                                                        Actor:{' '}
                                                        <span className="font-medium text-foreground">
                                                            {audit.actorEmail ||
                                                                audit.actorUserId ||
                                                                'System'}
                                                        </span>
                                                    </span>

                                                    {hasChanges ? (
                                                        <button
                                                            type="button"
                                                            data-testid={`audit-diff-toggle-${audit.id}`}
                                                            onClick={() =>
                                                                toggleAuditExpanded(audit.id)
                                                            }
                                                            className="inline-flex items-center gap-1 text-[11px] font-medium text-primary hover:underline"
                                                        >
                                                            <span>
                                                                {isExpanded
                                                                    ? 'Hide changes'
                                                                    : `View ${audit.changes?.length} change${audit.changes?.length === 1 ? '' : 's'}`}
                                                            </span>
                                                            {isExpanded ? (
                                                                <ChevronUp className="h-3.5 w-3.5" />
                                                            ) : (
                                                                <ChevronDown className="h-3.5 w-3.5" />
                                                            )}
                                                        </button>
                                                    ) : null}
                                                </div>

                                                {hasChanges && isExpanded ? (
                                                    <div
                                                        data-testid={`audit-diff-panel-${audit.id}`}
                                                        className="mt-2.5 space-y-1 rounded-md border border-border/70 bg-muted/30 p-2.5 text-[11px]"
                                                    >
                                                        {audit.changes?.map((change, idx) => (
                                                            <div
                                                                key={`${change.field}-${idx}`}
                                                                className="flex flex-wrap items-baseline gap-2"
                                                            >
                                                                <span className="font-mono font-semibold text-foreground">
                                                                    {change.field}
                                                                </span>
                                                                <span className="rounded bg-muted px-1.5 py-0.5 text-[10px] uppercase text-muted-foreground">
                                                                    {change.changeType}
                                                                </span>
                                                                {change.detail ? (
                                                                    <span className="text-muted-foreground">
                                                                        {change.detail}
                                                                    </span>
                                                                ) : null}
                                                            </div>
                                                        ))}
                                                    </div>
                                                ) : null}
                                            </div>
                                        );
                                    })}
                                </div>
                            )}
                        </div>

                        <div className="flex items-center justify-between border-t border-border bg-muted/20 px-4 py-2.5 text-xs sm:px-6">
                            <span className="text-muted-foreground tabular-nums">
                                Page {auditsPageNum + 1} of {auditsTotalPages}
                            </span>
                            <div className="flex items-center gap-1.5">
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="audits-pagination-prev"
                                    disabled={auditsPageNum <= 0 || isLoadingAudits}
                                    onClick={() => setAuditsPageNum((p) => Math.max(0, p - 1))}
                                    className="h-7 px-2"
                                >
                                    <ChevronLeft className="h-3.5 w-3.5" />
                                    <span>Prev</span>
                                </Button>
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="audits-pagination-next"
                                    disabled={
                                        auditsPageNum + 1 >= auditsTotalPages || isLoadingAudits
                                    }
                                    onClick={() => setAuditsPageNum((p) => p + 1)}
                                    className="h-7 px-2"
                                >
                                    <span>Next</span>
                                    <ChevronRight className="h-3.5 w-3.5" />
                                </Button>
                            </div>
                        </div>
                    </TabsContent>
                </Tabs>
        </>
    );
}

export function VersionHistoryDrawer(props: VersionHistoryDrawerProps) {
    const [activeTab, setActiveTab] = useState<'versions' | 'audits'>('versions');

    return (
        <Sheet open={props.open} onOpenChange={props.onOpenChange}>
            <SheetContent
                data-testid="version-history-drawer"
                side="right"
                className="flex w-full flex-col gap-0 overflow-hidden p-0 sm:max-w-2xl md:max-w-3xl"
            >
                <VersionHistoryDrawerBody
                    key={props.workflowId ?? 'none'}
                    {...props}
                    activeTab={activeTab}
                    onTabChange={setActiveTab}
                />
            </SheetContent>
        </Sheet>
    );
}
