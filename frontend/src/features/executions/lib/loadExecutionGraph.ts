import { getApiErrorMessage } from '@/api/apiErrors';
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
    definition: WorkflowDefinition;
    nodes: StudioCanvasNode[];
    edges: Edge[];
    isVersionFallback: boolean;
    fallbackVersion?: number | null;
    versionFallbackReason?: string | null;
};

async function loadDefinitionForExecution(execution: WorkflowExecution): Promise<{
    definition: WorkflowDefinition;
    isVersionFallback: boolean;
    fallbackVersion: number | null;
    versionFallbackReason: string | null;
}> {
    const workflowDefId = execution.workflowDefinitionId || execution.workflowId;

    if (execution.workflowVersion != null) {
        try {
            const versionDetail = await workflowApi.getVersion(
                workflowDefId,
                execution.workflowVersion,
            );
            return {
                definition: versionDetailToDefinition(versionDetail),
                isVersionFallback: false,
                fallbackVersion: null,
                versionFallbackReason: null,
            };
        } catch (error) {
            console.warn(
                `Pinned workflow version v${execution.workflowVersion} could not be loaded for ${workflowDefId}; falling back to draft definition.`,
                error,
            );
            const fallbackDefinition = await workflowApi.getById(workflowDefId);
            return {
                definition: fallbackDefinition,
                isVersionFallback: true,
                fallbackVersion: execution.workflowVersion,
                versionFallbackReason: getApiErrorMessage(
                    error,
                    `Version v${execution.workflowVersion} snapshot unavailable`,
                ),
            };
        }
    }

    const draftDefinition = await workflowApi.getById(workflowDefId);
    return {
        definition: draftDefinition,
        isVersionFallback: false,
        fallbackVersion: null,
        versionFallbackReason: null,
    };
}

export async function loadExecutionGraph(executionId: string): Promise<ExecutionGraphData> {
    const execution = await executionApi.getById(executionId);
    const [taskExecutions, resolvedDefinition] = await Promise.all([
        executionApi.getTaskExecutions(executionId),
        loadDefinitionForExecution(execution),
    ]);

    const { nodes, edges } = definitionToFlow(resolvedDefinition.definition);
    const frozenNodes = nodes.map((node) => ({ ...node, draggable: false }));

    return {
        execution,
        taskExecutions,
        definition: resolvedDefinition.definition,
        nodes: frozenNodes,
        edges,
        isVersionFallback: resolvedDefinition.isVersionFallback,
        fallbackVersion: resolvedDefinition.fallbackVersion,
        versionFallbackReason: resolvedDefinition.versionFallbackReason,
    };
}
