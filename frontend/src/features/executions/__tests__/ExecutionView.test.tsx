// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import { ExecutionView } from '../ExecutionView';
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

    constructor(url: string) {
        this.url = url;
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

describe('ExecutionView', () => {
    const originalEventSource = globalThis.EventSource;

    beforeEach(() => {
        vi.clearAllMocks();
        MockEventSource.instances = [];
        globalThis.EventSource = MockEventSource as unknown as typeof EventSource;
    });

    afterEach(() => {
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
});
