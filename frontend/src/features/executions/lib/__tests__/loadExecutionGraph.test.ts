// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { loadExecutionGraph } from '../loadExecutionGraph';
import { executionApi } from '@/api/executionApi';
import { workflowApi } from '@/api/workflowApi';
import {
    definitionToFlow,
    versionDetailToDefinition,
} from '@/features/workflow-studio/lib/workflowGraph';

vi.mock('@/api/executionApi', () => ({
    executionApi: {
        getById: vi.fn(),
        getTaskExecutions: vi.fn(),
    },
}));

vi.mock('@/api/workflowApi', () => ({
    workflowApi: {
        getById: vi.fn(),
        getVersion: vi.fn(),
    },
}));

vi.mock('@/features/workflow-studio/lib/workflowGraph', () => ({
    definitionToFlow: vi.fn(() => ({
        nodes: [{ id: 'node-1', data: {} }],
        edges: [{ id: 'edge-1' }],
    })),
    versionDetailToDefinition: vi.fn((detail) => ({
        id: detail.workflowDefinitionId,
        name: detail.name,
        tasks: detail.tasks,
        publishedVersion: detail.version,
        status: detail.snapshotType === 'PUBLISHED' ? 'PUBLISHED' : 'DRAFT',
    })),
}));

describe('loadExecutionGraph (H-039 & F13)', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('[Happy] loads draft definition when workflowVersion is null/undefined and freezes nodes', async () => {
        vi.mocked(executionApi.getById).mockResolvedValue({
            id: 'exec-1',
            workflowId: 'wf-1',
            workflowVersion: null,
            status: 'COMPLETED',
            startTime: '2026-12-24T10:00:00Z',
        });
        vi.mocked(executionApi.getTaskExecutions).mockResolvedValue([
            {
                id: 'te-1',
                workflowExecutionId: 'exec-1',
                workflowDefinitionId: 'wf-1',
                taskDefinitionId: 'node-1',
                taskType: 'HTTP_TASK',
                status: 'COMPLETED',
                startTime: '2026-12-24T10:00:00Z',
            },
        ]);
        vi.mocked(workflowApi.getById).mockResolvedValue({
            id: 'wf-1',
            name: 'Draft Flow',
            tasks: [],
        });

        const result = await loadExecutionGraph('exec-1');

        expect(workflowApi.getVersion).not.toHaveBeenCalled();
        expect(workflowApi.getById).toHaveBeenCalledWith('wf-1');
        expect(result.definition?.name).toBe('Draft Flow');
        expect(result.taskRecordsUnavailable).toBe(false);
        expect(result.nodes[0].draggable).toBe(false);
    });

    it('[Happy] loads pinned WorkflowVersion snapshot via workflowDefinitionId when workflowVersion != null', async () => {
        vi.mocked(executionApi.getById).mockResolvedValue({
            id: 'exec-v2',
            workflowId: 'wf-legacy',
            workflowDefinitionId: 'wf-def-1',
            workflowVersion: 2,
            status: 'COMPLETED',
            startTime: '2026-12-24T10:00:00Z',
        });
        vi.mocked(executionApi.getTaskExecutions).mockResolvedValue([]);
        vi.mocked(workflowApi.getVersion).mockResolvedValue({
            id: 'ver-2',
            workflowDefinitionId: 'wf-def-1',
            version: 2,
            snapshotType: 'PUBLISHED',
            name: 'Pinned Flow v2',
            taskCount: 1,
            publishedAt: '2026-12-24T09:00:00Z',
            tasks: [{ taskId: 't_v2', type: 'HTTP_TASK', parameters: {} }],
        });

        const result = await loadExecutionGraph('exec-v2');

        expect(workflowApi.getVersion).toHaveBeenCalledWith('wf-def-1', 2);
        expect(workflowApi.getById).not.toHaveBeenCalled();
        expect(versionDetailToDefinition).toHaveBeenCalled();
        expect(definitionToFlow).toHaveBeenCalledWith(
            expect.objectContaining({ name: 'Pinned Flow v2', publishedVersion: 2 }),
        );
        expect(result.definition?.name).toBe('Pinned Flow v2');
    });

    it.each(['missing', 'wrong workflow', 'wrong version', 'backup', 'malformed tasks'] as const)(
        '[Negative] retains run facts without requesting draft or rendering graph (%s)',
        async (scenario) => {
            const execution = {
                id: 'exec-missing-ver', workflowId: 'wf-1', workflowVersion: 99,
                status: 'FAILED', startTime: '2026-12-24T10:00:00Z',
            };
            vi.mocked(executionApi.getById).mockResolvedValue(execution);
            vi.mocked(executionApi.getTaskExecutions).mockResolvedValue([{
                id: 'te-1', workflowExecutionId: execution.id, workflowDefinitionId: 'wf-1',
                taskDefinitionId: 'step-1', taskType: 'HTTP_TASK', status: 'FAILED',
                startTime: '2026-12-24T10:00:00Z',
            }]);
            if (scenario === 'missing') {
                vi.mocked(workflowApi.getVersion).mockRejectedValue(new Error('Synthetic private error'));
            } else {
                vi.mocked(workflowApi.getVersion).mockResolvedValue({
                    id: 'ver-99', name: 'Untrusted snapshot',
                    workflowDefinitionId: scenario === 'wrong workflow' ? 'other' : 'wf-1',
                    version: scenario === 'wrong version' ? 98 : 99,
                    snapshotType: scenario === 'backup' ? 'PRE_RESTORE_BACKUP' : 'PUBLISHED',
                    taskCount: 1, publishedAt: '2026-12-24T09:00:00Z',
                    tasks: scenario === 'malformed tasks' ? (null as never) : [],
                });
            }

            const result = await loadExecutionGraph(execution.id);

            expect(workflowApi.getVersion).toHaveBeenCalledWith('wf-1', 99);
            expect(workflowApi.getById).not.toHaveBeenCalled();
            expect(versionDetailToDefinition).not.toHaveBeenCalled();
            expect(definitionToFlow).not.toHaveBeenCalled();
            expect(result.definition).toBeNull();
            expect(result.execution).toEqual(execution);
            expect(result.taskExecutions[0].id).toBe('te-1');
            expect(result.taskRecordsUnavailable).toBe(false);
            expect(result.nodes).toEqual([]);
            expect(result.edges).toEqual([]);
        },
    );

    it('[Negative] keeps run facts when both pinned snapshot and independent task read fail', async () => {
        vi.mocked(executionApi.getById).mockResolvedValue({
            id: 'exec-broken', workflowId: 'wf-deleted', workflowVersion: 1,
            status: 'FAILED', startTime: '2026-12-24T10:00:00Z',
        });
        vi.mocked(executionApi.getTaskExecutions).mockRejectedValue(new Error('503 tasks'));
        vi.mocked(workflowApi.getVersion).mockRejectedValue(new Error('404 version'));
        const result = await loadExecutionGraph('exec-broken');
        expect(result.definition).toBeNull();
        expect(result.taskRecordsUnavailable).toBe(true);
        expect(result.taskExecutions).toEqual([]);
        expect(workflowApi.getById).not.toHaveBeenCalled();
    });

    it('[Negative] never renders graph status when independent task read fails with a valid pin', async () => {
        vi.mocked(executionApi.getById).mockResolvedValue({
            id: 'exec-broken', workflowId: 'wf-1', workflowVersion: 1,
            status: 'FAILED', startTime: '2026-12-24T10:00:00Z',
        });
        vi.mocked(executionApi.getTaskExecutions).mockRejectedValue(new Error('503 tasks'));
        vi.mocked(workflowApi.getVersion).mockResolvedValue({
            id: 'ver-1', workflowDefinitionId: 'wf-1', version: 1,
            snapshotType: 'PUBLISHED', name: 'Valid published', taskCount: 0,
            publishedAt: '2026-12-24T09:00:00Z', tasks: [],
        });
        await expect(loadExecutionGraph('exec-broken')).rejects.toThrow('Execution task records unavailable');
        expect(definitionToFlow).not.toHaveBeenCalled();
    });
});
