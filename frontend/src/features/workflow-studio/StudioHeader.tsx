import { useSyncExternalStore } from 'react';
import {
    ArchiveRestore,
    ArrowLeft,
    BarChart3,
    ClipboardList,
    ExternalLink,
    History,
    MoreVertical,
    Play,
    Puzzle,
    UploadCloud,
} from 'lucide-react';
import { Link } from 'react-router-dom';
import type { WorkflowStatus } from '@/types/api';
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuItem,
    DropdownMenuSeparator,
    DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { Hint } from '@/components/ui/hint';
import { PageHeader } from '@/layouts/PageHeader';
import { Button } from '@/components/ui/button';
import { AiProposalValidationEntry } from '@/features/workflow/components/ai-proposal/AiProposalValidationEntry';
import { StatusBadge } from '@/components/ui/status-badge';
import { cn } from '@/lib/utils';
import {
    STUDIO_GHOST_ICON_BUTTON_CLASS,
    STUDIO_INPUT_FOCUS_CLASS,
    STUDIO_OUTLINE_BUTTON_CLASS,
} from '@/features/workflow-studio/constants/studioUi';

function subscribeCompactViewport(callback: () => void) {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
        return () => {};
    }
    const mql = window.matchMedia('(max-width: 639px)');
    mql.addEventListener('change', callback);
    return () => mql.removeEventListener('change', callback);
}

function getCompactViewportSnapshot() {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
        return false;
    }
    return window.matchMedia('(max-width: 639px)').matches;
}

interface StudioHeaderProps {
    workflowId?: string | null;
    workflowName: string;
    onWorkflowNameChange: (name: string) => void;
    isDirty: boolean;
    isSaving: boolean;
    isRunning: boolean;
    status?: WorkflowStatus;
    publishedVersion?: number | null;
    proposalDraftVersion?: number;
    hasUnpublishedChanges?: boolean;
    isPublishing?: boolean;
    isUnpublishing?: boolean;
    isRestoring?: boolean;
    lastExecutionId?: string | null;
    onSave: () => void;
    onPublish?: () => void;
    onUnpublish?: () => void;
    onOpenHistory?: () => void;
    onRun: () => void;
    onBack: () => void;
    onAssignIntegration: () => void;
    onViewUseCaseInsights?: () => void;
    hasIntegration?: boolean;
    onOpenFormSubmissions?: () => void;
    showFormSubmissions?: boolean;
}

export function StudioHeader({
    workflowId,
    workflowName,
    onWorkflowNameChange,
    isDirty,
    isSaving,
    isRunning,
    status,
    publishedVersion,
    proposalDraftVersion,
    hasUnpublishedChanges = false,
    isPublishing = false,
    isUnpublishing = false,
    isRestoring = false,
    lastExecutionId,
    onSave,
    onPublish,
    onUnpublish,
    onOpenHistory,
    onRun,
    onBack,
    onAssignIntegration,
    onViewUseCaseInsights,
    hasIntegration,
    onOpenFormSubmissions,
    showFormSubmissions,
}: StudioHeaderProps) {
    const isCompactViewport = useSyncExternalStore(
        subscribeCompactViewport,
        getCompactViewportSnapshot,
        () => false,
    );
    const effectiveStatus: WorkflowStatus =
        status ?? (publishedVersion != null ? 'PUBLISHED' : 'DRAFT');
    const isPublishedLive = effectiveStatus === 'PUBLISHED' && publishedVersion != null;
    const hasPersistedWorkflow = Boolean(workflowId);
    const isBusy = isSaving || isRunning || isPublishing || isUnpublishing || isRestoring;
    const publishDisabled =
        isBusy ||
        (effectiveStatus === 'PUBLISHED' && !hasUnpublishedChanges && !isDirty);

    const titleContent = (
        <div className="flex min-w-0 items-center gap-1 sm:gap-2">
            <Button
                type="button"
                variant="ghost"
                size="icon"
                data-testid="back-to-workflows-btn"
                className={cn('h-7 w-7 shrink-0 sm:h-8 sm:w-8', STUDIO_GHOST_ICON_BUTTON_CLASS)}
                onClick={onBack}
                aria-label="Back to workflows"
            >
                <ArrowLeft className="h-4 w-4" />
            </Button>
            <div className="flex min-w-0 flex-1 flex-wrap items-center gap-x-1.5 gap-y-1 sm:flex-nowrap sm:gap-2">
                <input
                    data-testid="workflow-name-input"
                    value={workflowName}
                    onChange={(e) => onWorkflowNameChange(e.target.value)}
                    placeholder="Workflow name"
                    size={Math.min(Math.max(workflowName.length || 15, 10), 40)}
                    className={cn(
                        'min-w-[5.5rem] flex-1 rounded-md border border-transparent bg-transparent px-1.5 py-0.5 sm:w-auto sm:flex-none sm:min-w-[10ch] sm:max-w-[22rem] sm:px-2.5 sm:py-1.5',
                        'text-xs font-semibold text-foreground outline-none transition-colors sm:text-sm sm:[field-sizing:content]',
                        'placeholder:font-normal placeholder:text-muted-foreground',
                        'hover:border-border hover:bg-muted/45',
                        STUDIO_INPUT_FOCUS_CLASS,
                    )}
                    aria-label="Workflow name"
                />
                <div className="flex min-w-0 flex-wrap items-center gap-1 sm:flex-nowrap sm:gap-1.5">
                    <StatusBadge
                        data-testid="workflow-status-badge"
                        variant={isPublishedLive ? 'success' : 'neutral'}
                        size="sm"
                        className="shrink-0"
                    >
                        {isPublishedLive ? `Published v${publishedVersion}` : 'Draft'}
                    </StatusBadge>
                    {effectiveStatus === 'PUBLISHED' && hasUnpublishedChanges ? (
                        <StatusBadge
                            data-testid="unpublished-changes-indicator"
                            variant="warning"
                            size="sm"
                            className="shrink-0"
                        >
                            Unpublished<span className="hidden sm:inline"> changes</span>
                        </StatusBadge>
                    ) : null}
                    {isDirty ? (
                        <span
                            data-testid="unsaved-badge"
                            className="shrink-0 rounded-md border border-border/70 bg-muted/60 px-1.5 py-0.5 text-[10px] font-medium uppercase tracking-wide text-muted-foreground sm:px-2 sm:py-1"
                        >
                            Unsaved
                        </span>
                    ) : null}
                </div>
            </div>
        </div>
    );

    const actionsContent = (
        <div
            className={cn(
                'flex flex-wrap items-center justify-end gap-1 sm:flex-nowrap sm:gap-2',
                isCompactViewport ? 'w-full' : '',
            )}
        >
            <Button
                data-testid="save-workflow-btn"
                variant="secondary"
                size="sm"
                onClick={onSave}
                disabled={isBusy || !isDirty}
                className="h-6 px-2 text-[11px] sm:h-[var(--density-control-h-sm)] sm:px-3 sm:text-xs"
            >
                {isSaving ? 'Saving...' : 'Save'}
            </Button>
            {onPublish ? (
                <Button
                    data-testid="publish-workflow-btn"
                    variant="outline"
                    size="sm"
                    onClick={onPublish}
                    disabled={publishDisabled}
                    className={cn(
                        STUDIO_OUTLINE_BUTTON_CLASS,
                        'h-6 gap-1 px-2 text-[11px] sm:h-[var(--density-control-h-sm)] sm:gap-2 sm:px-3 sm:text-xs',
                    )}
                >
                    <UploadCloud className="h-3.5 w-3.5 sm:h-4 sm:w-4" />
                    <span>
                        {isPublishing ? (
                            'Publishing...'
                        ) : effectiveStatus === 'PUBLISHED' && (hasUnpublishedChanges || isDirty) ? (
                            <>
                                Publish<span className="hidden sm:inline"> changes</span>
                            </>
                        ) : (
                            'Publish'
                        )}
                    </span>
                </Button>
            ) : null}
            <Button
                data-testid="run-workflow-btn"
                size="sm"
                onClick={onRun}
                disabled={isBusy}
                className="h-6 gap-1 px-2 text-[11px] sm:h-[var(--density-control-h-sm)] sm:gap-2 sm:px-3 sm:text-xs"
            >
                <Play className="h-3.5 w-3.5 fill-current sm:h-4 sm:w-4" />
                <span>
                    {isRunning ? (
                        'Running...'
                    ) : (
                        <>
                            Run<span className="hidden sm:inline"> Workflow</span>
                        </>
                    )}
                </span>
            </Button>
            {workflowId && effectiveStatus === 'DRAFT' && publishedVersion == null
                && proposalDraftVersion != null && !isDirty && !isBusy ? (
                    <AiProposalValidationEntry workflowId={workflowId} draftVersion={proposalDraftVersion} />
                ) : null}
            {showFormSubmissions && onOpenFormSubmissions ? (
                <Button
                    data-testid="form-submissions-btn"
                    variant="outline"
                    size="sm"
                    aria-label="Submissions"
                    onClick={onOpenFormSubmissions}
                    className={cn(
                        STUDIO_OUTLINE_BUTTON_CLASS,
                        'h-6 gap-1 px-1.5 text-[11px] sm:h-[var(--density-control-h-sm)] sm:gap-2 sm:px-3 sm:text-xs',
                    )}
                >
                    <ClipboardList className="h-3.5 w-3.5 sm:h-4 sm:w-4" />
                    <span className="hidden sm:inline">Submissions</span>
                </Button>
            ) : null}
            {lastExecutionId ? (
                <Button
                    data-testid="view-execution-link"
                    variant="outline"
                    size="sm"
                    aria-label="View execution"
                    asChild
                    className={cn(
                        STUDIO_OUTLINE_BUTTON_CLASS,
                        'h-6 gap-1 px-1.5 text-[11px] sm:h-[var(--density-control-h-sm)] sm:gap-2 sm:px-3 sm:text-xs',
                    )}
                >
                    <Link to={`/executions/${lastExecutionId}`}>
                        <ExternalLink className="h-3.5 w-3.5 sm:h-4 sm:w-4" />
                        <span className="hidden sm:inline">View execution</span>
                    </Link>
                </Button>
            ) : null}
            <Hint
                content={
                    hasPersistedWorkflow
                        ? 'Version history & audit log'
                        : 'Save workflow first to view version history'
                }
            >
                <span className="inline-flex">
                    <Button
                        type="button"
                        variant="ghost"
                        size="icon"
                        data-testid="version-history-btn"
                        aria-label="Version history"
                        className={cn('h-6 w-6 sm:h-8 sm:w-8', STUDIO_GHOST_ICON_BUTTON_CLASS)}
                        disabled={!hasPersistedWorkflow || isBusy}
                        onClick={onOpenHistory}
                    >
                        <History className="h-3.5 w-3.5 sm:h-4 sm:w-4" />
                    </Button>
                </span>
            </Hint>
            <DropdownMenu>
                <DropdownMenuTrigger asChild>
                    <Button
                        type="button"
                        variant="ghost"
                        size="icon"
                        data-testid="studio-more-actions-btn"
                        aria-label="More workflow actions"
                        className={cn('h-6 w-6 sm:h-8 sm:w-8', STUDIO_GHOST_ICON_BUTTON_CLASS)}
                    >
                        <MoreVertical className="h-3.5 w-3.5 sm:h-4 sm:w-4" />
                    </Button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="end">
                    {hasIntegration && onViewUseCaseInsights ? (
                        <DropdownMenuItem
                            data-testid="view-use-case-insights-menu-item"
                            onClick={onViewUseCaseInsights}
                        >
                            <BarChart3 className="mr-2 h-4 w-4" />
                            <span>View use case insights</span>
                        </DropdownMenuItem>
                    ) : null}
                    <DropdownMenuItem onClick={onAssignIntegration}>
                        <Puzzle className="mr-2 h-4 w-4" />
                        <span>
                            {hasIntegration
                                ? 'Edit Integration Assignment'
                                : 'Assign to Integration'}
                        </span>
                    </DropdownMenuItem>
                    {effectiveStatus === 'PUBLISHED' && hasPersistedWorkflow && onUnpublish ? (
                        <>
                            <DropdownMenuSeparator />
                            <DropdownMenuItem
                                data-testid="unpublish-workflow-menu-item"
                                disabled={isBusy}
                                onSelect={() => {
                                    if (!isBusy) onUnpublish();
                                }}
                                className="text-warning focus:text-warning"
                            >
                                <ArchiveRestore className="mr-2 h-4 w-4" />
                                <span>Unpublish workflow</span>
                            </DropdownMenuItem>
                        </>
                    ) : null}
                </DropdownMenuContent>
            </DropdownMenu>
        </div>
    );

    if (isCompactViewport) {
        return (
            <header className="sticky top-0 z-10 flex min-h-[var(--density-header-h)] shrink-0 flex-col gap-1.5 border-b border-border bg-background/80 px-3 py-1.5 backdrop-blur-md">
                <div className="min-w-0 w-full">{titleContent}</div>
                <div className="w-full">{actionsContent}</div>
            </header>
        );
    }

    return (
        <PageHeader
            hideOrgBreadcrumb={false}
            title={titleContent}
            actions={actionsContent}
        />
    );
}
