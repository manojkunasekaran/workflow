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
        expect(result.isVersionFallback).toBe(false);
        expect(result.fallbackVersion).toBeNull();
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
        expect(result.isVersionFallback).toBe(false);
    });

    it('[Negative] falls back to draft getById with isVersionFallback=true when pinned version returns 404', async () => {
        const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {});
        vi.mocked(executionApi.getById).mockResolvedValue({
            id: 'exec-missing-ver',
            workflowId: 'wf-1',
            workflowVersion: 99,
            status: 'COMPLETED',
            startTime: '2026-12-24T10:00:00Z',
        });
        vi.mocked(executionApi.getTaskExecutions).mockResolvedValue([]);
        vi.mocked(workflowApi.getVersion).mockRejectedValue(new Error('Version snapshot not found'));
        vi.mocked(workflowApi.getById).mockResolvedValue({
            id: 'wf-1',
            name: 'Current Draft Fallback',
            tasks: [],
        });

        const result = await loadExecutionGraph('exec-missing-ver');

        expect(workflowApi.getVersion).toHaveBeenCalledWith('wf-1', 99);
        expect(workflowApi.getById).toHaveBeenCalledWith('wf-1');
        expect(result.isVersionFallback).toBe(true);
        expect(result.fallbackVersion).toBe(99);
        expect(result.versionFallbackReason).toContain('Version snapshot not found');
        expect(result.definition.name).toBe('Current Draft Fallback');
        expect(warnSpy).toHaveBeenCalled();
        warnSpy.mockRestore();
    });

    it('[Edge] rejects when both pinned getVersion and fallback getById fail', async () => {
        const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {});
        vi.mocked(executionApi.getById).mockResolvedValue({
            id: 'exec-broken',
            workflowId: 'wf-deleted',
            workflowVersion: 1,
            status: 'FAILED',
            startTime: '2026-12-24T10:00:00Z',
        });
        vi.mocked(executionApi.getTaskExecutions).mockResolvedValue([]);
        vi.mocked(workflowApi.getVersion).mockRejectedValue(new Error('404 version'));
        vi.mocked(workflowApi.getById).mockRejectedValue(new Error('404 workflow'));

        await expect(loadExecutionGraph('exec-broken')).rejects.toThrow('404 workflow');
        warnSpy.mockRestore();
    });
});
