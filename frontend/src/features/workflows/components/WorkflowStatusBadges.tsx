import { StatusBadge } from '@/components/ui/status-badge';
import { cn } from '@/lib/utils';
import type { WorkflowDefinition, WorkflowStatus } from '@/types/api';

interface WorkflowStatusBadgesProps {
    workflow: WorkflowDefinition;
    className?: string;
}

export function WorkflowStatusBadges({ workflow, className }: WorkflowStatusBadgesProps) {
    const effectiveStatus: WorkflowStatus =
        workflow.status ?? (workflow.publishedVersion != null ? 'PUBLISHED' : 'DRAFT');
    const isPublishedLive = effectiveStatus === 'PUBLISHED' && workflow.publishedVersion != null;
    const showUnpublishedIndicator = isPublishedLive && Boolean(workflow.hasUnpublishedChanges);
    const id = workflow.id?.trim();

    return (
        <div className={cn('flex flex-wrap items-center gap-1.5', className)}>
            <StatusBadge
                size="sm"
                variant={isPublishedLive ? 'success' : 'neutral'}
                data-testid={id ? `workflow-status-badge-${id}` : undefined}
                className="shrink-0"
            >
                {isPublishedLive ? 'Published' : 'Draft'}
            </StatusBadge>
            {isPublishedLive ? (
                <StatusBadge
                    size="sm"
                    variant="info"
                    data-testid={id ? `workflow-version-badge-${id}` : undefined}
                    className="shrink-0 font-mono normal-case tabular-nums"
                >
                    {`v${workflow.publishedVersion}`}
                </StatusBadge>
            ) : null}
            {showUnpublishedIndicator ? (
                <StatusBadge
                    size="sm"
                    variant="warning"
                    data-testid={id ? `workflow-unpublished-indicator-${id}` : undefined}
                    className="shrink-0"
                >
                    Unpublished changes
                </StatusBadge>
            ) : null}
        </div>
    );
}
