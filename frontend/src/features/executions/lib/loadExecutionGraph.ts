import { executionApi, type WorkflowExecution, type WorkflowTaskExecution } from '@/api/executionApi';
import { workflowApi } from '@/api/workflowApi';
import {
    definitionToFlow,
    versionDetailToDefinition,
} from '@/features/workflow-studio/lib/workflowGraph';
import type { StudioCanvasNode } from '@/features/workflow-studio/lib/canvasNodeUtils';
import type { WorkflowDefinition } from '@/types/api';
import type { Edge } from '@xyflow/react';

export type ExecutionGraphData = {
    execution: WorkflowExecution;
    taskExecutions: WorkflowTaskExecution[];
    taskRecordsUnavailable: boolean;
    // Null means that the historical published definition is unavailable. It is
    // deliberately not an empty/fabricated graph or the current editable draft.
    definition: WorkflowDefinition | null;
    nodes: StudioCanvasNode[];
    edges: Edge[];
};

async function loadDefinitionForExecution(execution: WorkflowExecution): Promise<WorkflowDefinition | null> {
    const workflowDefId = execution.workflowDefinitionId || execution.workflowId;

    if (execution.workflowVersion != null) {
        try {
            const detail = await workflowApi.getVersion(workflowDefId, execution.workflowVersion);
            if (detail.workflowDefinitionId !== workflowDefId ||
                detail.version !== execution.workflowVersion || detail.snapshotType !== 'PUBLISHED' ||
                !Array.isArray(detail.tasks)) {
                return null;
            }
            return versionDetailToDefinition(detail);
        } catch {
            // No editable draft fallback and no raw upstream diagnostic. The
            // caller can show independent recorded facts and retry the snapshot.
            return null;
        }
    }

    return workflowApi.getById(workflowDefId);
}

export async function loadExecutionGraph(executionId: string): Promise<ExecutionGraphData> {
    const execution = await executionApi.getById(executionId);
    if (execution.id !== executionId) throw new Error('Execution details unavailable');

    const [taskExecutions, definition] = await Promise.all([
        executionApi.getTaskExecutions(executionId).then(records => Array.isArray(records) ? records : null).catch(() => null),
        loadDefinitionForExecution(execution),
    ]);

    const unavailable: ExecutionGraphData = {
        execution,
        taskExecutions: taskExecutions ?? [],
        taskRecordsUnavailable: taskExecutions === null,
        definition: null,
        nodes: [],
        edges: [],
    };
    if (!definition) return unavailable;
    // An incomplete task read must not turn real task statuses into apparent
    // pending statuses when a valid graph would otherwise be displayed.
    if (taskExecutions === null) throw new Error('Execution task records unavailable');

    try {
        const { nodes, edges } = definitionToFlow(definition);
        return {
            execution,
            taskExecutions,
            taskRecordsUnavailable: false,
            definition,
            nodes: nodes.map(node => ({ ...node, draggable: false })),
            edges,
        };
    } catch (error) {
        if (execution.workflowVersion != null) return unavailable;
        throw error;
    }
}
