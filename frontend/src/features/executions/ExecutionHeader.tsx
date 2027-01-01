import { Link } from 'react-router-dom';
import { ArrowLeft, RefreshCw, ExternalLink } from 'lucide-react';
import { PageHeader } from '@/layouts/PageHeader';
import { Button } from '@/components/ui/button';
import { StatusBadge } from '@/components/ui/status-badge';
import { ExecutionStatusBadge } from '@/features/executions/ExecutionStatusBadge';
import { formatExecutionDuration, formatExecutionTimestamp } from '@/features/executions/lib/executionDisplay';
import type { WorkflowExecution } from '@/api/executionApi';
import type { WorkflowDefinition } from '@/types/api';
import {
    Tooltip,
    TooltipContent,
    TooltipProvider,
    TooltipTrigger,
} from '@/components/ui/tooltip';
import { cn } from '@/lib/utils';

interface ExecutionHeaderProps {
    execution: WorkflowExecution;
    definition: WorkflowDefinition | null;
    onRefresh: () => void;
    isRefreshing?: boolean;
    onBack?: () => void;
    embedded?: boolean;
}

export function ExecutionHeader({
    execution,
    definition,
    onRefresh,
    isRefreshing = false,
    onBack,
    embedded = false,
}: ExecutionHeaderProps) {
    const snapshotUnavailable = definition === null;
    const duration = formatExecutionDuration(execution.startTime, execution.endTime);
    const isRunning = ['RUNNING', 'QUEUED'].includes(execution.status.toUpperCase());
    const workflowDefId = execution.workflowDefinitionId || execution.workflowId;

    const formatTs = formatExecutionTimestamp;

    const started = formatTs(execution.startTime);
    const ended = formatTs(execution.endTime);

    return (
        <PageHeader
            title={
                <div className="flex min-w-0 items-center gap-2">
                    {!embedded && onBack && (
                        <Button
                            type="button"
                            variant="ghost"
                            size="icon"
                            data-testid="execution-header-back-btn"
                            className="h-8 w-8 shrink-0 text-muted-foreground hover:bg-muted hover:text-foreground"
                            onClick={onBack}
                            aria-label="Back"
                        >
                            <ArrowLeft className="h-4 w-4" />
                        </Button>
                    )}
                    <div className="flex min-w-0 flex-col gap-0.5">
                        <div className="flex flex-wrap items-center gap-2">
                            <h1 data-testid="execution-header-title" className="text-sm font-semibold">
                                {embedded ? 'Execution inspect' : 'Execution'}
                            </h1>
                            <ExecutionStatusBadge status={execution.status} size="md" />

                            {execution.workflowVersion != null ? (
                                <TooltipProvider delayDuration={200}>
                                    <Tooltip>
                                        <TooltipTrigger asChild>
                                            <StatusBadge
                                                data-testid="execution-workflow-version-badge"
                                                variant={snapshotUnavailable ? 'warning' : 'info'}
                                                size="md"
                                                className="shrink-0 cursor-help font-mono normal-case tabular-nums"
                                            >
                                                {`v${execution.workflowVersion}`}
                                            </StatusBadge>
                                        </TooltipTrigger>
                                        <TooltipContent side="bottom">
                                            {snapshotUnavailable
                                                ? `Pinned version v${execution.workflowVersion} snapshot unavailable; graph not shown.`
                                                : `Executed against pinned workflow version v${execution.workflowVersion}.`}
                                        </TooltipContent>
                                    </Tooltip>
                                </TooltipProvider>
                            ) : (
                                <StatusBadge
                                    data-testid="execution-draft-badge"
                                    variant="neutral"
                                    size="md"
                                    className="shrink-0"
                                >
                                    Draft
                                </StatusBadge>
                            )}

                            {/* Duration with start/end tooltip */}
                            {isRunning ? (
                                <span className="text-xs text-muted-foreground">Running…</span>
                            ) : (
                                <TooltipProvider delayDuration={200}>
                                    <Tooltip>
                                        <TooltipTrigger asChild>
                                            <span className="cursor-help text-xs text-muted-foreground underline decoration-dotted underline-offset-2">
                                                {duration}
                                            </span>
                                        </TooltipTrigger>
                                        <TooltipContent side="bottom" className="text-left">
                                            <div className="space-y-0.5">
                                                {started && (
                                                    <p><span className="opacity-60">Started </span>{started}</p>
                                                )}
                                                {ended && (
                                                    <p><span className="opacity-60">Ended </span>{ended}</p>
                                                )}
                                            </div>
                                        </TooltipContent>
                                    </Tooltip>
                                </TooltipProvider>
                            )}
                        </div>
                    </div>
                </div>
            }
            actions={
                <div className="flex flex-wrap items-center gap-2">
                    <Button
                        variant="outline"
                        size="sm"
                        data-testid="execution-header-refresh-btn"
                        onClick={onRefresh}
                        disabled={isRefreshing}
                        className="min-h-11 focus-visible:ring-2 focus-visible:ring-offset-2 focus-visible:ring-offset-background"
                    >
                        <RefreshCw aria-hidden className={cn('h-4 w-4', isRefreshing && 'animate-spin')} />
                        {snapshotUnavailable ? 'Retry snapshot' : 'Refresh'}
                    </Button>

                    {definition && (
                        <TooltipProvider>
                            <Tooltip>
                                <TooltipTrigger asChild>
                                    <Button variant="outline" size="sm" asChild>
                                        <Link data-testid="open-workflow-definition-link" to={`/workflows/${workflowDefId}`}>
                                            <ExternalLink className="h-4 w-4" />
                                            <span className="max-w-[140px] truncate">{definition.name}</span>
                                        </Link>
                                    </Button>
                                </TooltipTrigger>
                                <TooltipContent side="bottom">Open current workflow</TooltipContent>
                            </Tooltip>
                        </TooltipProvider>
                    )}
                </div>
            }
        />
    );
}
