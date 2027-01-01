import { ArrowRight } from 'lucide-react';
import { useNavigate } from 'react-router-dom';
import type { WorkflowDefinition } from '@/types/api';
import { Button } from '@/components/ui/button';
import { cn } from '@/lib/utils';
import { Hint } from '@/components/ui/hint';
import { WorkflowStatusBadges } from './WorkflowStatusBadges';

interface WorkflowCardProps {
    workflow: WorkflowDefinition;
    onClick: () => void;
}

export function WorkflowCard({ workflow, onClick }: WorkflowCardProps) {
    const navigate = useNavigate();
    const id = workflow.id?.trim();
    const taskCount = workflow.tasks?.length ?? 0;

    const formatDate = (dateString?: string) => {
        if (!dateString) return '—';
        return new Date(dateString).toLocaleString();
    };

    return (
        <div
            data-testid={id ? `workflow-card-${id}` : undefined}
            role="button"
            tabIndex={0}
            onClick={onClick}
            onKeyDown={(event) => {
                if (
                    event.target === event.currentTarget &&
                    (event.key === 'Enter' || event.key === ' ')
                ) {
                    event.preventDefault();
                    onClick();
                }
            }}
            className="flex min-w-0 cursor-pointer flex-col justify-between rounded-lg border border-border bg-card p-4 shadow-sm outline-none transition-all hover:border-primary/50 hover:shadow-md focus-visible:ring-2 focus-visible:ring-ring"
        >
            <div className="min-w-0">
                <h3 className="break-words text-base font-bold leading-tight text-foreground">
                    {workflow.name}
                </h3>
                <WorkflowStatusBadges workflow={workflow} className="mt-2.5" />
                <p className="mt-2 line-clamp-2 text-sm text-muted-foreground">
                    {taskCount} {taskCount === 1 ? 'task' : 'tasks'} configured
                </p>
            </div>

            <div className="mt-4 flex items-center justify-between gap-2 border-t border-border pt-3">
                <div className="flex min-w-0 flex-col">
                    <span className="text-xs text-muted-foreground">
                        Tasks: {taskCount}
                    </span>
                    <span className="truncate text-[10px] text-muted-foreground">
                        Updated: {formatDate(workflow.updatedAt ?? workflow.createdAt)}
                    </span>
                </div>

                <Hint content={`Open ${workflow.name}`}>
                    <Button
                        type="button"
                        data-testid={id ? `open-workflow-btn-${id}` : undefined}
                        variant="ghost"
                        size="sm"
                        className={cn(
                            'shrink-0 text-muted-foreground',
                            'hover:bg-muted hover:text-foreground',
                        )}
                        onClick={(event) => {
                            event.stopPropagation();
                            if (workflow.id) {
                                navigate(`/workflows/${workflow.id}`);
                            }
                        }}
                        aria-label={`Open ${workflow.name}`}
                    >
                        <ArrowRight className="h-4 w-4" />
                    </Button>
                </Hint>
            </div>
        </div>
    );
}
