// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import ExecutionsList from '../ExecutionsList';
import { executionApi, type ExecutionListSummary, type PageResponse } from '@/api/executionApi';
import { workflowApi } from '@/api/workflowApi';
import type { WorkflowVersionDetail } from '@/types/api';
import type { AuthMeResponse } from '@/api/authApi';
import { useAuthStore } from '@/auth/authStore';

const viewport = vi.hoisted(() => ({ mobile: false }));
vi.mock('@/hooks/use-mobile', () => ({ useIsMobile: () => viewport.mobile }));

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

function actor(organization = 'org-1', userId = 'user-1', role = 'MEMBER'): AuthMeResponse {
    return {
        userId, platformAdmin: false, signInRequired: false, authMode: 'OAUTH',
        activeOrganizationId: organization, organizations: [{ id: organization, name: organization, role }],
    };
}

function deferred<T>() {
    let resolve!: (value: T) => void;
    const promise = new Promise<T>(done => { resolve = done; });
    return { promise, resolve };
}

function run(id: string, workflowId = 'wf-1', workflowVersion: number | null = 1): ExecutionListSummary {
    return {
        id, workflowId, workflowVersion, status: 'COMPLETED',
        startTime: '2026-12-24T10:00:00Z', endTime: '2026-12-24T10:00:05Z', taskExecutionSummaries: [],
    };
}

function pageOf(rows: ExecutionListSummary[], number = 0, totalElements = rows.length): PageResponse<ExecutionListSummary> {
    return { content: rows, totalElements, totalPages: Math.ceil(totalElements / 30), number, size: 30 };
}

function version(id = 'wf-1', revision = 1, name = 'Pinned release'): WorkflowVersionDetail {
    return {
        id: 'version-' + id, workflowDefinitionId: id, version: revision, snapshotType: 'PUBLISHED',
        name, taskCount: 1, publishedAt: '2026-12-24T09:00:00Z',
        tasks: [{ taskId: 't1', type: 'HTTP_TASK', parameters: {} }],
    };
}

function openList() {
    return render(
        <TooltipProvider>
            <MemoryRouter><ExecutionsList /></MemoryRouter>
        </TooltipProvider>,
    );
}

describe('ExecutionsList', () => {
    beforeEach(() => {
        vi.resetAllMocks();
        viewport.mobile = false;
        useAuthStore.setState({ me: actor(), hydrated: true });
    });
    afterEach(() => {
        cleanup();
        useAuthStore.setState({ me: null, hydrated: false });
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

        expect(workflowApi.getVersion).toHaveBeenCalledWith('wf-1', 1, expect.objectContaining({ signal: expect.any(AbortSignal), timeout: 15_000 }));
        expect(workflowApi.getById).toHaveBeenCalledWith('wf-1', expect.objectContaining({ signal: expect.any(AbortSignal), timeout: 15_000 }));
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
                        taskExecutionSummaries: [{ taskDefinitionId: 't1', status: 'FAILED' }],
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

    it('requires a signed-in current organization before any history request', () => {
        useAuthStore.setState({ me: null, hydrated: true });
        openList();
        expect(screen.getByRole('alert')).toHaveTextContent('active signed-in organization');
        expect(executionApi.getPage).not.toHaveBeenCalled();
    });

    it('aborts an old organization page and never renders or hydrates its late data', async () => {
        const old = deferred<PageResponse<ExecutionListSummary>>();
        const next = deferred<PageResponse<ExecutionListSummary>>();
        vi.mocked(executionApi.getPage).mockReturnValueOnce(old.promise).mockReturnValueOnce(next.promise);
        vi.mocked(workflowApi.getVersion).mockResolvedValue(version('wf-new', 1, 'New tenant release'));
        openList();
        await waitFor(() => expect(executionApi.getPage).toHaveBeenCalledTimes(1));
        const oldSignal = vi.mocked(executionApi.getPage).mock.calls[0][1]?.signal;
        act(() => useAuthStore.setState({ me: actor('org-2'), hydrated: true }));
        expect(oldSignal?.aborted).toBe(true);
        await waitFor(() => expect(executionApi.getPage).toHaveBeenCalledTimes(2));
        await act(async () => next.resolve(pageOf([run('exec-new', 'wf-new')])));
        await waitFor(() => expect(screen.getByTestId('execution-workflow-name-exec-new')).toHaveTextContent('New tenant release'));
        await act(async () => old.resolve(pageOf([run('exec-old', 'wf-old')])));
        expect(screen.queryByTestId('execution-row-exec-old')).not.toBeInTheDocument();
        expect(workflowApi.getVersion).toHaveBeenCalledTimes(1);
        expect(workflowApi.getVersion).toHaveBeenCalledWith('wf-new', 1, expect.anything());
    });

    it.each([
        ['organization', actor('org-2')],
        ['account', actor('org-1', 'user-2')],
        ['role', actor('org-1', 'user-1', 'ORGANIZATION_ADMIN')],
    ] as const)('remounts the same execution/version IDs on %s change and drops late definition metadata', async (_reason, changedActor) => {
        const oldMeta = deferred<WorkflowVersionDetail>();
        const nextPage = deferred<PageResponse<ExecutionListSummary>>();
        vi.mocked(executionApi.getPage).mockResolvedValueOnce(pageOf([run('same-id')])).mockReturnValueOnce(nextPage.promise);
        vi.mocked(workflowApi.getVersion).mockReturnValueOnce(oldMeta.promise).mockResolvedValueOnce(version('wf-1', 1, 'Current scope name'));
        openList();
        await screen.findByTestId('execution-row-same-id');
        await waitFor(() => expect(workflowApi.getVersion).toHaveBeenCalledTimes(1));
        const signal = vi.mocked(workflowApi.getVersion).mock.calls[0][2]?.signal;

        act(() => useAuthStore.setState({ me: changedActor, hydrated: true }));
        expect(signal?.aborted).toBe(true);
        expect(screen.queryByTestId('execution-row-same-id')).not.toBeInTheDocument();
        await act(async () => nextPage.resolve(pageOf([run('same-id')])));
        await waitFor(() => expect(screen.getByTestId('execution-workflow-name-same-id')).toHaveTextContent('Current scope name'));
        await act(async () => oldMeta.resolve(version('wf-1', 1, 'Private old scope name')));
        expect(screen.queryByText('Private old scope name')).not.toBeInTheDocument();
        expect(screen.getByTestId('execution-workflow-name-same-id')).toHaveTextContent('Current scope name');
    });

    it('uses bounded real pages, refreshes the current page and changes supported server sort', async () => {
        const second = deferred<PageResponse<ExecutionListSummary>>();
        vi.mocked(executionApi.getPage)
            .mockResolvedValueOnce(pageOf([run('first')], 0, 31))
            .mockReturnValueOnce(second.promise)
            .mockResolvedValueOnce(pageOf([run('second-refreshed')], 1, 31))
            .mockResolvedValueOnce(pageOf([run('oldest')], 0, 31));
        vi.mocked(workflowApi.getVersion).mockResolvedValue(version());
        openList();
        await screen.findByTestId('execution-row-first');
        fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
        expect(screen.queryByTestId('execution-row-first')).not.toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Next page' })).toHaveAttribute('aria-disabled', 'true');
        fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
        expect(executionApi.getPage).toHaveBeenCalledTimes(2);
        expect(executionApi.getPage).toHaveBeenLastCalledWith(
            { page: 1, size: 30, sort: 'startTime,desc' }, expect.anything(),
        );
        await act(async () => second.resolve(pageOf([run('second')], 1, 31)));
        await screen.findByTestId('execution-row-second');
        expect(screen.getByTestId('execution-page-summary')).toHaveTextContent('Showing 31–31 of 31 executions');
        expect(screen.getByRole('button', { name: 'Previous page' })).toHaveAttribute('aria-disabled', 'false');
        expect(screen.getByRole('button', { name: 'Next page' })).toHaveAttribute('aria-disabled', 'true');
        fireEvent.click(screen.getByTestId('refresh-executions-btn'));
        expect(executionApi.getPage).toHaveBeenLastCalledWith({ page: 1, size: 30, sort: 'startTime,desc' }, expect.anything());
        await screen.findByTestId('execution-row-second-refreshed');
        expect(screen.queryByTestId('execution-row-second')).not.toBeInTheDocument();
        fireEvent.change(screen.getByRole('combobox', { name: 'Execution order' }), { target: { value: 'asc' } });
        expect(executionApi.getPage).toHaveBeenLastCalledWith({ page: 0, size: 30, sort: 'startTime,asc' }, expect.anything());
        await screen.findByTestId('execution-row-oldest');
        expect(screen.getByRole('button', { name: 'Previous page' })).toHaveAttribute('aria-disabled', 'true');
    });

    it('hydrates at most four definitions concurrently and aborts the outstanding page on sort change', async () => {
        const rows = Array.from({ length: 7 }, (_, i) => run(`run-${i}`, `wf-${i}`));
        vi.mocked(executionApi.getPage).mockResolvedValueOnce(pageOf(rows)).mockResolvedValueOnce(pageOf([]));
        const pending = new Map<string, ReturnType<typeof deferred<WorkflowVersionDetail>>>();
        vi.mocked(workflowApi.getVersion).mockImplementation(id => {
            const response = deferred<WorkflowVersionDetail>();
            pending.set(id, response);
            return response.promise;
        });
        openList();
        await waitFor(() => expect(workflowApi.getVersion).toHaveBeenCalledTimes(4));
        const firstId = vi.mocked(workflowApi.getVersion).mock.calls[0][0];
        await act(async () => pending.get(firstId)!.resolve(version(firstId)));
        await waitFor(() => expect(workflowApi.getVersion).toHaveBeenCalledTimes(5));
        const signals = vi.mocked(workflowApi.getVersion).mock.calls.slice(1).map(call => call[2]?.signal);
        fireEvent.change(screen.getByRole('combobox', { name: 'Execution order' }), { target: { value: 'asc' } });
        await screen.findByTestId('executions-empty-state');
        expect(signals.every(signal => signal?.aborted)).toBe(true);
        await act(async () => {
            for (const [id, request] of pending) request.resolve(version(id));
        });
        expect(workflowApi.getVersion).toHaveBeenCalledTimes(5);
        expect(screen.queryByText('Pinned release')).not.toBeInTheDocument();
    });

    it('labels a mutable draft name without substituting its current graph for recorded history', async () => {
        vi.mocked(executionApi.getPage).mockResolvedValue(pageOf([{
            ...run('draft', 'wf-1', null), status: 'FAILED',
            taskExecutionSummaries: [
                { taskDefinitionId: 'prior-step', status: 'FAILED' },
                { taskDefinitionId: 'done-step', status: 'COMPLETED' },
                { taskDefinitionId: 'done-step', status: 'COMPLETED' },
            ],
        }]));
        vi.mocked(workflowApi.getById).mockResolvedValue({
            id: 'wf-1', name: 'Current draft name',
            tasks: [{ taskId: 'prior-step', type: 'HTTP_TASK', parameters: { displayName: 'Changed current step' } }],
        });
        openList();
        await waitFor(() => expect(screen.getByTestId('execution-workflow-name-draft')).toHaveTextContent('Current draft name'));
        expect(screen.getByText('Current draft name · no published version')).toBeInTheDocument();
        expect(screen.getByTestId('execution-failed-step-draft')).toHaveTextContent('Recorded ID: prior-step');
        expect(screen.getByText('1 recorded done')).toBeInTheDocument();
        expect(screen.queryByText('Changed current step')).not.toBeInTheDocument();
    });

    it('reports a missing recorded step even when the exact published snapshot exists', async () => {
        vi.mocked(executionApi.getPage).mockResolvedValue(pageOf([{
            ...run('failed'), status: 'FAILED', taskExecutionSummaries: [{ taskDefinitionId: 'absent', status: 'FAILED' }],
        }]));
        vi.mocked(workflowApi.getVersion).mockResolvedValue(version());
        openList();
        await waitFor(() => expect(screen.getByTestId('execution-failed-step-failed')).toHaveTextContent('Step unavailable'));
        expect(screen.queryByLabelText('Loading step name')).not.toBeInTheDocument();
    });

    it('uses readable mobile cards with the same real execution detail link', async () => {
        viewport.mobile = true;
        vi.mocked(executionApi.getPage).mockResolvedValue(pageOf([run('mobile-run')]));
        vi.mocked(workflowApi.getVersion).mockResolvedValue(version());
        openList();
        await waitFor(() => expect(screen.getByTestId('execution-workflow-name-mobile-run')).toHaveTextContent('Pinned release'));
        expect(screen.queryByRole('table')).not.toBeInTheDocument();
        expect(screen.getByRole('region', { name: 'Execution history' })).toBeInTheDocument();
        expect(screen.getByRole('link', { name: /Pinned release.*View execution details/ })).toHaveAttribute('href', '/executions/mobile-run');
        expect(screen.getByText('Recorded / defined')).toBeInTheDocument();
    });

    it('fails closed for duplicate execution IDs rather than presenting ambiguous navigation', async () => {
        vi.mocked(executionApi.getPage).mockResolvedValue(pageOf([run('duplicate'), run('duplicate')]));
        openList();
        await screen.findByTestId('executions-error-banner');
        expect(screen.queryByTestId('execution-row-duplicate')).not.toBeInTheDocument();
        expect(workflowApi.getVersion).not.toHaveBeenCalled();
    });

});
