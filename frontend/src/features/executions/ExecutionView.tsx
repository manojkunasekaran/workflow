import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { Connection, Edge, NodeChange } from '@xyflow/react';
import { History, Loader2, Radio, RadioTower, RefreshCw, WifiOff, XCircle } from 'lucide-react';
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
import type { AuthMeResponse } from '@/api/authApi';
import { useAuthStore } from '@/auth/authStore';
import { isLiveExecutionStatus, useExecutionLiveUpdates } from './lib/useExecutionLiveUpdates';

const noop = () => {};

/** Client-side presentation scope; server endpoints remain the authority. */
function getExecutionScope(me: AuthMeResponse | null): string | null {
    if (!me?.userId || !me.activeOrganizationId) return null;
    const role = me.organizations?.find(org => org.id === me.activeOrganizationId)?.role ?? null;
    return JSON.stringify([me.userId, me.activeOrganizationId, me.authMode ?? null, role, me.platformAdmin]);
}

interface ExecutionViewProps {
    executionId: string;
    embedded?: boolean;
    showHeader?: boolean;
    onBack?: () => void;
}

export function ExecutionView(props: ExecutionViewProps) {
    const scope = useAuthStore(state => getExecutionScope(state.me));
    if (scope === null) {
        return (
            <div className="flex h-full min-h-0 flex-col items-center justify-center gap-3 bg-background p-6 text-center">
                <p role="alert" className="text-sm text-muted-foreground">Execution details require an active signed-in organization.</p>
                {props.onBack && <Button variant="outline" onClick={props.onBack}>Back</Button>}
            </div>
        );
    }
    // The embedded Studio view and the standalone run detail share this boundary.
    // A change discards nodes, dialogs, data, and subscriptions before render.
    return <ScopedExecutionView key={JSON.stringify([scope, props.executionId])} {...props} scope={scope} />;
}

function ScopedExecutionView({
    executionId,
    scope,
    embedded = false,
    showHeader = true,
    onBack,
}: ExecutionViewProps & { scope: string }) {
    const [data, setData] = useState<ExecutionGraphData | null>(null);
    const [isLoading, setIsLoading] = useState(true);
    const [isRefreshing, setIsRefreshing] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [lastUpdated, setLastUpdated] = useState<string | null>(null);
    const [liveRevision, setLiveRevision] = useState(0);
    const [dialogState, setDialogState] = useState<{
        taskId: string | null;
        open: boolean;
    }>({ taskId: null, open: false });
    const active = useRef(false);
    const loadSeqRef = useRef(0);
    const inFlight = useRef<Promise<ExecutionGraphData | null> | null>(null);

    const isCurrent = useCallback(() => active.current && getExecutionScope(useAuthStore.getState().me) === scope, [scope]);
    useLayoutEffect(() => {
        active.current = true;
        return () => {
            active.current = false;
            loadSeqRef.current += 1;
            inFlight.current = null;
        };
    }, []);

    const [nodes, setNodes, onNodesChange] = useNodesState<StudioCanvasNode>([]);
    const [edges, setEdges] = useEdgesState<Edge>([]);

    const resetCanvas = useCallback((nextNodes: StudioCanvasNode[], nextEdges: Edge[]) => {
        setNodes(nextNodes);
        setEdges(nextEdges);
    }, [setNodes, setEdges]);

    const fetchAndApply = useCallback((): Promise<ExecutionGraphData | null> => {
        if (!isCurrent()) return Promise.resolve(null);
        if (inFlight.current) return inFlight.current;
        const seq = ++loadSeqRef.current;
        const request = (async () => {
            const current = () => isCurrent() && loadSeqRef.current === seq;
            try {
                const graph = await loadExecutionGraph(executionId);
                if (!current()) return null;
                if (graph.execution.id !== executionId) throw new Error('Execution details unavailable');
                setError(null);
                setData(graph);
                resetCanvas(graph.nodes, graph.edges);
                setLastUpdated(new Date().toISOString());
                if (!graph.definition) setDialogState({ taskId: null, open: false });
                return graph;
            } catch {
                if (!current()) return null;
                setError('Failed to load execution details');
                setData(null);
                resetCanvas([], []);
                setDialogState({ taskId: null, open: false });
                setLastUpdated(null);
                return null;
            } finally {
                if (current()) {
                    inFlight.current = null;
                    setIsLoading(false);
                    setIsRefreshing(false);
                }
            }
        })();
        inFlight.current = request;
        return request;
    }, [executionId, isCurrent, resetCanvas]);

    // A stream event received while another read is in flight still deserves
    // one subsequent read. The live hook coalesces bursts into a single hint.
    const refreshFromStream = useCallback(async () => {
        if (!isCurrent()) return null;
        const pending = inFlight.current;
        if (pending && !(await pending)) return null;
        return fetchAndApply();
    }, [fetchAndApply, isCurrent]);

    const refreshExecution = useCallback(async () => {
        if (!isCurrent()) return;
        setIsRefreshing(true);
        const graph = await fetchAndApply();
        if (graph && isCurrent()) setLiveRevision(value => value + 1);
    }, [fetchAndApply, isCurrent]);

    useEffect(() => {
        void fetchAndApply();
    }, [fetchAndApply]);

    const liveEnabled = data !== null && isLiveExecutionStatus(data.execution.status);
    const liveState = useExecutionLiveUpdates({
        executionId,
        enabled: liveEnabled,
        revision: liveRevision,
        isCurrent,
        refresh: refreshFromStream,
    });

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

    if (isLoading) {
        return (
            <div className="flex h-full flex-col bg-background">
                <div role="status" className="flex flex-1 items-center justify-center gap-2 text-sm text-muted-foreground">
                    <Loader2 aria-hidden className="h-5 w-5 motion-safe:animate-spin" />
                    Loading execution details
                </div>
            </div>
        );
    }

    if (error || !data) {
        return (
            <div data-testid="execution-error-view" className="flex h-full flex-col bg-background">
                <div className="flex flex-1 flex-col items-center justify-center gap-4 p-6 text-center">
                    <XCircle aria-hidden className="h-12 w-12 text-destructive" />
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
                        className="min-h-11"
                    >
                        <RefreshCw aria-hidden className={cn('h-4 w-4', isRefreshing && 'motion-safe:animate-spin')} />
                        {data.definition ? 'Refresh' : 'Retry snapshot'}
                    </Button>
                </div>
            )}

            <div className="flex shrink-0 flex-wrap items-center justify-between gap-x-4 gap-y-1 border-b border-border bg-muted/30 px-[var(--density-page-p)] py-2 text-xs">
                <p role="status" data-testid="execution-live-status" className="flex min-h-5 min-w-0 items-center gap-2 font-medium text-foreground">
                    {!liveEnabled ? (
                        <><History className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden /> Recorded execution · manual refresh</>
                    ) : liveState === 'connected' ? (
                        <><Radio className="h-4 w-4 shrink-0 text-primary" aria-hidden /> Live updates connected</>
                    ) : liveState === 'stopped' ? (
                        <><WifiOff className="h-4 w-4 shrink-0 text-warning" aria-hidden /> Live updates paused · refresh to reconnect</>
                    ) : liveState === 'retrying' ? (
                        <><RadioTower className="h-4 w-4 shrink-0 text-warning" aria-hidden /> Reconnecting · showing last recorded data</>
                    ) : (
                        <><Loader2 className="h-4 w-4 shrink-0 motion-safe:animate-spin text-muted-foreground" aria-hidden /> Connecting live updates</>
                    )}
                </p>
                {lastUpdated && (
                    <span className="text-muted-foreground tabular-nums">
                        {isRefreshing ? 'Refreshing · ' : ''}Last refreshed <time dateTime={lastUpdated} title={new Date(lastUpdated).toLocaleString()}>{new Date(lastUpdated).toLocaleTimeString()}</time>
                    </span>
                )}
            </div>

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
                            if (!isCurrent()) return;
                            if (!id) {
                                setDialogState({ taskId: null, open: false });
                                return;
                            }
                            setDialogState({ taskId: id, open: true });
                        }}
                        onTaskDelete={noop}
                        onTidyUp={noop}
                    />

                    <TaskExecutionDialog
                        open={dialogState.open}
                        taskId={dialogState.taskId}
                        definition={data.definition}
                        execution={data.execution}
                        taskExecutions={data.taskExecutions}
                        onOpenChange={(open) => {
                            if (isCurrent()) setDialogState(prev => ({ ...prev, open }));
                        }}
                        onRefresh={() => void refreshExecution()}
                    />
                </div>
            )}
        </div>
    );
}
