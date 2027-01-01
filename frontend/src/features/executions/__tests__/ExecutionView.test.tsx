// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import { ExecutionView } from '../ExecutionView';
import { useAuthStore } from '@/auth/authStore';
import type { AuthMeResponse } from '@/api/authApi';
import { loadExecutionGraph, type ExecutionGraphData } from '../lib/loadExecutionGraph';

vi.mock('../lib/loadExecutionGraph', () => ({
    loadExecutionGraph: vi.fn(),
}));

vi.mock('@/features/workflow-studio/WorkflowCanvas', () => ({
    WorkflowCanvas: () => <div data-testid="mock-workflow-canvas" />,
}));

vi.mock('@/features/executions/TaskExecutionDialog', () => ({
    TaskExecutionDialog: () => null,
}));

class MockEventSource {
    static instances: MockEventSource[] = [];
    url: string;
    listeners = new Map<string, Array<(event: MessageEvent<string>) => void>>();
    onerror: (() => void) | null = null;
    onopen: (() => void) | null = null;
    closed = false;

    options?: EventSourceInit;

    constructor(url: string, options?: EventSourceInit) {
        this.url = url;
        this.options = options;
        MockEventSource.instances.push(this);
    }

    addEventListener(type: string, cb: (event: MessageEvent<string>) => void) {
        const list = this.listeners.get(type) ?? [];
        list.push(cb);
        this.listeners.set(type, list);
    }

    emit(type: string, data: unknown) {
        const event = { data: JSON.stringify(data) } as MessageEvent<string>;
        for (const cb of this.listeners.get(type) ?? []) {
            cb(event);
        }
    }

    emitRaw(type: string, data: string) {
        const event = { data } as MessageEvent<string>;
        for (const cb of this.listeners.get(type) ?? []) cb(event);
    }

    close() {
        this.closed = true;
    }
}

function makeGraph(overrides: Partial<ExecutionGraphData> = {}): ExecutionGraphData {
    return {
        execution: {
            id: 'exec-1',
            workflowId: 'wf-1',
            workflowVersion: 2,
            status: 'COMPLETED',
            startTime: '2026-12-24T10:00:00Z',
        },
        taskExecutions: [],
        definition: {
            id: 'wf-1',
            name: 'Order Flow',
            tasks: [],
        },
        nodes: [],
        edges: [],
        taskRecordsUnavailable: false,
        ...overrides,
    };
}

function actor(org = 'org-1', userId = 'user-1', role = 'MEMBER'): AuthMeResponse {
    return {
        userId, platformAdmin: false, signInRequired: false, authMode: 'OAUTH',
        activeOrganizationId: org, organizations: [{ id: org, name: org, role }],
    };
}

function deferred<T>() {
    let resolve!: (value: T) => void;
    const promise = new Promise<T>(done => { resolve = done; });
    return { promise, resolve };
}

function runningGraph(version = 2): ExecutionGraphData {
    const graph = makeGraph();
    return { ...graph, execution: { ...graph.execution, workflowVersion: version, status: 'RUNNING' } };
}

function renderView() {
    return render(
        <TooltipProvider>
            <MemoryRouter>
                <ExecutionView executionId="exec-1" />
            </MemoryRouter>
        </TooltipProvider>,
    );
}

describe('ExecutionView', () => {
    const originalEventSource = globalThis.EventSource;

    beforeEach(() => {
        vi.resetAllMocks();
        useAuthStore.setState({ me: actor(), hydrated: true });
        MockEventSource.instances = [];
        globalThis.EventSource = MockEventSource as unknown as typeof EventSource;
    });

    afterEach(() => {
        cleanup();
        vi.useRealTimers();
        useAuthStore.setState({ me: null, hydrated: false });
        globalThis.EventSource = originalEventSource;
    });

    it('[Happy] renders pinned execution header without fallback banner when snapshot loads cleanly', async () => {
        vi.mocked(loadExecutionGraph).mockResolvedValue(makeGraph());

        render(
            <TooltipProvider>
                <MemoryRouter>
                    <ExecutionView executionId="exec-1" />
                </MemoryRouter>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByTestId('execution-canvas-container')).toBeInTheDocument();
        });

        expect(screen.getByTestId('execution-workflow-version-badge')).toHaveTextContent('v2');
        expect(screen.queryByTestId('execution-version-fallback-banner')).not.toBeInTheDocument();
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Recorded execution');
        expect(MockEventSource.instances).toHaveLength(0);
    });

    it('[Negative] shows recorded facts only and retry restores exact graph after snapshot availability', async () => {
        vi.mocked(loadExecutionGraph).mockResolvedValueOnce(
            makeGraph({
                execution: {
                    id: 'exec-fb',
                    workflowId: 'wf-1',
                    workflowVersion: 7,
                    status: 'COMPLETED',
                    startTime: '2026-12-24T10:00:00Z',
                },
                definition: null,
                taskExecutions: [
                    { id: 'attempt-1', workflowExecutionId: 'exec-fb', workflowDefinitionId: 'wf-1', taskDefinitionId: 'step-1', taskType: 'HTTP_TASK', status: 'FAILED', startTime: '2026-12-24T10:00:00Z', errorMessage: 'private-error', executionData: { private: 'payload-secret' } },
                    { id: 'foreign-attempt', workflowExecutionId: 'other-run', workflowDefinitionId: 'wf-1', taskDefinitionId: 'foreign-step', taskType: 'HTTP_TASK', status: 'FAILED', startTime: '2026-12-24T10:00:00Z' },
                ],
            }),
        ).mockResolvedValue(makeGraph({
            execution: { id: 'exec-fb', workflowId: 'wf-1', workflowVersion: 7, status: 'COMPLETED', startTime: '2026-12-24T10:00:00Z' },
        }));

        render(
            <TooltipProvider>
                <MemoryRouter>
                    <ExecutionView executionId="exec-fb" />
                </MemoryRouter>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByTestId('execution-version-fallback-banner')).toBeInTheDocument();
        });

        expect(screen.getByTestId('execution-version-fallback-banner')).toHaveTextContent('v7');
        expect(screen.getByTestId('execution-workflow-version-badge')).toHaveTextContent('v7');
        expect(screen.getByText('attempt-1')).toBeInTheDocument();
        expect(screen.getByText('step-1')).toBeInTheDocument();
        expect(screen.queryByText('foreign-attempt')).not.toBeInTheDocument();
        expect(screen.queryByText(/private-error|payload-secret/)).not.toBeInTheDocument();
        expect(screen.queryByTestId('execution-canvas-container')).not.toBeInTheDocument();
        expect(screen.queryByTestId('open-workflow-definition-link')).not.toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Retry snapshot' }));
        await waitFor(() => expect(screen.getByTestId('execution-canvas-container')).toBeInTheDocument());
        expect(screen.queryByTestId('execution-version-fallback-banner')).not.toBeInTheDocument();
    });

    it('[Edge] discards stale out-of-order response when executionId changes rapidly', async () => {
        let resolveFirst!: (graph: ExecutionGraphData) => void;
        let resolveSecond!: (graph: ExecutionGraphData) => void;

        vi.mocked(loadExecutionGraph)
            .mockImplementationOnce(
                () =>
                    new Promise((resolve) => {
                        resolveFirst = resolve;
                    }),
            )
            .mockImplementationOnce(
                () =>
                    new Promise((resolve) => {
                        resolveSecond = resolve;
                    }),
            );

        const { rerender } = render(
            <TooltipProvider>
                <MemoryRouter>
                    <ExecutionView executionId="exec-old" />
                </MemoryRouter>
            </TooltipProvider>,
        );

        rerender(
            <TooltipProvider>
                <MemoryRouter>
                    <ExecutionView executionId="exec-new" />
                </MemoryRouter>
            </TooltipProvider>,
        );

        resolveSecond(
            makeGraph({
                execution: {
                    id: 'exec-new',
                    workflowId: 'wf-1',
                    workflowVersion: 5,
                    status: 'COMPLETED',
                    startTime: '2026-12-24T10:00:00Z',
                },
            }),
        );

        await waitFor(() => {
            expect(screen.getByTestId('execution-workflow-version-badge')).toHaveTextContent('v5');
        });

        resolveFirst(
            makeGraph({
                execution: {
                    id: 'exec-old',
                    workflowId: 'wf-1',
                    workflowVersion: 1,
                    status: 'FAILED',
                    startTime: '2026-12-24T09:00:00Z',
                },
            }),
        );

        await waitFor(() => {
            expect(screen.getByTestId('execution-workflow-version-badge')).toHaveTextContent('v5');
        });
    });

    it('does not read or connect without a signed-in active organization', () => {
        useAuthStore.setState({ me: null, hydrated: true });
        renderView();
        expect(screen.getByRole('alert')).toHaveTextContent('active signed-in organization');
        expect(loadExecutionGraph).not.toHaveBeenCalled();
        expect(MockEventSource.instances).toHaveLength(0);
    });

    it('waits for successful detail authorization and reports connection state accurately', async () => {
        const pending = deferred<ExecutionGraphData>();
        vi.mocked(loadExecutionGraph).mockReturnValueOnce(pending.promise);
        renderView();
        expect(screen.getByRole('status')).toHaveTextContent('Loading execution details');
        expect(MockEventSource.instances).toHaveLength(0);
        await act(async () => pending.resolve(runningGraph()));
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Connecting live updates');
        expect(MockEventSource.instances).toHaveLength(1);
        const stream = MockEventSource.instances[0];
        expect(stream.options?.withCredentials).toBe(true);
        act(() => stream.onopen?.());
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Live updates connected');
    });

    it('coalesces only matching recorded-status hints and never copies streamed status or content', async () => {
        vi.mocked(loadExecutionGraph).mockResolvedValueOnce(runningGraph()).mockResolvedValue(makeGraph({
            execution: { ...runningGraph().execution, status: 'FAILED' },
        }));
        vi.useFakeTimers();
        renderView();
        await act(async () => {});
        expect(screen.getByTestId('execution-canvas-container')).toBeInTheDocument();
        const stream = MockEventSource.instances[0];
        act(() => {
            stream.onopen?.();
            stream.emit('execution', { executionId: 'different-run', status: 'FAILED' });
            stream.emit('execution', { executionId: 'exec-1', status: 'STREAMING', payload: { chunk: 'private-chunk' } });
            stream.emit('execution', { executionId: 'exec-1', status: 'UNKNOWN' });
            stream.emitRaw('execution', '{malformed');
            stream.emitRaw('execution', JSON.stringify({ executionId: 'exec-1', status: 'FAILED', payload: 'x'.repeat(9000) }));
        });
        await act(async () => vi.advanceTimersByTimeAsync(750));
        expect(loadExecutionGraph).toHaveBeenCalledTimes(1);
        expect(screen.queryByText(/private-chunk/)).not.toBeInTheDocument();
        expect(screen.getByTestId('execution-status-badge')).toHaveTextContent('Running');
        act(() => {
            stream.emit('execution', { executionId: 'exec-1', status: 'COMPLETED' });
            stream.emit('execution', { executionId: 'exec-1', status: 'PAUSED' });
            stream.emit('execution', { executionId: 'exec-1', status: 'RUNNING' });
        });
        expect(screen.getByTestId('execution-status-badge')).toHaveTextContent('Running');
        await act(async () => vi.advanceTimersByTimeAsync(750));
        expect(loadExecutionGraph).toHaveBeenCalledTimes(2);
        expect(screen.getByTestId('execution-status-badge')).toHaveTextContent('Failed');
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Recorded execution');
        expect(stream.closed).toBe(true);
    });

    it('clears old-organization data synchronously and discards late detail and SSE callbacks', async () => {
        const pending = deferred<ExecutionGraphData>();
        const newScope = deferred<ExecutionGraphData>();
        vi.mocked(loadExecutionGraph).mockResolvedValueOnce(runningGraph()).mockReturnValueOnce(pending.promise)
            .mockReturnValueOnce(newScope.promise);
        renderView();
        await screen.findByTestId('execution-canvas-container');
        const stream = MockEventSource.instances[0];
        act(() => stream.onopen?.());
        fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
        expect(loadExecutionGraph).toHaveBeenCalledTimes(2);

        act(() => useAuthStore.setState({ me: actor('org-2'), hydrated: true }));
        expect(stream.closed).toBe(true);
        expect(screen.queryByTestId('execution-canvas-container')).not.toBeInTheDocument();
        expect(screen.queryByTestId('execution-workflow-version-badge')).not.toBeInTheDocument();
        expect(screen.getByRole('status')).toHaveTextContent('Loading execution details');
        await act(async () => pending.resolve(runningGraph(99)));
        act(() => stream.emit('execution', { executionId: 'exec-1', status: 'FAILED' }));
        expect(loadExecutionGraph).toHaveBeenCalledTimes(3);
        expect(screen.queryByTestId('execution-workflow-version-badge')).not.toBeInTheDocument();
        await act(async () => newScope.resolve(makeGraph({
            execution: { ...runningGraph().execution, workflowVersion: 4, status: 'COMPLETED' },
        })));
        expect(screen.getByTestId('execution-workflow-version-badge')).toHaveTextContent('v4');
        expect(MockEventSource.instances).toHaveLength(1);

        act(() => useAuthStore.setState({ me: null, hydrated: true }));
        expect(screen.queryByTestId('execution-workflow-version-badge')).not.toBeInTheDocument();
        expect(screen.getByRole('alert')).toHaveTextContent('active signed-in organization');
    });

    it.each([
        ['account', actor('org-1', 'user-2')],
        ['role', actor('org-1', 'user-1', 'ORGANIZATION_ADMIN')],
    ] as const)('invalidates a live stream and reloads on %s change', async (_reason, changedActor) => {
        const pending = deferred<ExecutionGraphData>();
        vi.mocked(loadExecutionGraph).mockResolvedValueOnce(runningGraph()).mockReturnValueOnce(pending.promise);
        renderView();
        await screen.findByTestId('execution-canvas-container');
        const stream = MockEventSource.instances[0];
        act(() => useAuthStore.setState({ me: changedActor, hydrated: true }));
        expect(stream.closed).toBe(true);
        expect(screen.queryByTestId('execution-canvas-container')).not.toBeInTheDocument();
        expect(loadExecutionGraph).toHaveBeenCalledTimes(2);
        await act(async () => pending.resolve(makeGraph()));
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Recorded execution');
    });

    it('bounds repeated disconnects even after open and makes manual reconnect available', async () => {
        vi.mocked(loadExecutionGraph).mockResolvedValue(runningGraph());
        vi.useFakeTimers();
        renderView();
        await act(async () => {});
        expect(screen.getByTestId('execution-canvas-container')).toBeInTheDocument();
        for (let attempt = 0; attempt < 5; attempt += 1) {
            const stream = MockEventSource.instances.at(-1)!;
            act(() => {
                stream.onopen?.();
                stream.onerror?.();
            });
            expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Reconnecting');
            expect(stream.closed).toBe(true);
            await act(async () => vi.advanceTimersByTimeAsync(1000 * 2 ** attempt));
            expect(MockEventSource.instances).toHaveLength(attempt + 2);
        }
        const last = MockEventSource.instances.at(-1)!;
        act(() => {
            last.onopen?.();
            last.onerror?.();
        });
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Live updates paused');
        await act(async () => vi.advanceTimersByTimeAsync(60_000));
        expect(MockEventSource.instances).toHaveLength(6);
        expect(loadExecutionGraph).toHaveBeenCalledTimes(6);
        await act(async () => fireEvent.click(screen.getByRole('button', { name: 'Refresh' })));
        expect(MockEventSource.instances).toHaveLength(7);
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Connecting live updates');
    });

    it('closes a failed connection attempt and stops if the reauthorization read fails', async () => {
        vi.useFakeTimers();
        vi.mocked(loadExecutionGraph).mockResolvedValueOnce(runningGraph())
            .mockRejectedValueOnce(new Error('private upstream diagnostic'));
        renderView();
        await act(async () => {});
        expect(MockEventSource.instances).toHaveLength(1);
        const stream = MockEventSource.instances[0];
        await act(async () => vi.advanceTimersByTimeAsync(10_000));
        expect(stream.closed).toBe(true);
        expect(screen.getByTestId('execution-live-status')).toHaveTextContent('Reconnecting');
        await act(async () => vi.advanceTimersByTimeAsync(1_000));
        expect(screen.getByRole('alert')).toHaveTextContent('Failed to load execution details');
        expect(screen.queryByText(/private upstream diagnostic/)).not.toBeInTheDocument();
        await act(async () => vi.advanceTimersByTimeAsync(60_000));
        expect(MockEventSource.instances).toHaveLength(1);
        expect(loadExecutionGraph).toHaveBeenCalledTimes(2);
    });

});
