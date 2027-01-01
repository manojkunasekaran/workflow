import type { ExecutionListSummary, PageResponse } from '@/api/executionApi';
import type { WorkflowDefinition, WorkflowTask, WorkflowVersionDetail } from '@/types/api';
import { taskTypeLabel } from '@/features/workflow-studio/lib/taskDisplayName';
import { formatExecutionDuration, formatExecutionTimestamp } from './executionDisplay';

export const HISTORY_PAGE_SIZE = 30;
// The actual history service rejects an offset above 100,000.
export const MAX_HISTORY_PAGE = Math.floor(100_000 / HISTORY_PAGE_SIZE);
export const HISTORY_READ_TIMEOUT_MS = 15_000;
export const HISTORY_METADATA_CONCURRENCY = 4;
export type HistorySort = 'desc' | 'asc';

const ROUTE_ID = /^[A-Za-z0-9_-]{1,128}$/;
const STATUSES = new Set(['PENDING', 'QUEUED', 'RUNNING', 'PAUSED', 'COMPLETED', 'FAILED', 'SUCCESS']);
const ACTIVE_STATUSES = new Set(['PENDING', 'QUEUED', 'RUNNING', 'PAUSED']);

export type HistoryRow = {
    id: string;
    definitionId: string;
    definitionKey: string;
    version: number | null;
    status: string;
    triggeredBy: string;
    startTime?: string;
    endTime?: string;
    stepId: string | null;
    completedIds: ReadonlySet<string>;
};

export type HistoryPage = {
    rows: HistoryRow[];
    number: number;
    size: number;
    totalPages: number;
    totalElements: number;
};

export type DefinitionRequest = {
    key: string;
    definitionId: string;
    version: number | null;
    neededSteps: Set<string>;
    observedCompleted: Set<string>;
};

/** Only display metadata survives an authorized workflow/snapshot read. */
export type DefinitionMetadata = {
    name: string;
    stepLabels: ReadonlyMap<string, string>;
    definedCount: number | null;
    observedDefinedCompleted: ReadonlySet<string>;
};
export type DefinitionMetadataMap = ReadonlyMap<string, DefinitionMetadata | null>;

const invalidHistory = () => new Error('Invalid execution history response');
const invalidSnapshot = () => new Error('Workflow metadata unavailable');

function safeTaskId(value: unknown): string | null {
    return typeof value === 'string' && value.length > 0 && value.length <= 256 ? value : null;
}

function validTime(value: unknown): string | undefined {
    return typeof value === 'string' && value.length <= 128 && Number.isFinite(Date.parse(value))
        ? value : undefined;
}

function triggerLabel(value: unknown): string {
    switch (value) {
        case 'MANUAL': return 'Manual';
        case 'POLL': return 'Poll';
        case 'WEBHOOK': return 'Webhook';
        case 'WEBHOOK_SUBSCRIBE': return 'App registers';
        case 'SCHEDULE': return 'Schedule';
        case 'FORM': return 'Form';
        case 'MCP': return 'MCP';
        case 'TEST': return 'Test';
        default: return 'Not recorded';
    }
}

function projectRow(row: ExecutionListSummary): HistoryRow {
    if (!row || typeof row.id !== 'string' || !ROUTE_ID.test(row.id)) throw invalidHistory();
    const definitionId = row.workflowDefinitionId ?? row.workflowId;
    if (typeof definitionId !== 'string' || !ROUTE_ID.test(definitionId)) throw invalidHistory();
    const version = row.workflowVersion ?? null;
    if (version !== null && (!Number.isSafeInteger(version) || version < 1)) throw invalidHistory();
    const normalized = typeof row.status === 'string' ? row.status.toUpperCase() : '';
    const status = STATUSES.has(normalized) ? normalized : 'UNKNOWN';
    const summaries = row.taskExecutionSummaries ?? [];
    if (!Array.isArray(summaries)) throw invalidHistory();

    const completedIds = new Set<string>();
    let failedStep: string | null = null;
    for (const summary of summaries) {
        const id = safeTaskId(summary?.taskDefinitionId);
        if (!id || typeof summary?.status !== 'string') continue;
        const taskStatus = summary.status.toUpperCase();
        if (taskStatus === 'COMPLETED') completedIds.add(id);
        if (taskStatus === 'FAILED' && failedStep === null) failedStep = id;
    }
    let stepId: string | null = null;
    if (status === 'FAILED') stepId = failedStep;
    if (status === 'RUNNING' || status === 'PAUSED') {
        stepId = safeTaskId(row.currentTaskId) ?? safeTaskId(row.nextTaskId);
    }

    return {
        id: row.id,
        definitionId,
        definitionKey: JSON.stringify([definitionId, version]),
        version,
        status,
        triggeredBy: triggerLabel(row.triggeredBy),
        startTime: validTime(row.startTime),
        endTime: validTime(row.endTime),
        stepId,
        completedIds,
    };
}

export function projectHistoryPage(page: PageResponse<ExecutionListSummary>, requestedPage: number): HistoryPage {
    if (!page || !Array.isArray(page.content) || page.content.length > HISTORY_PAGE_SIZE
        || page.number !== requestedPage || !Number.isSafeInteger(page.totalPages) || page.totalPages < 0
        || !Number.isSafeInteger(page.totalElements) || page.totalElements < page.content.length
        || !Number.isSafeInteger(page.size) || page.size < 1 || page.size > HISTORY_PAGE_SIZE
        || page.content.length > page.size) {
        throw invalidHistory();
    }
    const rows = page.content.map(projectRow);
    if (new Set(rows.map(row => row.id)).size !== rows.length) throw invalidHistory();
    return { rows, number: page.number, size: page.size, totalPages: page.totalPages, totalElements: page.totalElements };
}

export function metadataRequests(rows: readonly HistoryRow[]): DefinitionRequest[] {
    const byDefinition = new Map<string, DefinitionRequest>();
    for (const row of rows) {
        let request = byDefinition.get(row.definitionKey);
        if (!request) {
            request = {
                key: row.definitionKey, definitionId: row.definitionId, version: row.version,
                neededSteps: new Set(), observedCompleted: new Set(),
            };
            byDefinition.set(row.definitionKey, request);
        }
        if (row.version !== null) {
            if (row.stepId !== null) request.neededSteps.add(row.stepId);
            for (const id of row.completedIds) request.observedCompleted.add(id);
        }
    }
    return Array.from(byDefinition.values());
}

function metadataName(value: unknown): string {
    if (typeof value !== 'string') throw invalidSnapshot();
    return value.trim() || 'Untitled workflow';
}

function recordedTaskLabel(task: WorkflowTask, layout: WorkflowVersionDetail['layout']): string {
    const layoutName = layout && Object.hasOwn(layout, task.taskId) ? layout[task.taskId]?.displayName : undefined;
    if (typeof layoutName === 'string' && layoutName.trim()) return layoutName.trim();
    const parameterName = task.parameters?.displayName;
    if (typeof parameterName === 'string' && parameterName.trim()) return parameterName.trim();
    if (typeof task.type !== 'string') return 'Recorded step';
    const label = taskTypeLabel(task.type);
    return typeof label === 'string' ? label : 'Recorded step';
}

export function projectPinnedMetadata(request: DefinitionRequest, detail: WorkflowVersionDetail): DefinitionMetadata {
    if (request.version === null || !detail || detail.workflowDefinitionId !== request.definitionId
        || detail.version !== request.version || detail.snapshotType !== 'PUBLISHED'
        || !Array.isArray(detail.tasks)) throw invalidSnapshot();
    const name = metadataName(detail.name);
    const stepLabels = new Map<string, string>();
    const observedDefinedCompleted = new Set<string>();
    const seen = new Set<string>();
    let definedCount = 0;
    for (const task of detail.tasks) {
        const id = safeTaskId(task?.taskId);
        if (!id || seen.has(id)) throw invalidSnapshot();
        seen.add(id);
        if (request.neededSteps.has(id)) stepLabels.set(id, recordedTaskLabel(task, detail.layout));
        if (!task.isTool) {
            definedCount++;
            if (request.observedCompleted.has(id)) observedDefinedCompleted.add(id);
        }
    }
    return { name, stepLabels, observedDefinedCompleted, definedCount };
}

export function projectDraftMetadata(request: DefinitionRequest, definition: WorkflowDefinition): DefinitionMetadata {
    if (request.version !== null || !definition || definition.id !== request.definitionId) throw invalidSnapshot();
    // A mutable draft can supply its current name, never historical graph/step facts.
    return {
        name: metadataName(definition.name),
        stepLabels: new Map(), observedDefinedCompleted: new Set(), definedCount: null,
    };
}

export function historyStarted(row: HistoryRow): string {
    return formatExecutionTimestamp(row.startTime) ?? 'Not recorded';
}

export function historyDuration(row: HistoryRow): string {
    if (!row.startTime || !row.endTime) return ACTIVE_STATUSES.has(row.status) ? 'Not finished' : 'Not recorded';
    if (Date.parse(row.endTime) < Date.parse(row.startTime)) return 'Not recorded';
    return formatExecutionDuration(row.startTime, row.endTime);
}

export function fallbackWorkflowName(row: HistoryRow): string {
    return row.version !== null ? 'Pinned version unavailable' : 'Workflow unavailable';
}
