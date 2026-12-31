import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { Connection, Edge, NodeChange } from '@xyflow/react';
import { Loader2, RefreshCw, XCircle } from 'lucide-react';
import { ExecutionHeader } from '@/features/executions/ExecutionHeader';
import { UnavailableExecutionSnapshot } from '@/features/executions/UnavailableExecutionSnapshot';
import {
    loadExecutionGraph,
    type ExecutionGraphData,
} from '@/features/executions/lib/loadExecutionGraph';
import { useNodesState, useEdgesState } from '@xyflow/react';
import { WorkflowCanvas } from '@/features/workflow-studio/WorkflowCanvas';
import type { StudioCanvasNode } from '@/features/workflow-studio/lib/workflowGraph';
import {
    buildExecutionNodeStatusMap,
} from '@/features/executions/lib/executionNodeStatus';
import { TaskExecutionDialog } from '@/features/executions/TaskExecutionDialog';
import { Button } from '@/components/ui/button';
import { cn } from '@/lib/utils';
import { executionStreamUrl } from '@/api/executionApi';

const noop = () => {};

const TERMINAL_STATUSES = new Set(['COMPLETED', 'FAILED']);

interface ExecutionViewProps {
    executionId: string;
    embedded?: boolean;
    showHeader?: boolean;
    onBack?: () => void;
}

export function ExecutionView({
    executionId,
    embedded = false,
    showHeader = true,
    onBack,
}: ExecutionViewProps) {
    const [data, setData] = useState<ExecutionGraphData | null>(null);
    const [isLoading, setIsLoading] = useState(true);
    const [isRefreshing, setIsRefreshing] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [dialogState, setDialogState] = useState<{
        executionId: string;
        taskId: string | null;
        open: boolean;
    }>({ executionId, taskId: null, open: false });
    const reconnectAttemptRef = useRef(0);
    const loadSeqRef = useRef(0);

    const selectedTaskId = dialogState.executionId === executionId ? dialogState.taskId : null;
    const dialogOpen = dialogState.executionId === executionId ? dialogState.open : false;

    const [nodes, setNodes, onNodesChange] = useNodesState<StudioCanvasNode>([]);
    const [edges, setEdges] = useEdgesState<Edge>([]);

    const resetCanvas = useCallback((nextNodes: StudioCanvasNode[], nextEdges: Edge[]) => {
        setNodes(nextNodes);
        setEdges(nextEdges);
    }, [setNodes, setEdges]);

    const fetchAndApply = useCallback(
        async (id: string) => {
            const seq = ++loadSeqRef.current;
            try {
                const graph = await loadExecutionGraph(id);
                if (seq !== loadSeqRef.current) return;
                setError(null);
                setData(graph);
                resetCanvas(graph.nodes, graph.edges);
                if (!graph.definition) setDialogState({ executionId: id, taskId: null, open: false });
            } catch {
                if (seq !== loadSeqRef.current) return;
                setError('Failed to load execution details');
                setData(null);
            } finally {
                if (seq === loadSeqRef.current) {
                    setIsLoading(false);
                    setIsRefreshing(false);
                }
            }
        },
        [resetCanvas],
    );

    const refreshExecution = useCallback(async () => {
        if (!executionId) return;
        setIsRefreshing(true);
        setError(null);
        await fetchAndApply(executionId);
    }, [executionId, fetchAndApply]);

    useEffect(() => {
        if (!executionId) return;
        const seq = ++loadSeqRef.current;
        void loadExecutionGraph(executionId)
            .then((graph) => {
                if (seq !== loadSeqRef.current) return;
                setError(null);
                setData(graph);
                resetCanvas(graph.nodes, graph.edges);
                if (!graph.definition) setDialogState({ executionId, taskId: null, open: false });
            })
            .catch(() => {
                if (seq !== loadSeqRef.current) return;
                setError('Failed to load execution details');
                setData(null);
            })
            .finally(() => {
                if (seq === loadSeqRef.current) {
                    setIsLoading(false);
                    setIsRefreshing(false);
                }
            });
        return () => {
            loadSeqRef.current += 1;
        };
    }, [executionId, resetCanvas]);

    useEffect(() => {
        if (!executionId) return;
        reconnectAttemptRef.current = 0;

        let source: EventSource | null = null;
        let reconnectTimer: number | null = null;
        let closed = false;

        const connect = () => {
            if (closed) return;
            source = new EventSource(executionStreamUrl(executionId));

            source.addEventListener('execution', (event) => {
                try {
                    const payload = JSON.parse((event as MessageEvent<string>).data) as {
                        status?: string;
                    };
                    if (!payload.status) return;

                    setData((prev) => {
                        if (!prev || prev.execution.id !== executionId) return prev;
                        return {
                            ...prev,
                            execution: { ...prev.execution, status: payload.status! },
                        };
                    });

                    if (TERMINAL_STATUSES.has(payload.status) || payload.status === 'PAUSED') {
                        void refreshExecution();
                    }
                } catch {
                    // Ignore malformed stream messages without exposing their content.
                }
            });

            source.onerror = () => {
                source?.close();
                if (closed) return;
                const delay = Math.min(30_000, 1000 * 2 ** reconnectAttemptRef.current);
                reconnectAttemptRef.current += 1;
                reconnectTimer = window.setTimeout(() => {
                    void refreshExecution().finally(() => {
                        if (!closed) connect();
                    });
                }, delay);
            };

            source.onopen = () => {
                reconnectAttemptRef.current = 0;
            };
        };

        connect();

        return () => {
            closed = true;
            source?.close();
            if (reconnectTimer) window.clearTimeout(reconnectTimer);
        };
    }, [executionId, refreshExecution]);

    const executionNodeStatuses = useMemo(() => {
        if (!data?.definition) return undefined;
        const taskIds = data.definition.tasks.map((task) => task.taskId);
        return buildExecutionNodeStatusMap(data.taskExecutions, taskIds);
    }, [data]);

    const handleNodesChange = useCallback(
        (changes: NodeChange<StudioCanvasNode>[]) => {
            onNodesChange(changes);
        },
        [onNodesChange],
    );

    const isSwitchingExecution = Boolean(
        executionId && !error && data && data.execution.id !== executionId,
    );

    if (isLoading || isSwitchingExecution) {
        return (
            <div className="flex h-full flex-col bg-background">
                <div role="status" className="flex flex-1 items-center justify-center gap-2 text-sm text-muted-foreground">
                    <Loader2 aria-hidden className="h-5 w-5 animate-spin" />
                    Loading execution details
                </div>
            </div>
        );
    }

    if (error || !data) {
        return (
            <div data-testid="execution-error-view" className="flex h-full flex-col bg-background">
                <div className="flex flex-1 flex-col items-center justify-center gap-4">
                    <XCircle className="h-12 w-12 text-destructive" />
                    <p role="alert" className="text-muted-foreground">{error ?? 'Execution not found'}</p>
                    <Button variant="outline" onClick={() => void refreshExecution()} disabled={isRefreshing}>Retry</Button>
                    {onBack ? (
                        <Button variant="outline" onClick={onBack}>
                            Back
                        </Button>
                    ) : null}
                </div>
            </div>
        );
    }

    return (
        <div className="flex h-full min-h-0 flex-col bg-background">
            {showHeader ? (
                <ExecutionHeader
                    execution={data.execution}
                    definition={data.definition}
                    onRefresh={() => void refreshExecution()}
                    isRefreshing={isRefreshing}
                    onBack={onBack}
                    embedded={embedded}
                />
            ) : (
                <div className="flex items-center justify-end gap-2 border-b border-border bg-background px-4 py-2">
                    <Button
                        variant="outline"
                        size="sm"
                        onClick={() => void refreshExecution()}
                        disabled={isRefreshing}
                    >
                        <RefreshCw aria-hidden className={cn('h-4 w-4', isRefreshing && 'animate-spin')} />
                        {data.definition ? 'Refresh' : 'Retry snapshot'}
                    </Button>
                </div>
            )}

            {!data.definition ? (
                <UnavailableExecutionSnapshot
                    key={executionId}
                    execution={data.execution}
                    taskExecutions={data.taskExecutions}
                    taskRecordsUnavailable={data.taskRecordsUnavailable}
                />
            ) : (
                <div data-testid="execution-canvas-container" className="relative min-h-0 min-w-0 flex-1">
                    <WorkflowCanvas
                        key={executionId}
                        nodes={nodes}
                        chainEdges={edges}
                        readOnly
                        enableTaskSelection
                        executionNodeStatuses={executionNodeStatuses}
                        onNodesChange={handleNodesChange}
                        onChainEdgesChange={noop}
                        onGraphConnect={noop as (c: Connection) => void}
                        onRouteEdgeRemove={noop as (e: Edge) => void}
                        onAddTaskClick={noop}
                        onBranchAddClick={noop}
                        onEdgeInsert={noop as (e: Edge) => void}
                        onEdgeDelete={noop as (e: Edge) => void}
                        onTaskSelect={(id) => {
                            if (!id) {
                                setDialogState({ executionId, taskId: null, open: false });
                                return;
                            }
                            setDialogState({ executionId, taskId: id, open: true });
                        }}
                        onTaskDelete={noop}
                        onTidyUp={noop}
                    />

                    <TaskExecutionDialog
                        open={dialogOpen}
                        taskId={selectedTaskId}
                        definition={data.definition}
                        execution={data.execution}
                        taskExecutions={data.taskExecutions}
                        onOpenChange={(open) =>
                            setDialogState((prev) => ({
                                executionId,
                                taskId: prev.executionId === executionId ? prev.taskId : null,
                                open,
                            }))
                        }
                        onRefresh={() => void refreshExecution()}
                    />
                </div>
            )}
        </div>
    );
}
