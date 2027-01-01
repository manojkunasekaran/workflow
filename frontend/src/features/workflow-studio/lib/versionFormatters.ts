import type { WorkflowAuditAction, WorkflowVersionSnapshotType } from '@/types/api';

export const CHANGE_NOTE_MAX_LENGTH = 500;

export function formatVersionTimestamp(ts?: string | null): string {
    if (!ts) return '—';
    const date = new Date(ts);
    if (Number.isNaN(date.getTime())) return '—';
    return date.toLocaleString(undefined, {
        month: 'short',
        day: 'numeric',
        year: 'numeric',
        hour: 'numeric',
        minute: '2-digit',
    });
}

export function snapshotTypeLabel(snapshotType: WorkflowVersionSnapshotType): string {
    return snapshotType === 'PRE_RESTORE_BACKUP' ? 'Backup' : 'Published';
}

export function snapshotTypeBadgeVariant(
    snapshotType: WorkflowVersionSnapshotType,
): 'success' | 'info' {
    return snapshotType === 'PRE_RESTORE_BACKUP' ? 'info' : 'success';
}

export const AUDIT_ACTION_LABELS: Record<WorkflowAuditAction, string> = {
    CREATED: 'Created',
    DRAFT_UPDATED: 'Draft updated',
    PUBLISHED: 'Published',
    UNPUBLISHED: 'Unpublished',
    VERSION_RESTORED: 'Version restored',
    INTEGRATION_ASSIGNED: 'Integration assigned',
    INTEGRATION_REMOVED: 'Integration removed',
    DELETED: 'Deleted',
};

export function auditActionBadgeVariant(
    action: WorkflowAuditAction,
): 'success' | 'warning' | 'info' | 'danger' | 'neutral' {
    switch (action) {
        case 'PUBLISHED':
        case 'CREATED':
            return 'success';
        case 'VERSION_RESTORED':
        case 'INTEGRATION_ASSIGNED':
            return 'info';
        case 'UNPUBLISHED':
        case 'INTEGRATION_REMOVED':
            return 'warning';
        case 'DELETED':
            return 'danger';
        case 'DRAFT_UPDATED':
        default:
            return 'neutral';
    }
}
