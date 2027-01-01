import type {
    NodePosition,
    TriggerConfig,
    WorkflowDefinition,
    WorkflowTask,
    WorkflowVersionDetail,
} from '@/types/api';

const MASKED_SECRET_PATTERN = /^[•*]+$/;

function normalizeTriggerForDiff(trigger?: TriggerConfig | null): TriggerConfig | null {
    if (!trigger) return null;
    const inbound = trigger.webhook?.inbound;
    if (!inbound || typeof inbound.secret !== 'string') {
        return trigger;
    }
    const trimmed = inbound.secret.trim();
    if (trimmed.length > 0 && !MASKED_SECRET_PATTERN.test(trimmed)) {
        return trigger;
    }
    const restInbound = { ...inbound };
    delete restInbound.secret;
    return {
        ...trigger,
        webhook: {
            ...trigger.webhook,
            inbound: restInbound,
        },
    };
}

export interface MetadataDiffItem {
    field: 'name' | 'trigger' | 'integration' | 'inputs' | 'variables';
    label: string;
    snapshotValue: string;
    draftValue: string;
}

export interface TaskDiffSummary {
    taskId: string;
    type: string;
    displayName: string;
}

export interface ModifiedTaskDiffSummary extends TaskDiffSummary {
    changedFields: string[];
}

export interface WorkflowVersionDiff {
    hasChanges: boolean;
    draftAvailable: boolean;
    metadataChanges: MetadataDiffItem[];
    tasksAdded: TaskDiffSummary[];
    tasksRemoved: TaskDiffSummary[];
    tasksModified: ModifiedTaskDiffSummary[];
    tasksReordered: boolean;
}

function stableSerialize(value: unknown): string {
    if (value === null || value === undefined) return 'null';
    if (typeof value !== 'object') return JSON.stringify(value);
    if (Array.isArray(value)) {
        return `[${value.map((item) => stableSerialize(item)).join(',')}]`;
    }
    const entries = Object.entries(value as Record<string, unknown>)
        .filter(([, v]) => v !== undefined)
        .sort(([a], [b]) => a.localeCompare(b));
    return `{${entries.map(([k, v]) => `${JSON.stringify(k)}:${stableSerialize(v)}`).join(',')}}`;
}

export function resolveSnapshotTaskName(
    task: WorkflowTask,
    layout?: Record<string, NodePosition> | null,
): string {
    const layoutName = layout?.[task.taskId]?.displayName?.trim();
    if (layoutName) return layoutName;
    const paramName = typeof task.parameters?.displayName === 'string'
        ? task.parameters.displayName.trim()
        : '';
    if (paramName) return paramName;
    return task.taskId;
}

function formatTriggerLabel(
    triggerType?: string | null,
    hasConfig?: boolean,
): string {
    if (!triggerType || triggerType === 'MANUAL') {
        return hasConfig ? 'MANUAL' : 'Manual (default)';
    }
    return triggerType;
}

export function computeWorkflowVersionDiff(
    snapshot: WorkflowVersionDetail,
    draft?: WorkflowDefinition | null,
): WorkflowVersionDiff {
    if (!draft) {
        return {
            hasChanges: false,
            draftAvailable: false,
            metadataChanges: [],
            tasksAdded: [],
            tasksRemoved: [],
            tasksModified: [],
            tasksReordered: false,
        };
    }

    const metadataChanges: MetadataDiffItem[] = [];

    if ((snapshot.name ?? '') !== (draft.name ?? '')) {
        metadataChanges.push({
            field: 'name',
            label: 'Workflow name',
            snapshotValue: snapshot.name || 'Untitled',
            draftValue: draft.name || 'Untitled',
        });
    }

    const snapshotTriggerType = snapshot.trigger?.type ?? snapshot.triggerType ?? 'MANUAL';
    const draftTriggerType = draft.trigger?.type ?? 'MANUAL';
    const normalizedSnapshotTrigger = normalizeTriggerForDiff(snapshot.trigger);
    const normalizedDraftTrigger = normalizeTriggerForDiff(draft.trigger);
    if (
        snapshotTriggerType !== draftTriggerType ||
        stableSerialize(normalizedSnapshotTrigger) !== stableSerialize(normalizedDraftTrigger)
    ) {
        metadataChanges.push({
            field: 'trigger',
            label: 'Trigger configuration',
            snapshotValue: formatTriggerLabel(snapshotTriggerType, Boolean(snapshot.trigger)),
            draftValue: formatTriggerLabel(draftTriggerType, Boolean(draft.trigger)),
        });
    }

    const snapshotIntegration = snapshot.integrationId ?? '';
    const draftIntegration = draft.integrationId ?? '';
    const snapshotUseCase = snapshot.useCaseTitle ?? '';
    const draftUseCase = draft.useCaseTitle ?? '';
    if (snapshotIntegration !== draftIntegration || snapshotUseCase !== draftUseCase) {
        metadataChanges.push({
            field: 'integration',
            label: 'Integration assignment',
            snapshotValue: snapshotIntegration
                ? snapshotUseCase || snapshotIntegration
                : 'Unassigned',
            draftValue: draftIntegration
                ? draftUseCase || draftIntegration
                : 'Unassigned',
        });
    }

    const snapshotInputs = snapshot.inputs ?? [];
    const draftInputs = draft.inputs ?? [];
    if (stableSerialize(snapshotInputs) !== stableSerialize(draftInputs)) {
        metadataChanges.push({
            field: 'inputs',
            label: 'Workflow inputs',
            snapshotValue: `${snapshotInputs.length} input${snapshotInputs.length === 1 ? '' : 's'}`,
            draftValue: `${draftInputs.length} input${draftInputs.length === 1 ? '' : 's'}`,
        });
    }

    const snapshotVars = snapshot.variables ?? {};
    const draftVars = draft.variables ?? {};
    if (stableSerialize(snapshotVars) !== stableSerialize(draftVars)) {
        const snapshotVarCount = Object.keys(snapshotVars).length;
        const draftVarCount = Object.keys(draftVars).length;
        metadataChanges.push({
            field: 'variables',
            label: 'Workflow variables',
            snapshotValue: `${snapshotVarCount} variable${snapshotVarCount === 1 ? '' : 's'}`,
            draftValue: `${draftVarCount} variable${draftVarCount === 1 ? '' : 's'}`,
        });
    }

    const snapshotTasks = snapshot.tasks ?? [];
    const draftTasks = draft.tasks ?? [];
    const snapshotMap = new Map(snapshotTasks.map((t) => [t.taskId, t]));
    const draftMap = new Map(draftTasks.map((t) => [t.taskId, t]));

    const tasksAdded: TaskDiffSummary[] = [];
    const tasksRemoved: TaskDiffSummary[] = [];
    const tasksModified: ModifiedTaskDiffSummary[] = [];

    for (const draftTask of draftTasks) {
        if (!snapshotMap.has(draftTask.taskId)) {
            tasksAdded.push({
                taskId: draftTask.taskId,
                type: draftTask.type,
                displayName: resolveSnapshotTaskName(draftTask, draft.layout),
            });
        }
    }

    for (const snapTask of snapshotTasks) {
        const draftTask = draftMap.get(snapTask.taskId);
        if (!draftTask) {
            tasksRemoved.push({
                taskId: snapTask.taskId,
                type: snapTask.type,
                displayName: resolveSnapshotTaskName(snapTask, snapshot.layout),
            });
            continue;
        }

        const changedFields: string[] = [];
        if (snapTask.type !== draftTask.type) {
            changedFields.push('type');
        }
        const snapName = resolveSnapshotTaskName(snapTask, snapshot.layout);
        const draftName = resolveSnapshotTaskName(draftTask, draft.layout);
        if (snapName !== draftName) {
            changedFields.push('name');
        }
        if ((snapTask.nextTaskId ?? '') !== (draftTask.nextTaskId ?? '')) {
            changedFields.push('routing');
        }
        if (Boolean(snapTask.isTool) !== Boolean(draftTask.isTool)) {
            changedFields.push('tool role');
        }
        if (stableSerialize(snapTask.parameters ?? {}) !== stableSerialize(draftTask.parameters ?? {})) {
            changedFields.push('parameters');
        }

        if (changedFields.length > 0) {
            tasksModified.push({
                taskId: draftTask.taskId,
                type: draftTask.type,
                displayName: draftName,
                changedFields,
            });
        }
    }

    const commonInSnapshot = snapshotTasks
        .filter((t) => draftMap.has(t.taskId))
        .map((t) => t.taskId);
    const commonInDraft = draftTasks
        .filter((t) => snapshotMap.has(t.taskId))
        .map((t) => t.taskId);
    const tasksReordered = commonInSnapshot.some((id, idx) => commonInDraft[idx] !== id);

    const hasChanges =
        metadataChanges.length > 0 ||
        tasksAdded.length > 0 ||
        tasksRemoved.length > 0 ||
        tasksModified.length > 0 ||
        tasksReordered;

    return {
        hasChanges,
        draftAvailable: true,
        metadataChanges,
        tasksAdded,
        tasksRemoved,
        tasksModified,
        tasksReordered,
    };
}
