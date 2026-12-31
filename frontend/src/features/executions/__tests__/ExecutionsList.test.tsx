// Should read the rules before creating/updating the test files
import type { ReactNode } from 'react';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import ExecutionsList from '../ExecutionsList';
import { executionApi, type WorkflowExecution } from '@/api/executionApi';
import { workflowApi } from '@/api/workflowApi';

vi.mock('@/api/executionApi', () => ({
    executionApi: {
        getPage: vi.fn(),
    },
}));

vi.mock('@/api/workflowApi', () => ({
    workflowApi: {
        getById: vi.fn(),
        getVersion: vi.fn(),
    },
}));

vi.mock('react-virtuoso', () => ({
    TableVirtuoso: ({
        data = [],
        fixedHeaderContent,
        itemContent,
    }: {
        data?: WorkflowExecution[];
        fixedHeaderContent?: () => ReactNode;
        itemContent?: (index: number, item: WorkflowExecution) => ReactNode;
    }) => (
        <table>
            <thead>{fixedHeaderContent?.()}</thead>
            <tbody>
                {data.map((item, index) => (
                    <tr key={item.id}>{itemContent?.(index, item)}</tr>
                ))}
            </tbody>
        </table>
    ),
}));

describe('ExecutionsList', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('[Happy] resolves versioned and draft executions separately and displays vN vs Draft badges', async () => {
        vi.mocked(executionApi.getPage).mockResolvedValue({
            content: [
                {
                    id: 'exec-v1',
                    workflowId: 'wf-legacy',
                    workflowDefinitionId: 'wf-1',
                    workflowVersion: 1,
                    status: 'COMPLETED',
                    startTime: '2026-12-24T10:00:00Z',
                    taskExecutionSummaries: [],
                },
                {
                    id: 'exec-draft',
                    workflowId: 'wf-1',
                    workflowVersion: null,
                    status: 'RUNNING',
                    startTime: '2026-12-24T11:00:00Z',
                    taskExecutionSummaries: [],
                },
            ],
            totalElements: 2,
            totalPages: 1,
            number: 0,
            size: 30,
        });

        vi.mocked(workflowApi.getVersion).mockResolvedValue({
            id: 'ver-1',
            workflowDefinitionId: 'wf-1',
            version: 1,
            snapshotType: 'PUBLISHED',
            name: 'Order Flow v1',
            taskCount: 1,
            publishedAt: '2026-12-24T09:00:00Z',
            tasks: [{ taskId: 't1', type: 'HTTP_TASK', parameters: {} }],
        });
        vi.mocked(workflowApi.getById).mockResolvedValue({
            id: 'wf-1',
            name: 'Order Flow Draft',
            tasks: [{ taskId: 't1', type: 'HTTP_TASK', parameters: {} }],
        });

        render(
            <TooltipProvider>
                <MemoryRouter>
                    <ExecutionsList />
                </MemoryRouter>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByTestId('execution-workflow-name-exec-v1')).toHaveTextContent(
                'Order Flow v1',
            );
        });

        expect(workflowApi.getVersion).toHaveBeenCalledWith('wf-1', 1);
        expect(workflowApi.getById).toHaveBeenCalledWith('wf-1');
        expect(screen.getByTestId('execution-version-badge-exec-v1')).toHaveTextContent('v1');
        expect(screen.getByRole('link', { name: /Order Flow v1.*View execution details/ })).toHaveAttribute('href', '/executions/exec-v1');
        expect(screen.queryByTestId('execution-draft-badge-exec-v1')).not.toBeInTheDocument();

        expect(screen.getByTestId('execution-workflow-name-exec-draft')).toHaveTextContent(
            'Order Flow Draft',
        );
        expect(screen.getByTestId('execution-draft-badge-exec-draft')).toHaveTextContent('Draft');
        expect(screen.queryByTestId('execution-version-badge-exec-draft')).not.toBeInTheDocument();
    });

    it('[Negative] renders executions-error-banner when executions API fails', async () => {
        vi.mocked(executionApi.getPage).mockRejectedValueOnce(new Error('500 Server Error')).mockResolvedValue({
            content: [], totalElements: 0, totalPages: 0, number: 0, size: 30,
        });

        render(
            <TooltipProvider>
                <MemoryRouter>
                    <ExecutionsList />
                </MemoryRouter>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByTestId('executions-error-banner')).toBeInTheDocument();
        });
        expect(screen.queryByTestId('executions-table-container')).not.toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
        await waitFor(() => expect(screen.getByTestId('executions-empty-state')).toHaveTextContent('No executions found'));
    });

    it.each(['missing', 'wrong definition', 'wrong version', 'backup'] as const)(
        '[Negative] does not present draft or mismatched snapshot fields for a pinned execution (%s)',
        async (scenario) => {
            vi.mocked(executionApi.getPage).mockResolvedValue({
                content: [
                    {
                        id: 'exec-missing',
                        workflowId: 'wf-1',
                        workflowVersion: 42,
                        status: 'FAILED',
                        startTime: '2026-12-24T12:00:00Z',
                        taskExecutionSummaries: [{ taskExecutionId: 'te-failed', taskDefinitionId: 't1', status: 'FAILED' }],
                    },
                ],
                totalElements: 1,
                totalPages: 1,
                number: 0,
                size: 30,
            });
            if (scenario === 'missing') {
                vi.mocked(workflowApi.getVersion).mockRejectedValue(new Error('Version 42 missing'));
            } else {
                vi.mocked(workflowApi.getVersion).mockResolvedValue({
                    id: 'ver-42',
                    workflowDefinitionId: scenario === 'wrong definition' ? 'other-workflow' : 'wf-1',
                    version: scenario === 'wrong version' ? 43 : 42,
                    snapshotType: scenario === 'backup' ? 'PRE_RESTORE_BACKUP' : 'PUBLISHED',
                    name: 'Inaccurate Snapshot',
                    taskCount: 0,
                    publishedAt: '2026-12-24T09:00:00Z',
                    tasks: [],
                });
            }
            vi.mocked(workflowApi.getById).mockResolvedValue({
                id: 'wf-1',
                name: 'Fallback Name',
                tasks: [],
            });

            render(
                <TooltipProvider>
                    <MemoryRouter>
                        <ExecutionsList />
                    </MemoryRouter>
                </TooltipProvider>,
            );

            await waitFor(() => {
                expect(screen.getByTestId('execution-workflow-name-exec-missing')).toHaveTextContent(
                    'Pinned version unavailable',
                );
            });
            expect(screen.getByTestId('execution-version-badge-exec-missing')).toHaveTextContent('v42');
            expect(screen.getByTestId('execution-failed-step-exec-missing')).toHaveTextContent('Step unavailable');
            expect(screen.getByText('Unavailable', { exact: true })).toBeInTheDocument();
            expect(screen.queryByText('Fallback Name')).not.toBeInTheDocument();
            expect(screen.queryByText('Inaccurate Snapshot')).not.toBeInTheDocument();
            expect(workflowApi.getById).not.toHaveBeenCalled();
        },
    );
});
