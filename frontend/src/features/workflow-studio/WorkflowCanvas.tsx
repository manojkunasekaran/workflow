import { useCallback, useEffect, useMemo, useRef } from 'react';
import {
    ReactFlow,
    Panel,
    useEdgesState,
    useNodesState,
    type Connection,
    type Edge,
    type EdgeChange,
    type Node,
    type NodeChange,
    type ReactFlowInstance,
    ReactFlowProvider,
    SelectionMode
} from '@xyflow/react';
import { BrushCleaning, Minus, Plus, Undo2, Redo2 } from 'lucide-react';
import { useStore } from 'zustand';
import { useWorkflowStore } from '@/features/workflow-studio/store/workflowStore';
import { Hint } from '@/components/ui/hint';
import { TaskNode } from '@/features/workflow-studio/nodes/TaskNode';
import { StartNode } from '@/features/workflow-studio/nodes/StartNode';
import { RouteEdge } from '@/features/workflow-studio/edges/RouteEdge';
import { ChainEdge } from '@/features/workflow-studio/edges/ChainEdge';
import { CanvasActionsContext } from '@/features/workflow-studio/CanvasActionsContext';

import type { StudioTaskType } from '@/features/workflow-studio/constants/taskPalette';
import { STUDIO_TASK_DRAG_MIME } from '@/features/workflow-studio/constants/studioDrag';
import {
    ADD_TASK_NODE_ID,
    WORKFLOW_START_ID,
} from '@/features/workflow-studio/constants/studioCanvas';
import {
    STUDIO_EDGE_CLASS,
    STUDIO_SEQUENCE_STROKE,
    studioEdgeMarkerEnd,
    studioRouteMarkerEnd,
} from '@/features/workflow-studio/edges/studioEdgeTheme';
import {
    getMainSpineIdsFromEdges
} from '@/features/workflow-studio/lib/branchFlow';
import type { StudioCanvasNode } from '@/features/workflow-studio/lib/workflowGraph';
import { isValidStudioConnection } from '@/features/workflow-studio/lib/workflowGraph';
import type { TaskNodeData } from '@/features/workflow-studio/nodes/TaskNode';
import {
    mergeDisplayEdges,
    resolveTaskOutputViews,
} from '@/features/workflow-studio/lib/graphRouting';
import {
    inlineAddKey,
    isStubEdgeId,
    resolveInlineAddHandles,
    shouldShowStartAdd,
} from '@/features/workflow-studio/lib/branchAddStubs';
import { isRouteEdgeId, isBranchChainEdgeId } from '@/features/workflow-studio/lib/graphHandles';
import { classifyStudioEdge } from '@/features/workflow-studio/lib/studioEdgeActions';
import type { RouteEdgeData } from '@/features/workflow-studio/lib/pluginWiringRuntime';
import type { TaskParameterErrors } from '@/features/workflow-studio/task-type-schema/types';
import type { ExecutionNodeStatus } from '@/features/executions/lib/executionNodeStatus';
import { STUDIO_NODE_ORIGIN } from '@/features/workflow-studio/constants/taskNodeLayout';
import { cn } from '@/lib/utils';

const CANVAS_TOOL_BUTTON_CLASS = cn(
    'flex h-9 w-9 shrink-0 items-center justify-center rounded-md border border-border bg-card text-foreground shadow-sm',
    '[@media(pointer:coarse)]:h-11 [@media(pointer:coarse)]:w-11',
    'transition-colors enabled:hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background',
    'disabled:opacity-50 disabled:cursor-not-allowed',
);

/** Same fit-view glyph as React Flow's built-in Controls. */
function FitViewIcon({ className }: { className?: string }) {
    return (
        <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 30" className={className} aria-hidden>
            <path
                fill="currentColor"
                d="M3.692 4.63c0-.53.4-.938.939-.938h5.215V0H4.708C2.13 0 0 2.054 0 4.63v5.216h3.692V4.631zM27.354 0h-5.2v3.692h5.17c.53 0 .984.4.984.939v5.215H32V4.631A4.624 4.624 0 0027.354 0zm.954 24.83c0 .532-.4.94-.939.94h-5.215v3.768h5.215c2.577 0 4.631-2.13 4.631-4.707v-5.139h-3.692v5.139zm-23.677.94c-.531 0-.939-.4-.939-.94v-5.138H0v5.139c0 2.577 2.13 4.707 4.708 4.707h5.138V25.77H4.631z"
            />
        </svg>
    );
}

const nodeTypes = {
    start: StartNode,
    task: TaskNode,
};

const edgeTypes = {
    route: RouteEdge,
    studioChain: ChainEdge,
};

import type { TriggerConfig } from '@/types/api';

interface WorkflowCanvasProps {
    nodes: StudioCanvasNode[];
    /** Authoritative store nodes for fork/converge route edges; avoids stale config-draft overlay. */
    edgeTopologyNodes?: StudioCanvasNode[];
    /** Ignores position-only canvas updates for display edge rebuilds. */
    topologyFingerprint?: string;
    chainEdges: Edge[];
    readOnly?: boolean;
    triggerConfig?: TriggerConfig;
    /** Allow node click â†’ onTaskSelect while read-only (execution observability). */
    enableTaskSelection?: boolean;
    executionNodeStatuses?: Map<string, ExecutionNodeStatus>;
    taskValidationErrors?: Map<string, TaskParameterErrors>;
    onNodesChange: (changes: NodeChange<StudioCanvasNode>[]) => void;
    onChainEdgesChange: (changes: EdgeChange[]) => void;
    onGraphConnect: (connection: Connection) => void;
    onRouteEdgeRemove: (edge: Edge) => void;
    onStartNodeClick?: () => void;
    onAddTaskClick: () => void;
    onBranchAddClick: (sourceTaskId: string, sourceHandle: string) => void;
    onEdgeInsert: (edge: Edge) => void;
    onEdgeDelete: (edge: Edge) => void;
    onTaskSelect: (taskId: string) => void;
    onTaskDelete: (taskId: string) => void;
    onTidyUp: () => void;
    onTaskDrop?: (typeOrPayload: string, position: { x: number; y: number }) => void;
}

function WorkflowCanvasInner({
    nodes,
    edgeTopologyNodes,
    topologyFingerprint,
    chainEdges,
    readOnly = false,
    triggerConfig,
    enableTaskSelection = false,
    executionNodeStatuses,
    taskValidationErrors,
    onNodesChange,
    onChainEdgesChange,
    onGraphConnect,
    onRouteEdgeRemove,
    onStartNodeClick,
    onAddTaskClick,
    onBranchAddClick,
    onEdgeInsert,
    onEdgeDelete,
    onTaskSelect,
    onTaskDelete,
    onTidyUp,
    onTaskDrop,
}: WorkflowCanvasProps) {
    const reactFlowWrapper = useRef<HTMLDivElement>(null);
    const reactFlowInstance = useRef<ReactFlowInstance<StudioCanvasNode, Edge> | null>(null);
    
    const hasFitViewRef = useRef(false);

    // Pull Zundo temporal state to disable buttons when there is no history
    const pastStatesLength = useStore(useWorkflowStore.temporal, (state) => state.pastStates.length);
    const futureStatesLength = useStore(useWorkflowStore.temporal, (state) => state.futureStates.length);
    const canUndo = pastStatesLength > 0;
    const canRedo = futureStatesLength > 0;

    const displayNodes = useMemo((): StudioCanvasNode[] => {
        const spineIds = getMainSpineIdsFromEdges(nodes, chainEdges);
        const spineSet = new Set(spineIds);
        const branchChainOut = new Set(
            chainEdges.filter((edge) => isBranchChainEdgeId(edge.id)).map((edge) => edge.source),
        );

        const addHandleKeys = resolveInlineAddHandles(nodes, chainEdges);
        const showStartAdd = shouldShowStartAdd(nodes, chainEdges);
        return nodes
            .filter((node) => node.id !== ADD_TASK_NODE_ID)
            .map((node) => {
                if (node.id === WORKFLOW_START_ID) {
                    return {
                        ...node,
                        data: { 
                            ...(node.data as { label: string }), 
                            showAdd: showStartAdd,
                            triggerConfig: triggerConfig
                        },
                    };
                }
                if (node.type !== 'task') return node;
                const taskNode = node as Node<TaskNodeData>;
                const isToolNode = chainEdges.some(
                    (edge) => edge.target === node.id && edge.sourceHandle === 'tools'
                );
                const addHandleIds = [...resolveTaskOutputViews(taskNode.data).outputs]
                    .map((output) => output.handleId)
                    .filter((handleId) => addHandleKeys.has(inlineAddKey(node.id, handleId)));
                return {
                    ...taskNode,
                    data: {
                        ...taskNode.data,
                        studioGraph: {
                            onMainSpine: spineSet.has(node.id),
                            hasBranchChainOut: branchChainOut.has(node.id),
                            isToolNode,
                            validationErrors: taskValidationErrors?.get(node.id),
                            addHandleIds,
                            executionStatus: executionNodeStatuses?.get(node.id),
                        },
                    },
                };
            });
    }, [chainEdges, executionNodeStatuses, nodes, taskValidationErrors, triggerConfig]);

    const topologyNodes = edgeTopologyNodes ?? nodes;

    const displayEdges = useMemo((): Edge[] => {
        const merged = mergeDisplayEdges(chainEdges, topologyNodes);
        return merged.map((edge) => {
            const routeData = edge.data as RouteEdgeData | undefined;
            const routeKind = routeData?.routeKind;
            const isStubToAdd = edge.target === ADD_TASK_NODE_ID;
            const markerEnd =
                edge.markerEnd ??
                (isStubToAdd
                    ? undefined
                    : edge.type === 'route'
                      ? studioRouteMarkerEnd(routeKind)
                      : studioEdgeMarkerEnd(STUDIO_SEQUENCE_STROKE));

            return {
                ...edge,
                markerEnd,
                data: {
                    ...(edge.data ?? {}),
                    studioActionKind: classifyStudioEdge(edge, topologyNodes, chainEdges),
                },
            };
        });
    }, [chainEdges, topologyFingerprint, topologyNodes]);

    const [rfNodes, setRfNodes, onRfNodesChange] = useNodesState(displayNodes);
    const [rfEdges, setRfEdges, onRfEdgesChange] = useEdgesState(displayEdges);

    useEffect(() => {
        setRfNodes(displayNodes);
    }, [displayNodes, setRfNodes]);

    useEffect(() => {
        setRfEdges(displayEdges);
    }, [displayEdges, setRfEdges]);

    const canvasActions = useMemo(
        () => ({
            onAddTaskClick: readOnly ? undefined : onAddTaskClick,
            onBranchAddClick: readOnly ? undefined : onBranchAddClick,
            onEdgeInsert: readOnly ? undefined : onEdgeInsert,
            onEdgeDelete: readOnly ? undefined : onEdgeDelete,
            onTaskEdit: readOnly ? undefined : onTaskSelect,
            onTaskDelete: readOnly ? undefined : onTaskDelete,
            onStartNodeClick: readOnly ? undefined : onStartNodeClick,
            readOnly,
        }),
        [onAddTaskClick, onBranchAddClick, onEdgeDelete, onEdgeInsert, onStartNodeClick, onTaskDelete, onTaskSelect, readOnly],
    );

    const handleInit = useCallback((instance: ReactFlowInstance<StudioCanvasNode, Edge>) => {
        reactFlowInstance.current = instance;
        if (!hasFitViewRef.current) {
            instance.fitView({ padding: 0.2, maxZoom: 1 });
            hasFitViewRef.current = true;
        }
    }, []);

    const handleDragOver = useCallback((event: React.DragEvent) => {
        if (!event.dataTransfer.types.includes(STUDIO_TASK_DRAG_MIME)) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = 'copy';
    }, []);

    const handleDrop = useCallback(
        (event: React.DragEvent) => {
            event.preventDefault();
            if (readOnly || !onTaskDrop) return;

            const type = event.dataTransfer.getData(STUDIO_TASK_DRAG_MIME) as StudioTaskType;
            if (!type) return;

            const instance = reactFlowInstance.current;
            if (!instance) return;

            const position = instance.screenToFlowPosition({
                x: event.clientX,
                y: event.clientY,
            });
            onTaskDrop(type, position);
        },
        [onTaskDrop, readOnly],
    );

    const handleNodeClick = useCallback(
        (_: React.MouseEvent, node: StudioCanvasNode) => {
            if (readOnly && !enableTaskSelection) return;
            if (node.type === 'task') {
                onTaskSelect(node.id);
            }
        },
        [enableTaskSelection, onTaskSelect, readOnly],
    );

    const handlePaneClick = useCallback(() => {
        if (readOnly && !enableTaskSelection) return;
        onTaskSelect('');
    }, [enableTaskSelection, onTaskSelect, readOnly]);

    const handleNodesChange = useCallback(
        (changes: NodeChange<StudioCanvasNode>[]) => {
            onRfNodesChange(changes);
            const filtered = changes.filter((change) => {
                if (change.type !== 'remove') return true;
                return change.id !== WORKFLOW_START_ID && change.id !== ADD_TASK_NODE_ID;
            });
            if (filtered.length > 0) onNodesChange(filtered);
        },
        [onNodesChange, onRfNodesChange],
    );

    const handleEdgesChange = useCallback(
        (changes: EdgeChange[]) => {
            if (readOnly) return;

            onRfEdgesChange(changes);

            const routeRemovals = changes.filter(
                (change) => change.type === 'remove' && isRouteEdgeId(change.id),
            );
            const chainChanges = changes.filter((change) => {
                if ('id' in change && isStubEdgeId(change.id)) return false;
                if (change.type !== 'remove') return true;
                return !isRouteEdgeId(change.id);
            });

            for (const removal of routeRemovals) {
                if (removal.type !== 'remove') continue;
                const edge = rfEdges.find((item) => item.id === removal.id);
                if (edge && !edge.id.includes('stub:')) onRouteEdgeRemove(edge);
            }

            if (chainChanges.length > 0) {
                onChainEdgesChange(chainChanges);
            }
        },
        [onChainEdgesChange, onRouteEdgeRemove, onRfEdgesChange, readOnly, rfEdges],
    );

    const handleConnect = useCallback(
        (connection: Connection) => {
            if (readOnly) return;
            onGraphConnect(connection);
        },
        [onGraphConnect, readOnly],
    );

    const isValidConnection = useCallback(
        (connection: Edge | Connection) => {
            if (readOnly) return false;
            const { source, target, sourceHandle, targetHandle } = connection;
            if (!source || !target || source === target) return false;
            if (!sourceHandle || !targetHandle) return false;
            return isValidStudioConnection({ source, target, sourceHandle, targetHandle }, nodes, chainEdges);
        },
        [chainEdges, nodes, readOnly],
    );

    return (
        <CanvasActionsContext.Provider value={canvasActions}>
            <div ref={reactFlowWrapper} className="relative h-full w-full studio-dot-grid">
                <ReactFlow
                nodes={rfNodes}
                edges={rfEdges}
                onInit={handleInit}
                onNodesChange={readOnly ? undefined : handleNodesChange}
                onEdgesChange={readOnly ? undefined : handleEdgesChange}
                onConnect={handleConnect}
                isValidConnection={isValidConnection}
                onNodeClick={handleNodeClick}
                onPaneClick={handlePaneClick}
                onDragOver={handleDragOver}
                onDrop={handleDrop}
                nodeTypes={nodeTypes}
                edgeTypes={edgeTypes}
                nodesDraggable={!readOnly}
                nodesConnectable={!readOnly}
                edgesReconnectable={false}
                deleteKeyCode={readOnly ? null : 'Backspace'}
                elementsSelectable
                panOnScroll
                selectionOnDrag={!readOnly}
                selectionMode={SelectionMode.Partial}
                panOnDrag={!readOnly ? [1, 2] : true}
                defaultEdgeOptions={{
                    type: 'studioChain',
                    className: STUDIO_EDGE_CLASS,
                    markerEnd: studioEdgeMarkerEnd(STUDIO_SEQUENCE_STROKE),
                }}
                nodeOrigin={STUDIO_NODE_ORIGIN}
                proOptions={{ hideAttribution: true }}
                className={cn(readOnly && 'opacity-95')}
            >
                <Panel
                    position="bottom-left"
                    role="group"
                    aria-label="Canvas controls"
                    className="flex flex-wrap items-center gap-2"
                    style={{ margin: 12, maxWidth: 'calc(100% - 24px)' }}
                >
                    <Hint content="Zoom in">
                        <button
                            type="button"
                            onClick={() => reactFlowInstance.current?.zoomIn()}
                            aria-label="Zoom in"
                            className={CANVAS_TOOL_BUTTON_CLASS}
                        >
                            <Plus className="h-4 w-4" strokeWidth={2.25} />
                        </button>
                    </Hint>
                    <Hint content="Zoom out">
                        <button
                            type="button"
                            onClick={() => reactFlowInstance.current?.zoomOut()}
                            aria-label="Zoom out"
                            className={CANVAS_TOOL_BUTTON_CLASS}
                        >
                            <Minus className="h-4 w-4" strokeWidth={2.25} />
                        </button>
                    </Hint>
                    <Hint content="Fit view">
                        <button
                            type="button"
                            onClick={() => reactFlowInstance.current?.fitView({ padding: 0.2, maxZoom: 1 })}
                            aria-label="Fit view"
                            className={CANVAS_TOOL_BUTTON_CLASS}
                        >
                            <FitViewIcon className="h-3.5 w-4" />
                        </button>
                    </Hint>
                    {!readOnly ? (
                        <Hint content="Tidy up - auto-arrange the canvas">
                            <button
                                type="button"
                                onClick={onTidyUp}
                                aria-label="Tidy up - auto-arrange the canvas"
                                className={CANVAS_TOOL_BUTTON_CLASS}
                            >
                                <BrushCleaning className="h-4 w-4" strokeWidth={2.25} />
                            </button>
                        </Hint>
                    ) : null}
                    {!readOnly ? (
                        <>
                            <Hint content="Undo (Ctrl+Z)">
                                <button
                                    type="button"
                                    onClick={() => useWorkflowStore.temporal.getState().undo()}
                                    disabled={!canUndo}
                                    aria-label="Undo"
                                    className={CANVAS_TOOL_BUTTON_CLASS}
                                >
                                    <Undo2 className="h-4 w-4" strokeWidth={2.25} />
                                </button>
                            </Hint>
                            <Hint content="Redo (Ctrl+Y)">
                                <button
                                    type="button"
                                    onClick={() => useWorkflowStore.temporal.getState().redo()}
                                    disabled={!canRedo}
                                    aria-label="Redo"
                                    className={CANVAS_TOOL_BUTTON_CLASS}
                                >
                                    <Redo2 className="h-4 w-4" strokeWidth={2.25} />
                                </button>
                            </Hint>
                        </>
                    ) : null}
                </Panel>
                </ReactFlow>
            </div>
        </CanvasActionsContext.Provider>
    );
}

export function WorkflowCanvas(props: WorkflowCanvasProps) {
    return (
        <ReactFlowProvider>
            <WorkflowCanvasInner {...props} />
        </ReactFlowProvider>
    );
}

