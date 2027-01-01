import type { WorkflowAuditQueryParams } from '@/api/workflowAuditApi';
import type {
    WorkflowAuditAction,
    WorkflowAuditLog,
    WorkflowDefinition,
} from '@/types/api';

export const AUDIT_PAGE_SIZE = 20;

export const AUDIT_ACTION_OPTIONS: WorkflowAuditAction[] = [
    'CREATED',
    'DRAFT_UPDATED',
    'PUBLISHED',
    'UNPUBLISHED',
    'VERSION_RESTORED',
    'INTEGRATION_ASSIGNED',
    'INTEGRATION_REMOVED',
    'DELETED',
];

export interface AuditFilterState {
    action: WorkflowAuditAction | '';
    workflowDefinitionId: string;
    actor: string;
    fromDate: string;
    toDate: string;
    page: number;
}

export const INITIAL_AUDIT_FILTERS: AuditFilterState = {
    action: '',
    workflowDefinitionId: '',
    actor: '',
    fromDate: '',
    toDate: '',
    page: 0,
};

export function applyAuditFilterPatch(
    prev: AuditFilterState,
    patch: Partial<Omit<AuditFilterState, 'page'>>,
): AuditFilterState {
    return {
        ...prev,
        ...patch,
        page: 0,
    };
}

const ISO_DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

export function toAuditFromInstant(dateValue: string): string | undefined {
    const trimmed = dateValue.trim();
    if (!ISO_DATE_PATTERN.test(trimmed)) return undefined;
    return `${trimmed}T00:00:00.000Z`;
}

export function toAuditToInstant(dateValue: string): string | undefined {
    const trimmed = dateValue.trim();
    if (!ISO_DATE_PATTERN.test(trimmed)) return undefined;
    return `${trimmed}T23:59:59.999Z`;
}

export function toAuditQueryParams(
    filters: AuditFilterState,
    size = AUDIT_PAGE_SIZE,
): WorkflowAuditQueryParams {
    const params: WorkflowAuditQueryParams = {
        page: filters.page,
        size,
    };
    if (filters.action) {
        params.action = filters.action;
    }
    const workflowId = filters.workflowDefinitionId.trim();
    if (workflowId) {
        params.workflowDefinitionId = workflowId;
    }
    const actor = filters.actor.trim();
    if (actor) {
        params.actor = actor;
    }
    const from = toAuditFromInstant(filters.fromDate);
    if (from) {
        params.from = from;
    }
    const to = toAuditToInstant(filters.toDate);
    if (to) {
        params.to = to;
    }
    return params;
}

export interface WorkflowFilterOption {
    id: string;
    label: string;
    removed: boolean;
}

export function buildWorkflowFilterOptions(
    workflows: WorkflowDefinition[],
    audits: WorkflowAuditLog[],
    selectedWorkflowId: string,
): WorkflowFilterOption[] {
    const activeById = new Map<string, WorkflowFilterOption>();
    for (const workflow of workflows) {
        const id = workflow.id?.trim();
        if (!id) continue;
        activeById.set(id, {
            id,
            label: workflow.name?.trim() || id,
            removed: false,
        });
    }

    const removedById = new Map<string, WorkflowFilterOption>();
    for (const audit of audits) {
        const id = audit.workflowDefinitionId?.trim();
        if (!id || activeById.has(id) || removedById.has(id)) continue;
        const name = audit.workflowName?.trim() || id;
        removedById.set(id, {
            id,
            label: `${name} (removed)`,
            removed: true,
        });
    }

    const trimmedSelected = selectedWorkflowId.trim();
    if (trimmedSelected && !activeById.has(trimmedSelected) && !removedById.has(trimmedSelected)) {
        removedById.set(trimmedSelected, {
            id: trimmedSelected,
            label: `${trimmedSelected} (removed)`,
            removed: true,
        });
    }

    const activeOptions = Array.from(activeById.values()).sort((a, b) =>
        a.label.localeCompare(b.label),
    );
    const removedOptions = Array.from(removedById.values()).sort((a, b) =>
        a.label.localeCompare(b.label),
    );

    return [...activeOptions, ...removedOptions];
}
