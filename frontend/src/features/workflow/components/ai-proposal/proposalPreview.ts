/** Closed preview DTO, not raw model output, not a saved workflow or authorization. */
export type PreviewStep =
    | Readonly<{ type: 'WAIT'; durationMs: number }>
    | Readonly<{ type: 'DATA_TRANSFORM'; operation: 'JSON_STRINGIFY' | 'ARRAY_FLATTEN' }>;

export type ProposalPreview = Readonly<{ steps: readonly PreviewStep[]; totalWaitMs: number }>;
export type ProposalPreviewState =
    | { status: 'empty' | 'loading' | 'denied' | 'unavailable' }
    | { status: 'available'; projection: unknown };

// Server must reconstruct this projection from a validated Candidate, not forward raw model output.
// Browser rechecks default v1 bounds. Raw JSON duplicate detection is a server responsibility.
function exact(value: unknown, keys: readonly string[]): value is Record<string, unknown> {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
    return Object.keys(value).length === keys.length
        && keys.every(key => Object.prototype.hasOwnProperty.call(value, key));
}

export function decodeProposalPreview(value: unknown): ProposalPreview | null {
    if (!exact(value, ['schemaVersion', 'trigger', 'tasks'])
        || value.schemaVersion !== 1 || value.trigger !== 'MANUAL'
        || !Array.isArray(value.tasks) || value.tasks.length < 1 || value.tasks.length > 16) return null;
    const steps: PreviewStep[] = [];
    let totalWaitMs = 0;
    for (const [index, task] of value.tasks.entries()) {
        if (!exact(task, ['taskId', 'nextTaskId', 'type', 'parameters'])
            || task.taskId !== `step_${index + 1}`
            || task.nextTaskId !== (index + 1 === value.tasks.length ? null : `step_${index + 2}`)) return null;
        if (task.type === 'WAIT' && exact(task.parameters, ['duration'])) {
            const ms = task.parameters.duration;
            if (typeof ms !== 'number' || !Number.isSafeInteger(ms) || ms < 1000 || ms > 60000) return null;
            totalWaitMs += ms;
            if (totalWaitMs > 180000) return null;
            steps.push(Object.freeze({ type: 'WAIT', durationMs: ms }));
        } else if (task.type === 'DATA_TRANSFORM' && exact(task.parameters, ['operation'])) {
            const operation = task.parameters.operation;
            if (operation !== 'JSON_STRINGIFY' && operation !== 'ARRAY_FLATTEN') return null;
            steps.push(Object.freeze({ type: 'DATA_TRANSFORM', operation }));
        } else return null;
    }
    return Object.freeze({ steps: Object.freeze(steps), totalWaitMs });
}

/**
 * Optional future caller boundary. A generation is client-owned and changes on
 * actor, organization, workflow, revision or new request. The caller must
 * immediately clear old view state on context change; never trust a wire scope.
 * Stale completions return null and must not update the current view.
 */
export function acceptProposalReviewResponse(value: unknown, requested: symbol, current: symbol): ProposalPreviewState | null {
    if (requested !== current) return null;
    if (exact(value, ['status'])) {
        if (value.status === 'denied') return { status: 'denied' };
        if (value.status === 'empty') return { status: 'empty' };
        if (value.status === 'unavailable') return { status: 'unavailable' };
    }
    if (!exact(value, ['status', 'projection']) || value.status !== 'available') return { status: 'unavailable' };
    const preview = decodeProposalPreview(value.projection);
    if (!preview) return { status: 'unavailable' };
    // Retain only canonical detached fields; never store raw response objects.
    const tasks = preview.steps.map((step, index) => Object.freeze({
        taskId: `step_${index + 1}`,
        nextTaskId: index + 1 === preview.steps.length ? null : `step_${index + 2}`,
        type: step.type,
        parameters: Object.freeze(step.type === 'WAIT' ? { duration: step.durationMs } : { operation: step.operation }),
    }));
    return { status: 'available', projection: Object.freeze({ schemaVersion: 1, trigger: 'MANUAL', tasks: Object.freeze(tasks) }) };
}
