import { useEffect, useRef, useState } from 'react';
import { Loader2, UserCheck, AlertTriangle } from 'lucide-react';
import { executionApi } from '@/api/executionApi';
import type { WorkflowTaskExecution } from '@/api/executionApi';
import { Button } from '@/components/ui/button';
import { resolveHumanActions } from '@/features/executions/lib/humanTaskExecution';
import { recordFromUnknown } from '@/features/executions/lib/executionSummaryUtils';
import { useAuthStore } from '@/auth/authStore';
import type { WorkflowTask } from '@/types/api';
import { cn } from '@/lib/utils';

interface HumanTaskRespondFormProps {
    executionId: string;
    task: WorkflowTask;
    taskExecution: WorkflowTaskExecution;
    onSuccess: () => void;
}

export function HumanTaskRespondForm(props: HumanTaskRespondFormProps) {
    const me = useAuthStore((state) => state.me);
    const activeOrg = me?.activeOrganizationId;
    const actor = me?.userId;
    const membership = me?.organizations?.find((org) => org.id === activeOrg);
    // Remount on actor, tenant or exact attempt change; stale completions cannot refresh a new scope.
    return <ActionOnlyApproval key={JSON.stringify([actor, activeOrg, props.executionId, props.taskExecution.id])}
        {...props} actor={actor} member={membership?.role === 'MEMBER' || membership?.role === 'ORGANIZATION_ADMIN'} />;
}

function ActionOnlyApproval({ executionId, task, taskExecution, onSuccess, actor, member }:
    HumanTaskRespondFormProps & { actor: string | null | undefined; member: boolean }) {
    const [isSubmitting, setIsSubmitting] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [uncertain, setUncertain] = useState(false);
    const pending = useRef(false);
    const active = useRef(true);
    useEffect(() => {
        active.current = true;
        return () => { active.current = false; };
    }, []);

    const data = recordFromUnknown(taskExecution.executionData);
    const ready = data?.responsePolicyVersion === 1 && Array.isArray(data?.availableActions)
        && data.availableActions.length > 0 && data.availableActions.length <= 50;
    const assignedToActor = data?.assignee == null || data.assignee === actor;
    const allowed = Boolean(ready && actor && member && assignedToActor && taskExecution.status === 'PAUSED'
        && taskExecution.workflowExecutionId === executionId);
    const actions = ready ? resolveHumanActions(task, taskExecution) : [];
    const description = String(task.parameters?.description ?? '').trim();
    const title = String(task.parameters?.title ?? 'Action required').trim();

    const submit = async (actionId: string) => {
        if (!allowed || uncertain || pending.current || !actions.some((action) => action.id === actionId)) return;
        pending.current = true;
        try {
            setIsSubmitting(true);
            setError(null);
            await executionApi.respondToHumanTask(executionId, taskExecution.id, { actionId });
            if (active.current) onSuccess();
        } catch {
            if (active.current) {
                setUncertain(true);
                setError('Response could not be confirmed. Close and refresh the execution before trying again.');
            }
        } finally {
            pending.current = false;
            if (active.current) setIsSubmitting(false);
        }
    };

    return (
        <div data-testid="human-task-respond-form" className="overflow-hidden rounded-lg border border-warning/30 bg-warning-muted/60">
            <div className="flex items-center gap-2.5 border-b border-warning/30 bg-warning-muted px-3 py-2.5">
                <AlertTriangle aria-hidden className="h-4 w-4 shrink-0 text-warning" />
                <div className="min-w-0">
                    <p className="text-xs font-semibold text-warning">Action required · {title}</p>
                    <p className="text-[11px] text-warning/80">This step is waiting for a human decision.</p>
                </div>
            </div>
            <div className="space-y-3 p-3">
                {description ? <p className="text-xs text-warning/90">{description}</p> : null}
                <p className="flex items-center gap-1.5 text-sm text-foreground">
                    <UserCheck aria-hidden className="h-4 w-4 shrink-0" />
                    Your signed-in account is recorded as the responder.
                </p>
                {!ready ? (
                    <p role="status" className="text-sm text-muted-foreground">
                        This approval has no supported action-only response policy. An administrator must reconcile it.
                    </p>
                ) : !allowed ? (
                    <p role="status" className="text-sm text-muted-foreground">
                        You must be the assigned organization member, or an eligible member for an unassigned approval.
                    </p>
                ) : (
                    <div className="flex flex-wrap gap-2">
                        {actions.map((action) => {
                            const isRejected = action.outcome === 'REJECTED';
                            return <Button data-testid={`human-task-action-btn-${action.id}`} key={action.id}
                                type="button" size="sm" disabled={isSubmitting || uncertain}
                                variant={isRejected ? 'outline' : 'default'}
                                className={cn('min-h-11 text-sm', isRejected && 'border-danger/30 text-destructive hover:bg-danger-muted')}
                                onClick={() => void submit(action.id)}>
                                {isSubmitting ? <Loader2 aria-hidden className="h-3 w-3 animate-spin" /> : null}
                                {action.label || action.id}
                            </Button>;
                        })}
                    </div>
                )}
                {error ? <p role="alert" data-testid="human-task-error-msg" className="text-sm text-destructive">{error}</p> : null}
            </div>
        </div>
    );
}
