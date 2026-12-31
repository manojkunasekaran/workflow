import { useId, useState } from 'react';
import { AlertTriangle } from 'lucide-react';
import { Button } from '@/components/ui/button';
import type { WorkflowExecution, WorkflowTaskExecution } from '@/api/executionApi';
import { ExecutionStatusBadge } from '@/features/executions/ExecutionStatusBadge';
import { formatExecutionTimestamp } from '@/features/executions/lib/executionDisplay';
import { taskTypeLabel } from '@/features/workflow-studio/lib/taskDisplayName';

interface UnavailableExecutionSnapshotProps {
    execution: WorkflowExecution;
    taskExecutions: WorkflowTaskExecution[];
    taskRecordsUnavailable: boolean;
}

function recordedTime(timestamp?: string): string {
    if (!timestamp || Number.isNaN(Date.parse(timestamp))) return 'Not recorded';
    return formatExecutionTimestamp(timestamp) ?? 'Not recorded';
}

/** A historical run with missing definition remains inspectable without inventing its graph. */
export function UnavailableExecutionSnapshot({
    execution,
    taskExecutions,
    taskRecordsUnavailable,
}: UnavailableExecutionSnapshotProps) {
    const headingId = useId();
    const attemptsId = useId();
    const [page, setPage] = useState(0);
    const workflowId = execution.workflowDefinitionId || execution.workflowId;
    const attempts = taskExecutions.filter(attempt =>
        attempt && attempt.workflowExecutionId === execution.id && attempt.workflowDefinitionId === workflowId &&
        typeof attempt.id === 'string' && typeof attempt.taskDefinitionId === 'string' &&
        typeof attempt.taskType === 'string' && typeof attempt.status === 'string',
    );

    const pageSize = 50;
    const pageCount = Math.max(1, Math.ceil(attempts.length / pageSize));
    const visiblePage = Math.min(page, pageCount - 1);
    const visibleAttempts = attempts.slice(visiblePage * pageSize, (visiblePage + 1) * pageSize);

    return (
        <div className="min-h-0 min-w-0 flex-1 overflow-auto p-[var(--density-page-p)]">
            <section aria-labelledby={headingId} className="mx-auto max-w-3xl space-y-4 pb-4">
                <div
                    role="status"
                    data-testid="execution-version-fallback-banner"
                    className="flex items-start gap-3 rounded-lg border border-warning/30 bg-warning-muted/30 p-4"
                >
                    <AlertTriangle aria-hidden className="mt-0.5 h-5 w-5 shrink-0 text-warning" />
                    <div className="min-w-0 space-y-2">
                        <h2 id={headingId} className="text-base font-semibold text-foreground">
                            Pinned snapshot v{execution.workflowVersion} unavailable
                        </h2>
                        <p className="text-sm text-muted-foreground">
                            The historical graph cannot be verified. The current draft is not substituted.
                            Recorded facts are available below; use Retry snapshot to try loading the original version again.
                        </p>
                    </div>
                </div>

                <div className="rounded-lg border border-border bg-card p-4">
                    <h3 className="mb-3 text-sm font-semibold text-foreground">Recorded execution</h3>
                    <dl className="grid gap-3 text-sm sm:grid-cols-2">
                        <div className="min-w-0">
                            <dt className="text-xs text-muted-foreground">Run ID</dt>
                            <dd className="break-all font-mono text-xs text-foreground">{execution.id}</dd>
                        </div>
                        <div>
                            <dt className="mb-1 text-xs text-muted-foreground">Status</dt>
                            <dd><ExecutionStatusBadge status={execution.status} /></dd>
                        </div>
                        <div>
                            <dt className="text-xs text-muted-foreground">Started</dt>
                            <dd>{recordedTime(execution.startTime)}</dd>
                        </div>
                        <div>
                            <dt className="text-xs text-muted-foreground">Ended</dt>
                            <dd>{recordedTime(execution.endTime)}</dd>
                        </div>
                    </dl>
                </div>

                <section aria-labelledby={attemptsId} className="space-y-2 rounded-lg border border-border bg-card p-4">
                    <h3 id={attemptsId} className="text-sm font-semibold text-foreground">Recorded task attempts</h3>
                    <p className="text-xs text-muted-foreground">
                        These records describe only observed attempts, not all steps in the historical workflow.
                        Task configuration, actions and raw outputs are not shown in this limited view.
                    </p>
                    {taskRecordsUnavailable ? (
                        <p role="status" className="text-sm text-muted-foreground">Task records could not be loaded. Retry snapshot to reload the run.</p>
                    ) : (
                        <>
                            {attempts.length !== taskExecutions.length && (
                                <p role="status" className="text-sm text-muted-foreground">Some task records could not be matched to this run.</p>
                            )}
                            {attempts.length === 0 ? (
                                <p className="text-sm text-muted-foreground">No matching recorded task attempts.</p>
                            ) : (
                                <ul className="divide-y divide-border">
                                    {visibleAttempts.map(attempt => (
                                        <li key={attempt.id} className="space-y-2 py-3">
                                            <div className="flex flex-wrap items-center justify-between gap-2">
                                                <span className="min-w-0 break-words text-sm font-medium text-foreground">{taskTypeLabel(attempt.taskType)}</span>
                                                <ExecutionStatusBadge status={attempt.status} />
                                            </div>
                                            <dl className="grid gap-2 text-xs sm:grid-cols-2">
                                                <div className="min-w-0">
                                                    <dt className="text-muted-foreground">Step ID</dt>
                                                    <dd className="break-all font-mono">{attempt.taskDefinitionId}</dd>
                                                </div>
                                                <div className="min-w-0">
                                                    <dt className="text-muted-foreground">Attempt ID</dt>
                                                    <dd className="break-all font-mono">{attempt.id}</dd>
                                                </div>
                                                <div>
                                                    <dt className="text-muted-foreground">Started</dt>
                                                    <dd>{recordedTime(attempt.startTime)}</dd>
                                                </div>
                                                <div>
                                                    <dt className="text-muted-foreground">Ended</dt>
                                                    <dd>{recordedTime(attempt.endTime)}</dd>
                                                </div>
                                            </dl>
                                        </li>
                                    ))}
                                </ul>
                            )}
                            {pageCount > 1 && (
                                <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
                                    <span role="status" className="text-xs text-muted-foreground">Page {visiblePage + 1} of {pageCount} · {attempts.length} recorded attempts</span>
                                    <div className="flex gap-2">
                                        <Button variant="outline" size="sm" disabled={visiblePage === 0} onClick={() => setPage(visiblePage - 1)}>Previous</Button>
                                        <Button variant="outline" size="sm" disabled={visiblePage === pageCount - 1} onClick={() => setPage(visiblePage + 1)}>Next</Button>
                                    </div>
                                </div>
                            )}
                        </>
                    )}
                </section>
            </section>
        </div>
    );
}
