import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useBlocker, useLocation, useNavigate, useParams } from 'react-router-dom';
import type { Connection, Edge, NodeChange } from '@xyflow/react';
import { getApiErrorMessage } from '@/api/apiErrors';
import { workflowApi } from '@/api/workflowApi';
import { executionApi } from '@/api/executionApi';
import type {
    RestoreWorkflowVersionRequest,
    RestoreWorkflowVersionResponse,
    WorkflowDefinition,
    WorkflowVersionSummary,
} from '@/types/api';
import { StudioHeader } from '@/features/workflow-studio/StudioHeader';
import { WorkflowCanvas } from '@/features/workflow-studio/WorkflowCanvas';
import { PublishWorkflowDialog } from '@/features/workflow-studio/PublishWorkflowDialog';
import { UnpublishWorkflowDialog } from '@/features/workflow-studio/UnpublishWorkflowDialog';
import { VersionHistoryDrawer } from '@/features/workflow-studio/VersionHistoryDrawer';
import { RestoreVersionDialog } from '@/features/workflow-studio/RestoreVersionDialog';
import { useWorkflowStore } from '@/features/workflow-studio/store/workflowStore';
import { TaskConfigDialog } from '@/features/workflow-studio/TaskConfigDialog';
import { StudioTaskCatalog } from '@/features/workflow-studio/StudioTaskCatalog';
import {
    applyRouteEdgeRemoval,
} from '@/features/workflow-studio/lib/graphRouting';
import {
    EMPTY_WORKFLOW,
    TASK_PALETTE,
    type StudioTaskType,
} from '@/features/workflow-studio/constants/taskPalette';
import {
    addBranchTask,
    appendBranchChainTask,
    appendJoinAtBranchEnd,
    appendTaskToChainOrBranch,
    applyStudioConnection,
    buildCanvasTopologyFingerprint,
    buildCanvasValidationSignature,
    definitionToFlow,
    findFirstTaskValidationError,
    flowToDefinition,
    getOrderedTaskIds,
    getTaskNodes,
    nextTaskId,
    placeDetachedTask,
    removeTaskFromChain,
    syncWorkflowLayout,
    tidyUpWorkflowGraph,
    updateTaskInChain,
    type StudioCanvasNode
} from '@/features/workflow-studio/lib/workflowGraph';
import { getTaskTypePlugin } from '@/features/workflow-studio/task-type-schema/registry';
import type { TaskParameterErrors } from '@/features/workflow-studio/task-type-schema/types';
import { injectParameterType, validateTaskParameters } from '@/features/workflow-studio/task-type-schema/utils';
import type { TaskNodeData } from '@/features/workflow-studio/nodes/TaskNode';
import { AlertTriangle, Loader2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from '@/components/ui/confirm-dialog';
import { ExecutionView } from '@/features/executions/ExecutionView';
import { WORKFLOW_START_ID, ADD_TASK_NODE_ID } from '@/features/workflow-studio/constants/studioCanvas';
import {
    getMainSpineIdsFromEdges,
    isMainSpineTerminated,
    taskTypeById,
} from '@/features/workflow-studio/lib/branchFlow';
import { MAIN_OUT, ITER_LOOP_OUT } from '@/features/workflow-studio/lib/graphHandles';
import { isIteratorLoopHandle, syncAllIteratorLoopBodies } from '@/features/workflow-studio/lib/iteratorLoopSync';
import { ITERATOR_NESTED_TYPES } from '@/features/workflow-studio/task-type-schema/iteratorTask';
import { nextTaskDisplayName, nextCustomDisplayName } from '@/features/workflow-studio/lib/taskDisplayName';
import {
    deleteStudioEdge,
    insertTaskOnStudioEdge,
} from '@/features/workflow-studio/lib/studioEdgeActions';
import { TriggerConfigDialog } from '@/features/workflow-studio/task-config/TriggerConfigDialog';
import { AssignIntegrationDialog } from '@/features/workflow-studio/AssignIntegrationDialog';
import { UseCaseInsightsSheet } from '@/features/integrations/components/UseCaseInsightsSheet';
import { Sheet, SheetContent, SheetHeader, SheetTitle } from '@/components/ui/sheet';
import { WorkflowFormSubmissionsPanel } from '@/features/forms/WorkflowFormSubmissionsPanel';

export type StudioMode = 'design' | 'inspect';

function mergeServerWorkflowMetadata(
    prev: WorkflowDefinition | null,
    server: WorkflowDefinition,
    fallbackId?: string | null,
): WorkflowDefinition {
    if (!prev) return server;
    return {
        ...prev,
        id: server.id ?? fallbackId ?? prev.id,
        createdAt: server.createdAt ?? prev.createdAt,
        updatedAt: server.updatedAt ?? prev.updatedAt,
        status: server.status,
        draftVersion: server.draftVersion,
        publishedVersion: server.publishedVersion,
        hasUnpublishedChanges: server.hasUnpublishedChanges,
    };
}

export default function WorkflowStudioPage() {
    const { id: routeId } = useParams();
    const navigate = useNavigate();
    const location = useLocation();
    const isNew = routeId === 'new';
    const [workflowId, setWorkflowId] = useState<string | null>(isNew ? null : (routeId ?? null));
    const [workflowName, setWorkflowName] = useState(EMPTY_WORKFLOW.name);
    const [mode, setMode] = useState<StudioMode>('design');
    const [isLoading, setIsLoading] = useState(true);
    const [isSaving, setIsSaving] = useState(false);
    const [isRunning, setIsRunning] = useState(false);
    const [isDirty, setIsDirty] = useState(true);
    const [message, setMessage] = useState<string | null>(null);
    const [leaveConfirmOpen, setLeaveConfirmOpen] = useState(false);
    const [catalogOpen, setCatalogOpen] = useState(false);
    const [catalogAddIntent, setCatalogAddIntent] = useState(false);
    const [creatingTask, setCreatingTask] = useState<TaskNodeData | null>(null);
    const [selectedTaskId, setSelectedTaskId] = useState<string | null>(null);
    const [configOpen, setConfigOpen] = useState(false);
    const [configNameFocusTaskId, setConfigNameFocusTaskId] = useState<string | null>(null);
    const [triggerDialogOpen, setTriggerDialogOpen] = useState(false);
    const [assignIntegrationOpen, setAssignIntegrationOpen] = useState(false);
    const [useCaseInsightsOpen, setUseCaseInsightsOpen] = useState(false);
    const [formSubmissionsOpen, setFormSubmissionsOpen] = useState(false);
    const [configDraft, setConfigDraft] = useState<TaskNodeData | null>(null);
    const [pendingBranchWire, setPendingBranchWire] = useState<{
        sourceTaskId: string;
        sourceHandle: string;
    } | null>(null);
    const [pendingEdgeInsert, setPendingEdgeInsert] = useState<Edge | null>(null);
    const [savedDefinition, setSavedDefinition] = useState<WorkflowDefinition | null>(null);
    const [lastExecutionId, setLastExecutionId] = useState<string | null>(null);
    const [isPublishing, setIsPublishing] = useState(false);
    const [isUnpublishing, setIsUnpublishing] = useState(false);
    const [isRestoring, setIsRestoring] = useState(false);
    const [publishDialogOpen, setPublishDialogOpen] = useState(false);
    const [unpublishDialogOpen, setUnpublishDialogOpen] = useState(false);
    const [historyDrawerOpen, setHistoryDrawerOpen] = useState(false);
    const [historyRefreshKey, setHistoryRefreshKey] = useState(0);
    const [restoreTargetVersion, setRestoreTargetVersion] =
        useState<WorkflowVersionSummary | null>(null);

    const skipNextLoadRef = useRef(false);
    const loadGenerationRef = useRef(0);
    const persistGenerationRef = useRef(0);
    const allowNavigationRef = useRef(false);
    const activeMutationRef = useRef(false);
    const dirtyEpochRef = useRef(0);

    const { nodes, edges, onNodesChange, onEdgesChange, setCanvasState, resetCanvas } =
        useWorkflowStore();

    // Make sure we initialize the store with EMPTY_WORKFLOW once on mount if empty
    useEffect(() => {
        const currentNodes = useWorkflowStore.getState().nodes;
        if (currentNodes.length === 0) {
            const initial = definitionToFlow(EMPTY_WORKFLOW);
            useWorkflowStore.getState().resetCanvas(initial.nodes, initial.edges);
            useWorkflowStore.temporal.getState().clear();
        }

        // Whenever an undo/redo happens (user performs action), mark the page as dirty
        const unsub = useWorkflowStore.temporal.subscribe((state, prevState) => {
            if (state.pastStates.length > prevState.pastStates.length) {
                dirtyEpochRef.current += 1;
                setIsDirty(true);
            }
        });
        return () => unsub();
    }, []);

    const applyDefinition = useCallback(
        (definition: WorkflowDefinition, options?: { markDirty?: boolean }) => {
            const { nodes: nextNodes, edges: nextEdges } = definitionToFlow(definition);
            const layoutRepaired = nextNodes.some((node) => {
                const stored = definition.layout?.[node.id];
                if (!stored?.x || !stored?.y || !node.position) return false;
                return (
                    Math.abs(stored.x - node.position.x) > 1 ||
                    Math.abs(stored.y - node.position.y) > 1
                );
            });
            const nextDirty = options?.markDirty ?? layoutRepaired;
            resetCanvas(nextNodes, nextEdges);
            useWorkflowStore.temporal.getState().clear();
            const epochAtApply = ++dirtyEpochRef.current;
            setIsDirty(nextDirty);
            // Clear history after loading a workflow unless the user edited or another definition was applied before macrotask runs
            setTimeout(() => {
                if (dirtyEpochRef.current === epochAtApply) {
                    useWorkflowStore.temporal.getState().clear();
                    setIsDirty(nextDirty);
                }
            }, 0);
            setWorkflowName(definition.name);
            setWorkflowId(definition.id ?? null);
            setSavedDefinition(definition);
        },
        [resetCanvas],
    );

    useEffect(() => {
        const generation = ++loadGenerationRef.current;

        const load = async () => {
            try {
                if (skipNextLoadRef.current && routeId && routeId !== 'new') {
                    skipNextLoadRef.current = false;
                    setWorkflowId(routeId);
                    setIsLoading(false);
                    return;
                }

                setIsLoading(true);
                setMessage(null);
                setConfigOpen(false);
                setConfigNameFocusTaskId(null);
                setCatalogOpen(false);
                setCreatingTask(null);
                setSelectedTaskId(null);
                setMode('design');

                if (isNew) {
                    if (generation !== loadGenerationRef.current) return;
                    const templateDefinition = (
                        location.state as { templateDefinition?: WorkflowDefinition } | null
                    )?.templateDefinition;
                    applyDefinition(templateDefinition ?? EMPTY_WORKFLOW, { markDirty: true });
                    setWorkflowId(null);
                    setIsDirty(true);
                    return;
                }

                if (!routeId) {
                    allowNavigationRef.current = true;
                    navigate('/workflows', { replace: true });
                    return;
                }

                const definition = await workflowApi.getById(routeId);
                if (generation !== loadGenerationRef.current) return;
                applyDefinition(definition);
            } catch (error) {
                if (generation !== loadGenerationRef.current) return;
                console.error('Failed to load workflow', error);
                setMessage('Failed to load workflow');
                allowNavigationRef.current = true;
                navigate('/workflows', { replace: true });
            } finally {
                if (generation === loadGenerationRef.current) {
                    setIsLoading(false);
                }
            }
        };

        load();
    }, [routeId, isNew, location.state, navigate, applyDefinition]);

    const selectedTask = useMemo((): TaskNodeData | null => {
        if (creatingTask && selectedTaskId === creatingTask.taskId) {
            return creatingTask;
        }
        const node = getTaskNodes(nodes).find((item) => item.id === selectedTaskId);
        return node?.data ?? null;
    }, [creatingTask, nodes, selectedTaskId]);

    const workflowTasksForConfig = useMemo(
        () =>
            getTaskNodes(nodes).map((node) => ({
                taskId: node.data.taskId,
                type: node.data.type,
                displayName: (node.data as TaskNodeData).displayName,
                parameters: node.data.parameters,
            })),
        [nodes],
    );

    const catalogAllowedTypes = useMemo((): StudioTaskType[] | undefined => {
        if (!pendingBranchWire) return undefined;
        if (isIteratorLoopHandle(pendingBranchWire.sourceHandle)) {
            return [...ITERATOR_NESTED_TYPES];
        }
        return undefined;
    }, [pendingBranchWire]);

    const taskOrderForConfig = useMemo(
        () => getOrderedTaskIds(nodes, edges),
        [nodes, edges],
    );

    const canvasNodes = useMemo((): StudioCanvasNode[] => {
        if (!configOpen || !configDraft) return nodes;
        return nodes.map((node) => {
            if (node.type !== 'task' || node.id !== configDraft.taskId) return node;
            return { ...node, data: configDraft };
        });
    }, [configDraft, configOpen, nodes]);

    const canvasValidationSignature = useMemo(
        () => buildCanvasValidationSignature(canvasNodes, edges),
        [canvasNodes, edges],
    );

    const canvasTopologyFingerprint = useMemo(
        () => buildCanvasTopologyFingerprint(nodes, edges),
        [nodes, edges],
    );

    const taskValidationErrors = useMemo(() => {
        const syncedNodes = syncAllIteratorLoopBodies(canvasNodes, edges);
        const workflowTasks = getTaskNodes(syncedNodes).map((node) => ({
            taskId: node.data.taskId,
            type: node.data.type,
            displayName: (node.data as TaskNodeData).displayName,
            parameters: node.data.parameters,
        }));
        const taskOrder = taskOrderForConfig;
        const errorsByTaskId = new Map<string, TaskParameterErrors>();

        for (const node of getTaskNodes(syncedNodes)) {
            const plugin = getTaskTypePlugin(node.data.type);
            if (!plugin) continue;
            const { errors } = validateTaskParameters(plugin, node.data.parameters, {
                workflowTasks,
                taskOrder,
                currentTaskId: node.data.taskId,
                isNewTask: creatingTask?.taskId === node.data.taskId,
            });
            if (Object.keys(errors).length > 0) {
                errorsByTaskId.set(node.data.taskId, errors);
            }
        }
        return errorsByTaskId;
    }, [canvasValidationSignature, creatingTask?.taskId, taskOrderForConfig, workflowTasksForConfig]);

    const markDirty = useCallback(() => {
        dirtyEpochRef.current += 1;
        setIsDirty(true);
    }, []);

    const shouldBlockLeave = useCallback(
        ({
            currentLocation,
            nextLocation,
        }: {
            currentLocation: { pathname: string };
            nextLocation: { pathname: string };
        }) => {
            if (!isDirty || allowNavigationRef.current) return false;
            return currentLocation.pathname !== nextLocation.pathname;
        },
        [isDirty],
    );

    const blocker = useBlocker(shouldBlockLeave);

    useEffect(() => {
        if (blocker.state === 'blocked') {
            setLeaveConfirmOpen(true);
        }
    }, [blocker.state]);

    useEffect(() => {
        allowNavigationRef.current = false;
    }, [location.pathname]);

    useEffect(() => {
        const handleKeyDown = (e: KeyboardEvent) => {
            // Check if we are typing in an input or textarea
            const target = e.target as HTMLElement;
            if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA')) {
                return;
            }

            if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.key.toLowerCase() === 'z') {
                e.preventDefault();
                useWorkflowStore.temporal.getState().undo();
            } else if (
                ((e.ctrlKey || e.metaKey) && e.shiftKey && e.key.toLowerCase() === 'z') ||
                ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'y')
            ) {
                e.preventDefault();
                useWorkflowStore.temporal.getState().redo();
            }
        };

        document.addEventListener('keydown', handleKeyDown);
        return () => document.removeEventListener('keydown', handleKeyDown);
    }, []);

    useEffect(() => {
        if (!isDirty) return;

        const handleBeforeUnload = (event: BeforeUnloadEvent) => {
            event.preventDefault();
            event.returnValue = '';
        };

        window.addEventListener('beforeunload', handleBeforeUnload);
        return () => window.removeEventListener('beforeunload', handleBeforeUnload);
    }, [isDirty]);

    const dismissTaskConfig = useCallback(() => {
        setConfigOpen(false);
        setConfigNameFocusTaskId(null);
        setCreatingTask(null);
        setSelectedTaskId(null);
        setConfigDraft(null);
    }, []);

    const handleGraphConnect = useCallback(
        (connection: Connection) => {
            const workingNodes: StudioCanvasNode[] = configDraft
                ? nodes.map((node) => {
                      if (node.type !== 'task' || node.id !== configDraft.taskId) return node;
                      return { ...node, data: configDraft };
                  })
                : nodes;
            const result = applyStudioConnection(connection, workingNodes, edges);
            if (result) {
                const syncedNodes = syncAllIteratorLoopBodies(result.nodes, result.edges);
                setCanvasState({ nodes: syncedNodes, edges: result.edges });
                if (configDraft) {
                    const updated = syncedNodes.find((node) => node.id === configDraft.taskId);
                    if (updated?.type === 'task') {
                        setConfigDraft(updated.data as TaskNodeData);
                    }
                }
                markDirty();
            }
        },
        [configDraft, edges, markDirty, nodes, setCanvasState],
    );

    const handleRouteEdgeRemove = useCallback(
        (edge: Edge) => {
            const workingNodes: StudioCanvasNode[] = configDraft
                ? nodes.map((node) => {
                      if (node.type !== 'task' || node.id !== configDraft.taskId) return node;
                      return { ...node, data: configDraft };
                  })
                : nodes;
            const nextNodes = applyRouteEdgeRemoval(edge, workingNodes, edges);
            if (nextNodes) {
                const { nodes: laid, edges: chain } = syncWorkflowLayout(nextNodes, edges);
                const synced = syncAllIteratorLoopBodies(laid, chain);
                setCanvasState({ nodes: synced, edges: chain });
                if (edge.source && configDraft?.taskId === edge.source) {
                    const updated = nextNodes.find((node) => node.id === edge.source);
                    if (updated?.type === 'task') {
                        setConfigDraft(updated.data as TaskNodeData);
                    }
                }
                markDirty();
            }
        },
        [configDraft, edges, markDirty, nodes, setCanvasState],
    );

    const handleNodesChange = useCallback(
        (changes: NodeChange<StudioCanvasNode>[]) => {
            const filtered = changes.filter((change) => {
                if (change.type !== 'remove') return true;
                return (
                    change.id !== WORKFLOW_START_ID &&
                    change.id !== ADD_TASK_NODE_ID &&
                    !getTaskNodes(nodes).some((node) => node.id === change.id)
                );
            });
            
            const isStructural = changes.some(
                (change) =>
                    (change.type === 'position' && change.dragging === false) ||
                    change.type === 'remove' ||
                    change.type === 'add' ||
                    change.type === 'replace'
            );

            if (!isStructural) {
                useWorkflowStore.temporal.getState().pause();
            }

            if (filtered.length > 0) onNodesChange(filtered);

            if (!isStructural) {
                useWorkflowStore.temporal.getState().resume();
            }

            // Persist manual drags: a finished position change makes the workflow dirty.
            const dragged = changes.some(
                (change) => change.type === 'position' && change.dragging === false,
            );
            if (dragged) markDirty();
        },
        [markDirty, nodes, onNodesChange],
    );

    const handleChainEdgesChange = useCallback(
        (changes: Parameters<typeof onEdgesChange>[0]) => {
            const isStructural = changes.some(
                (change) => change.type === 'add' || change.type === 'remove'
            );

            if (!isStructural) {
                useWorkflowStore.temporal.getState().pause();
            }

            onEdgesChange(changes);

            if (!isStructural) {
                useWorkflowStore.temporal.getState().resume();
            }

            if (isStructural) markDirty();
        },
        [onEdgesChange, markDirty],
    );

    const handleAddTaskClick = useCallback(() => {
        if (mode === 'inspect') return;
        const spineIds = getMainSpineIdsFromEdges(nodes, edges);
        if (isMainSpineTerminated(spineIds, taskTypeById(nodes))) return;
        dismissTaskConfig();
        setPendingBranchWire(null);
        setPendingEdgeInsert(null);
        setCatalogAddIntent(true);
        setCatalogOpen(true);
    }, [dismissTaskConfig, edges, mode, nodes]);

    const handleBranchAddClick = useCallback(
        (sourceTaskId: string, sourceHandle: string) => {
            if (mode === 'inspect') return;
            dismissTaskConfig();
            setPendingEdgeInsert(null);
            setPendingBranchWire({ sourceTaskId, sourceHandle });
            setCatalogAddIntent(true);
            setCatalogOpen(true);
        },
        [dismissTaskConfig, mode],
    );

    const handleEdgeInsert = useCallback(
        (edge: Edge) => {
            if (mode === 'inspect') return;
            dismissTaskConfig();
            setPendingBranchWire(null);
            setPendingEdgeInsert(edge);
            setCatalogAddIntent(true);
            setCatalogOpen(true);
        },
        [dismissTaskConfig, mode],
    );

    const handleEdgeDelete = useCallback(
        (edge: Edge) => {
            if (mode === 'inspect') return;
            const workingNodes: StudioCanvasNode[] = configDraft
                ? nodes.map((node) => {
                      if (node.type !== 'task' || node.id !== configDraft.taskId) return node;
                      return { ...node, data: configDraft };
                  })
                : nodes;
            const result = deleteStudioEdge(edge, workingNodes, edges);
            if (!result) return;
            const synced = syncAllIteratorLoopBodies(result.nodes, result.edges);
            setCanvasState({ nodes: synced, edges: result.edges });
            if (edge.source && configDraft?.taskId === edge.source) {
                const updated = result.nodes.find((node) => node.id === edge.source);
                if (updated?.type === 'task') {
                    setConfigDraft(updated.data as TaskNodeData);
                }
            }
            markDirty();
        },
        [configDraft, edges, markDirty, mode, nodes, setCanvasState],
    );

    const handleTaskDrop = useCallback(
        (typeOrPayload: string, position: { x: number; y: number }) => {
            if (mode === 'inspect') return;

            let type: StudioTaskType;
            let initialParams: Record<string, unknown> = {};
            if (typeOrPayload.startsWith('{')) {
                try {
                    const parsed = JSON.parse(typeOrPayload);
                    type = parsed.type;
                    initialParams = { ...parsed };
                    delete initialParams.type;
                } catch {
                    // Fallback to typeOrPayload as type if JSON fails
                    type = typeOrPayload as StudioTaskType;
                }
            } else {
                type = typeOrPayload as StudioTaskType;
            }

            const paletteItem = TASK_PALETTE.find((item) => item.type === type);
            if (!paletteItem) return;
            if (catalogAllowedTypes && !catalogAllowedTypes.includes(type)) return;

            const existingIds = new Set(getTaskNodes(nodes).map((node) => node.id));
            let customTaskId = paletteItem.defaultTaskId;
            if (type === 'CONNECTOR_TASK' && initialParams.connectorId) {
                customTaskId = `connector_${initialParams.connectorId}`;
            }
            const taskId = nextTaskId(existingIds, customTaskId);
            const { type: paramType, ...rest } = paletteItem.defaultParameters;

            const baseName = type === 'CONNECTOR_TASK' && (initialParams.connectorName || initialParams.connectorId)
                ? String(initialParams.connectorName || (String(initialParams.connectorId).charAt(0).toUpperCase() + String(initialParams.connectorId).slice(1)))
                : null;

            const draft: TaskNodeData = {
                taskId,
                displayName: baseName ? nextCustomDisplayName(nodes, baseName) : nextTaskDisplayName(nodes, paletteItem.type),
                type: paletteItem.type,
                parameters: injectParameterType(
                    paletteItem.type,
                    { ...rest, ...initialParams, _isNewNode: true } as Record<string, unknown>,
                ),
            };

            const result = placeDetachedTask(nodes, edges, draft, position);
            const syncedNodes = updateTaskInChain(result.nodes, taskId, draft);
            const withIteratorSync = syncAllIteratorLoopBodies(syncedNodes, result.edges);
            const configTask =
                getTaskNodes(withIteratorSync).find((node) => node.id === taskId)?.data ?? draft;

            setCanvasState({ nodes: withIteratorSync, edges: result.edges });
            setCreatingTask(configTask as TaskNodeData);
            setSelectedTaskId(taskId);
            setConfigNameFocusTaskId(null); // Dragging retains the existing canvas focus behavior.
            setConfigOpen(true);
            setCatalogOpen(false);
            setPendingBranchWire(null);
            setPendingEdgeInsert(null);
            markDirty();
        },
        [catalogAllowedTypes, edges, markDirty, mode, nodes, setCanvasState],
    );

    const handleCatalogSelectType = useCallback(
        (typeOrPayload: string, keyboardActivated: boolean) => {
            if (mode === 'inspect' || !catalogAddIntent) return;

            let type: StudioTaskType;
            let initialParams: Record<string, unknown> = {};
            if (typeOrPayload.startsWith('{')) {
                try {
                    const parsed = JSON.parse(typeOrPayload);
                    type = parsed.type;
                    initialParams = { ...parsed };
                    delete initialParams.type;
                } catch {
                    return;
                }
            } else {
                type = typeOrPayload as StudioTaskType;
            }

            const paletteItem = TASK_PALETTE.find((item) => item.type === type);
            if (!paletteItem) return;

            const existingIds = new Set(getTaskNodes(nodes).map((node) => node.id));
            const wire = pendingBranchWire;
            const fromIteratorLoop =
                wire?.sourceHandle === ITER_LOOP_OUT || isIteratorLoopHandle(wire?.sourceHandle ?? '');
            let customTaskId = fromIteratorLoop ? 'loop_action' : paletteItem.defaultTaskId;
            if (type === 'CONNECTOR_TASK' && initialParams.connectorId) {
                customTaskId = `connector_${initialParams.connectorId}`;
            }
            const taskId = nextTaskId(existingIds, customTaskId);
            const { type: paramType, ...rest } = paletteItem.defaultParameters;

            const baseName = type === 'CONNECTOR_TASK' && (initialParams.connectorName || initialParams.connectorId)
                ? String(initialParams.connectorName || (String(initialParams.connectorId).charAt(0).toUpperCase() + String(initialParams.connectorId).slice(1)))
                : null;

            const draft: TaskNodeData = {
                taskId,
                displayName: baseName ? nextCustomDisplayName(nodes, baseName) : nextTaskDisplayName(nodes, paletteItem.type),
                type: paletteItem.type,
                parameters: injectParameterType(
                    paletteItem.type,
                    { ...rest, ...initialParams, _isNewNode: true } as Record<string, unknown>,
                ),
            };

            const workingNodes: StudioCanvasNode[] = configDraft
                ? nodes.map((node) => {
                      if (node.type !== 'task' || node.id !== configDraft.taskId) return node;
                      return { ...node, data: configDraft };
                  })
                : nodes;

            const insertEdge = pendingEdgeInsert;
            let result: { nodes: StudioCanvasNode[]; edges: Edge[] } | null;
            if (insertEdge) {
                result = insertTaskOnStudioEdge(insertEdge, draft, workingNodes, edges);
            } else if (wire) {
                result =
                    wire.sourceHandle === MAIN_OUT
                        ? draft.type === 'JOIN'
                            ? appendJoinAtBranchEnd(workingNodes, edges, draft, wire.sourceTaskId)
                            : appendBranchChainTask(workingNodes, edges, draft, wire.sourceTaskId)
                        : addBranchTask(workingNodes, edges, draft, wire);
            } else {
                result = appendTaskToChainOrBranch(workingNodes, edges, draft);
            }
            if (!result) return;

            const placed = getTaskNodes(result.nodes).find((node) => node.id === taskId);
            const taskData = (placed?.data as TaskNodeData | undefined) ?? draft;
            const syncedNodes = updateTaskInChain(result.nodes, taskId, taskData);
            const laid = syncWorkflowLayout(syncedNodes, result.edges);
            const withIteratorSync = syncAllIteratorLoopBodies(laid.nodes, laid.edges);
            const configTask =
                getTaskNodes(withIteratorSync).find((node) => node.id === taskId)?.data ?? taskData;

            setCanvasState({ nodes: withIteratorSync, edges: laid.edges });
            setCreatingTask(configTask as TaskNodeData);
            setSelectedTaskId(taskId);
            // Only keyboard/assistive activation transfers focus to the new name.
            // Pointer and touch users retain the non-modal canvas behavior.
            setConfigNameFocusTaskId(keyboardActivated ? taskId : null);
            setConfigOpen(true);
            setCatalogOpen(false);
            setCatalogAddIntent(false);
            setPendingBranchWire(null);
            setPendingEdgeInsert(null);
            markDirty();
        },
        [
            catalogAddIntent,
            configDraft,
            edges,
            markDirty,
            mode,
            nodes,
            pendingBranchWire,
            pendingEdgeInsert,
            setCanvasState,
        ],
    );

    const handleTaskSelect = useCallback(
        (taskId: string) => {
            if (mode === 'inspect') return;
            if (!taskId) {
                setSelectedTaskId(null);
                setConfigOpen(false);
                setConfigNameFocusTaskId(null);
                return;
            }
            setCreatingTask(null);
            setSelectedTaskId(taskId);
            setConfigNameFocusTaskId(null);
            setConfigOpen(true);
        },
        [mode],
    );

    const handleConfigOpenChange = useCallback((open: boolean) => {
        setConfigOpen(open);
        if (!open) {
            setCreatingTask(null);
            setSelectedTaskId(null);
            setConfigDraft(null);
            setConfigNameFocusTaskId(null);
        }
    }, []);

    const handleConfigDraftChange = useCallback((draft: TaskNodeData | null) => {
        setConfigDraft(draft);
    }, []);

    // Keep config draft wiring in sync when canvas connections update the store first.
    useEffect(() => {
        if (!configOpen || !configDraft) return;
        const storeNode = getTaskNodes(nodes).find((node) => node.id === configDraft.taskId);
        if (!storeNode) return;
        const storeData = storeNode.data as TaskNodeData;
        if (JSON.stringify(storeData.parameters) === JSON.stringify(configDraft.parameters)) return;
        setConfigDraft(storeData);
    }, [configDraft, configOpen, nodes]);

    const handleTaskApply = useCallback(
        (updated: TaskNodeData) => {
            if (updated.parameters._isNewNode) {
                delete updated.parameters._isNewNode;
            }
            const onCanvas = getTaskNodes(nodes).some((node) => node.id === updated.taskId);
            let nextNodes: StudioCanvasNode[];
            let nextEdges = edges;

            if (creatingTask && !onCanvas) {
                let result: { nodes: StudioCanvasNode[]; edges: Edge[] } | null;
                if (pendingEdgeInsert) {
                    result = insertTaskOnStudioEdge(pendingEdgeInsert, updated, nodes, edges);
                } else if (pendingBranchWire) {
                    result =
                        pendingBranchWire.sourceHandle === MAIN_OUT
                            ? updated.type === 'JOIN'
                                ? appendJoinAtBranchEnd(
                                      nodes,
                                      edges,
                                      updated,
                                      pendingBranchWire.sourceTaskId,
                                  )
                                : appendBranchChainTask(
                                      nodes,
                                      edges,
                                      updated,
                                      pendingBranchWire.sourceTaskId,
                                  )
                            : addBranchTask(nodes, edges, updated, pendingBranchWire);
                } else {
                    result = appendTaskToChainOrBranch(nodes, edges, updated);
                }
                if (!result) return;
                nextNodes = updateTaskInChain(result.nodes, updated.taskId, updated);
                nextEdges = result.edges;
            } else {
                nextNodes = updateTaskInChain(nodes, updated.taskId, updated);
                const withIteratorSync = syncAllIteratorLoopBodies(nextNodes, nextEdges);
                setCanvasState({ nodes: withIteratorSync, edges: nextEdges });
                setCreatingTask(null);
                setPendingBranchWire(null);
                setPendingEdgeInsert(null);
                setSelectedTaskId(updated.taskId);
                markDirty();
                return;
            }

            const synced = syncWorkflowLayout(nextNodes, nextEdges);
            const withIteratorSync = syncAllIteratorLoopBodies(synced.nodes, synced.edges);
            setCanvasState({ nodes: withIteratorSync, edges: synced.edges });
            setCreatingTask(null);
            setPendingBranchWire(null);
            setPendingEdgeInsert(null);
            setSelectedTaskId(updated.taskId);
            markDirty();
        },
        [creatingTask, edges, markDirty, nodes, pendingBranchWire, pendingEdgeInsert, setCanvasState],
    );

    const handleDeleteTask = useCallback(
        (taskId: string) => {
            const { nodes: nextNodes, edges: nextEdges } = removeTaskFromChain(nodes, edges, taskId);
            setCanvasState({ nodes: nextNodes, edges: nextEdges });
            setCreatingTask(null);
            setSelectedTaskId(null);
            setConfigOpen(false);
            setConfigNameFocusTaskId(null);
            markDirty();
        },
        [edges, markDirty, nodes, setCanvasState],
    );

    const handleTidyUp = useCallback(() => {
        if (mode === 'inspect') return;
        const { nodes: laid, edges: chain } = tidyUpWorkflowGraph(nodes, edges);
        setCanvasState({ nodes: laid, edges: chain });
        markDirty();
    }, [edges, markDirty, mode, nodes, setCanvasState]);

    const buildDefinition = useCallback((): WorkflowDefinition => {
        const nodesForExport =
            configOpen && configDraft
                ? nodes.map((node) => {
                      if (node.type !== 'task' || node.id !== configDraft.taskId) return node;
                      return { ...node, data: configDraft };
                  })
                : nodes;
        return flowToDefinition(
            workflowName,
            nodesForExport,
            edges,
            savedDefinition ?? undefined,
            workflowId,
        );
    }, [configDraft, configOpen, edges, nodes, savedDefinition, workflowId, workflowName]);

    const currentDraftForHistory = useMemo(
        () => (historyDrawerOpen ? buildDefinition() : savedDefinition),
        [buildDefinition, historyDrawerOpen, savedDefinition],
    );

    const handleBack = useCallback(() => {
        navigate('/workflows');
    }, [navigate]);

    const confirmLeave = useCallback(() => {
        setLeaveConfirmOpen(false);
        allowNavigationRef.current = true;
        if (blocker.state === 'blocked') {
            blocker.proceed();
            return;
        }
        navigate('/workflows');
    }, [blocker, navigate]);

    const handleLeaveDialogOpenChange = useCallback(
        (open: boolean) => {
            if (open) {
                setLeaveConfirmOpen(true);
                return;
            }
            setLeaveConfirmOpen(false);
            if (blocker.state === 'blocked') {
                blocker.reset();
            }
        },
        [blocker],
    );

    const handleIntegrationAssigned = useCallback((integrationId: string, useCaseTitle: string, useCaseDescription?: string) => {
        setSavedDefinition(prev => {
            if (!prev) return prev;
            return {
                ...prev,
                integrationId: integrationId || undefined,
                useCaseTitle: useCaseTitle || undefined,
                useCaseDescription: useCaseDescription || undefined,
            };
        });
        setHistoryRefreshKey((k) => k + 1);
        markDirty();
    }, [markDirty]);

    const handleSave = async () => {
        if (
            activeMutationRef.current ||
            isSaving ||
            isRunning ||
            isPublishing ||
            isUnpublishing ||
            isRestoring
        ) {
            return;
        }
        const validationError = findFirstTaskValidationError(nodes, edges, {
            creatingTaskId: creatingTask?.taskId ?? null,
        });
        if (validationError) {
            setMessage(validationError);
            return;
        }

        const generation = ++persistGenerationRef.current;
        activeMutationRef.current = true;

        try {
            setIsSaving(true);
            setMessage(null);
            const definition = buildDefinition();
            const persistedId = workflowId ?? (isNew ? null : routeId ?? null);
            const saveStartEpoch = dirtyEpochRef.current;
            const saved = persistedId
                ? await workflowApi.update(persistedId, definition)
                : await workflowApi.create(definition);
            if (generation !== persistGenerationRef.current) {
                return;
            }
            const savedId = saved.id ?? persistedId ?? null;
            setWorkflowId(savedId);
            if (dirtyEpochRef.current === saveStartEpoch) {
                applyDefinition(saved, { markDirty: false });
                setIsDirty(false);
            } else {
                setSavedDefinition((prev) => mergeServerWorkflowMetadata(prev, saved, savedId));
            }
            setMessage('Workflow saved');
            setHistoryRefreshKey((k) => k + 1);
            if (isNew && savedId) {
                skipNextLoadRef.current = true;
                allowNavigationRef.current = true;
                navigate(`/workflows/${savedId}`, { replace: true });
            }
        } catch (error) {
            console.error('Save failed', error);
            setMessage(getApiErrorMessage(error, 'Failed to save workflow'));
        } finally {
            activeMutationRef.current = false;
            if (generation === persistGenerationRef.current) {
                setIsSaving(false);
            }
        }
    };

    const handleRun = async () => {
        if (
            activeMutationRef.current ||
            isSaving ||
            isRunning ||
            isPublishing ||
            isUnpublishing ||
            isRestoring
        ) {
            return;
        }
        const validationError = findFirstTaskValidationError(nodes, edges, {
            creatingTaskId: creatingTask?.taskId ?? null,
        });
        if (validationError) {
            setMessage(validationError);
            return;
        }

        const generation = ++persistGenerationRef.current;
        activeMutationRef.current = true;

        try {
            setIsRunning(true);
            setMessage(null);
            let id = workflowId ?? (isNew ? null : routeId ?? null);
            if (!id || isDirty) {
                const definition = buildDefinition();
                const saveStartEpoch = dirtyEpochRef.current;
                const saved = id
                    ? await workflowApi.update(id, definition)
                    : await workflowApi.create(definition);
                if (generation !== persistGenerationRef.current) {
                    return;
                }
                id = saved.id ?? id ?? null;
                setWorkflowId(id);
                if (dirtyEpochRef.current === saveStartEpoch) {
                    applyDefinition(saved, { markDirty: false });
                    setIsDirty(false);
                } else {
                    setSavedDefinition((prev) => mergeServerWorkflowMetadata(prev, saved, id));
                }
                setHistoryRefreshKey((k) => k + 1);
                if (isNew && id) {
                    skipNextLoadRef.current = true;
                    allowNavigationRef.current = true;
                    navigate(`/workflows/${id}`, { replace: true });
                }
            }
            if (!id) throw new Error('No workflow id');
            const execution = await executionApi.trigger(id, 'ASYNC');
            if (execution.id) {
                setLastExecutionId(execution.id);
            }
            setMessage('Workflow run started');
            setMode('inspect');
            setCatalogOpen(false);
            setConfigOpen(false);
            setConfigNameFocusTaskId(null);
        } catch (error) {
            console.error('Run failed', error);
            setMessage(getApiErrorMessage(error, 'Failed to run workflow'));
        } finally {
            activeMutationRef.current = false;
            if (generation === persistGenerationRef.current) {
                setIsRunning(false);
            }
        }
    };

    const handleOpenPublish = () => {
        if (
            activeMutationRef.current ||
            isSaving ||
            isRunning ||
            isPublishing ||
            isUnpublishing ||
            isRestoring
        ) {
            return;
        }
        const validationError = findFirstTaskValidationError(nodes, edges, {
            creatingTaskId: creatingTask?.taskId ?? null,
        });
        if (validationError) {
            setMessage(validationError);
            return;
        }
        setPublishDialogOpen(true);
    };

    const handleConfirmPublish = async (changeNote?: string) => {
        if (
            activeMutationRef.current ||
            isSaving ||
            isRunning ||
            isPublishing ||
            isUnpublishing ||
            isRestoring
        ) {
            throw new Error('Another workflow operation is already in progress');
        }
        const generation = ++persistGenerationRef.current;
        activeMutationRef.current = true;
        try {
            setIsPublishing(true);
            setMessage(null);
            let targetId = workflowId ?? (isNew ? null : routeId ?? null);
            let hasInFlightEdits = false;
            if (!targetId || isDirty) {
                const definition = buildDefinition();
                const saveStartEpoch = dirtyEpochRef.current;
                const saved = targetId
                    ? await workflowApi.update(targetId, definition)
                    : await workflowApi.create(definition);
                if (generation !== persistGenerationRef.current) {
                    return;
                }
                targetId = saved.id ?? targetId ?? null;
                if (!targetId) {
                    throw new Error('Workflow ID missing after save');
                }
                setWorkflowId(targetId);
                if (dirtyEpochRef.current === saveStartEpoch) {
                    applyDefinition(saved, { markDirty: false });
                    setIsDirty(false);
                } else {
                    hasInFlightEdits = true;
                    setSavedDefinition((prev) => mergeServerWorkflowMetadata(prev, saved, targetId));
                }
                setHistoryRefreshKey((k) => k + 1);
                if (isNew) {
                    skipNextLoadRef.current = true;
                    allowNavigationRef.current = true;
                    navigate(`/workflows/${targetId}`, { replace: true });
                }
            }
            if (!targetId) {
                throw new Error('No workflow id');
            }
            const publishStartEpoch = dirtyEpochRef.current;
            const published = await workflowApi.publish(targetId, changeNote);
            if (generation !== persistGenerationRef.current) {
                return;
            }
            if (!hasInFlightEdits && dirtyEpochRef.current === publishStartEpoch) {
                applyDefinition(published.workflow, { markDirty: false });
                setIsDirty(false);
            } else {
                setSavedDefinition((prev) =>
                    mergeServerWorkflowMetadata(prev, published.workflow, targetId),
                );
            }
            setPublishDialogOpen(false);
            setMessage(`Published version v${published.version.version}`);
            setHistoryRefreshKey((k) => k + 1);
        } finally {
            activeMutationRef.current = false;
            if (generation === persistGenerationRef.current) {
                setIsPublishing(false);
            }
        }
    };

    const handleConfirmUnpublish = async (note?: string) => {
        if (!workflowId) {
            throw new Error('Save workflow first before unpublishing');
        }
        if (
            activeMutationRef.current ||
            isSaving ||
            isRunning ||
            isPublishing ||
            isUnpublishing ||
            isRestoring
        ) {
            throw new Error('Another workflow operation is already in progress');
        }
        const generation = ++persistGenerationRef.current;
        activeMutationRef.current = true;
        try {
            setIsUnpublishing(true);
            setMessage(null);
            const unpublishStartEpoch = dirtyEpochRef.current;
            const updated = await workflowApi.unpublish(workflowId, note, savedDefinition ?? undefined);
            if (generation !== persistGenerationRef.current) {
                return;
            }
            if (isDirty || dirtyEpochRef.current !== unpublishStartEpoch) {
                setSavedDefinition((prev) => mergeServerWorkflowMetadata(prev, updated, workflowId));
            } else {
                applyDefinition(updated, { markDirty: false });
                setIsDirty(false);
            }
            setUnpublishDialogOpen(false);
            setMessage(updated.status === 'DRAFT' ? 'Workflow unpublished. Current workflow state refreshed.' : 'Unpublish accepted. Current workflow state refreshed.');
            setHistoryRefreshKey((k) => k + 1);
        } finally {
            activeMutationRef.current = false;
            if (generation === persistGenerationRef.current) {
                setIsUnpublishing(false);
            }
        }
    };

    const handleRestoreVersion = async (
        version: number,
        payload: RestoreWorkflowVersionRequest,
    ): Promise<RestoreWorkflowVersionResponse> => {
        if (!workflowId) {
            throw new Error('Save workflow first before restoring a version');
        }
        if (
            activeMutationRef.current ||
            isSaving ||
            isRunning ||
            isPublishing ||
            isUnpublishing ||
            isRestoring
        ) {
            throw new Error('Another workflow operation is already in progress');
        }
        const generation = ++persistGenerationRef.current;
        activeMutationRef.current = true;
        try {
            setIsRestoring(true);
            setMessage(null);
            const response = await workflowApi.restoreVersion(workflowId, version, payload);
            if (generation !== persistGenerationRef.current) {
                return response;
            }
            applyDefinition(response.workflow, { markDirty: false });
            setIsDirty(false);
            setRestoreTargetVersion(null);
            setMessage(
                response.published && response.publishedVersion
                    ? `Restored v${response.restoredFromVersion} and published v${response.publishedVersion.version}`
                    : `Restored v${response.restoredFromVersion} to Draft`,
            );
            setHistoryRefreshKey((k) => k + 1);
            return response;
        } finally {
            activeMutationRef.current = false;
            if (generation === persistGenerationRef.current) {
                setIsRestoring(false);
            }
        }
    };

    const isFormWorkflow = savedDefinition?.trigger?.type === 'FORM';
    const showUnpublishedBanner =
        savedDefinition?.status === 'PUBLISHED' &&
        savedDefinition?.publishedVersion != null &&
        (Boolean(savedDefinition.hasUnpublishedChanges) || isDirty);

    if (isLoading) {
        return (
            <div className="flex flex-1 items-center justify-center bg-background">
                <Loader2 className="h-8 w-8 animate-spin text-muted-foreground" />
            </div>
        );
    }

    return (
        <div className="flex min-h-0 flex-1 flex-col overflow-hidden bg-background text-foreground">
            <StudioHeader
                workflowId={workflowId}
                workflowName={workflowName}
                onWorkflowNameChange={(name) => {
                    setWorkflowName(name);
                    markDirty();
                }}
                isDirty={isDirty}
                isSaving={isSaving}
                isRunning={isRunning}
                status={savedDefinition?.status}
                publishedVersion={savedDefinition?.publishedVersion}
                proposalDraftVersion={savedDefinition?.status === 'DRAFT' ? savedDefinition.draftVersion : undefined}
                hasUnpublishedChanges={savedDefinition?.hasUnpublishedChanges}
                isPublishing={isPublishing}
                isUnpublishing={isUnpublishing}
                isRestoring={isRestoring}
                lastExecutionId={lastExecutionId}
                onSave={handleSave}
                onPublish={handleOpenPublish}
                onUnpublish={() => {
                    if (
                        !activeMutationRef.current &&
                        !isSaving &&
                        !isRunning &&
                        !isPublishing &&
                        !isUnpublishing &&
                        !isRestoring
                    ) {
                        setUnpublishDialogOpen(true);
                    }
                }}
                onOpenHistory={() => {
                    if (
                        !activeMutationRef.current &&
                        !isSaving &&
                        !isRunning &&
                        !isPublishing &&
                        !isUnpublishing &&
                        !isRestoring
                    ) {
                        setHistoryDrawerOpen(true);
                    }
                }}
                onRun={handleRun}
                onBack={handleBack}
                onAssignIntegration={() => setAssignIntegrationOpen(true)}
                onViewUseCaseInsights={
                    savedDefinition?.integrationId && workflowId
                        ? () => setUseCaseInsightsOpen(true)
                        : undefined
                }
                hasIntegration={!!savedDefinition?.integrationId}
                showFormSubmissions={isFormWorkflow && !!workflowId}
                onOpenFormSubmissions={() => setFormSubmissionsOpen(true)}
            />

            {showUnpublishedBanner && (
                <div
                    data-testid="unpublished-changes-banner"
                    className="flex flex-wrap items-center justify-between gap-2 border-b border-warning/30 bg-warning-muted/30 px-6 py-2 text-xs text-foreground"
                >
                    <div className="flex items-center gap-2">
                        <AlertTriangle className="h-4 w-4 shrink-0 text-warning" aria-hidden />
                        <span>
                            Live triggers are running{' '}
                            <span className="font-semibold">
                                v{savedDefinition?.publishedVersion}
                            </span>
                            . Your draft has unpublished changes — publish to make them live.
                        </span>
                    </div>
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        data-testid="banner-publish-btn"
                        disabled={isSaving || isRunning || isPublishing || isUnpublishing || isRestoring}
                        onClick={handleOpenPublish}
                        className="h-7 border-warning/40 bg-background px-2.5 text-xs hover:bg-muted/60"
                    >
                        Publish changes
                    </Button>
                </div>
            )}

            {message && (
                <div data-testid="studio-status-message" className="border-b border-border bg-muted/40 px-6 py-2 text-xs text-muted-foreground">
                    {message}
                </div>
            )}

            <div data-testid="studio-canvas-container" className="flex min-h-0 flex-1">
                {mode === 'inspect' && lastExecutionId ? (
                    <div className="min-h-0 min-w-0 flex-1">
                        <ExecutionView
                            executionId={lastExecutionId}
                            embedded
                            showHeader={false}
                        />
                    </div>
                ) : mode === 'inspect' ? (
                    <div data-testid="studio-no-execution-message" className="flex min-h-0 flex-1 flex-col items-center justify-center gap-2 p-8 text-center">
                        <p className="text-sm font-medium text-foreground">No execution to inspect</p>
                        <p className="max-w-md text-sm text-muted-foreground">
                            Switch to Design and run the workflow. Inspect will show the latest run here.
                        </p>
                    </div>
                ) : (
                    <>
                        <div className="relative min-h-0 min-w-0 flex-1">
                        <WorkflowCanvas
                        key={workflowId ?? routeId ?? 'studio'}
                        nodes={canvasNodes}
                        edgeTopologyNodes={nodes}
                        topologyFingerprint={canvasTopologyFingerprint}
                        chainEdges={edges}
                        triggerConfig={savedDefinition?.trigger}
                        taskValidationErrors={taskValidationErrors}
                        onNodesChange={handleNodesChange}
                        onChainEdgesChange={handleChainEdgesChange}
                        onGraphConnect={handleGraphConnect}
                        onRouteEdgeRemove={handleRouteEdgeRemove}
                        onStartNodeClick={() => setTriggerDialogOpen(true)}
                        onAddTaskClick={handleAddTaskClick}
                        onBranchAddClick={handleBranchAddClick}
                        onEdgeInsert={handleEdgeInsert}
                        onEdgeDelete={handleEdgeDelete}
                        onTaskSelect={handleTaskSelect}
                        onTaskDelete={handleDeleteTask}
                        onTidyUp={handleTidyUp}
                        onTaskDrop={handleTaskDrop}
                    />
                </div>

                <StudioTaskCatalog
                    open={catalogOpen}
                    onOpenChange={(open) => {
                        setCatalogOpen(open);
                        if (!open) {
                            setPendingBranchWire(null);
                            setPendingEdgeInsert(null);
                            setCatalogAddIntent(false);
                        }
                    }}
                    onBrowseOpen={() => setCatalogAddIntent(false)}
                    onSelectType={catalogAddIntent ? handleCatalogSelectType : undefined}
                    disabled={false}
                    allowedTypes={catalogAllowedTypes}
                />
                    </>
                )}
            </div>

            <TaskConfigDialog
                open={configOpen}
                task={selectedTask}
                isNewTask={creatingTask !== null}
                focusStepNameOnOpen={configNameFocusTaskId !== null && configNameFocusTaskId === selectedTaskId}
                workflowTasks={workflowTasksForConfig}
                taskOrder={taskOrderForConfig}
                nodes={canvasNodes}
                edges={edges}
                workflowInputs={savedDefinition?.inputs}
                workflowVariables={savedDefinition?.variables}
                onOpenChange={handleConfigOpenChange}
                onApply={handleTaskApply}
                onDelete={handleDeleteTask}
                onDraftChange={handleConfigDraftChange}
            />

            <TriggerConfigDialog
                open={triggerDialogOpen}
                onOpenChange={setTriggerDialogOpen}
                workflowId={workflowId || 'NEW_WORKFLOW'}
                tasks={savedDefinition?.tasks ?? []}
                config={savedDefinition?.trigger}
                onSave={(config) => {
                    const nextDef = { ...savedDefinition, name: workflowName, trigger: config } as WorkflowDefinition;
                    setSavedDefinition(nextDef);
                    markDirty();
                }}
                onForceSave={handleSave}
            />

            <AssignIntegrationDialog
                open={assignIntegrationOpen}
                onClose={() => setAssignIntegrationOpen(false)}
                workflowId={workflowId ?? ''}
                currentIntegrationId={savedDefinition?.integrationId}
                currentUseCaseTitle={savedDefinition?.useCaseTitle}
                currentUseCaseDescription={savedDefinition?.useCaseDescription}
                onAssigned={handleIntegrationAssigned}
            />

            {savedDefinition?.integrationId && workflowId ? (
                <UseCaseInsightsSheet
                    integrationId={savedDefinition.integrationId}
                    workflowDefinitionId={workflowId}
                    open={useCaseInsightsOpen}
                    onOpenChange={setUseCaseInsightsOpen}
                />
            ) : null}

            {workflowId ? (
                <Sheet open={formSubmissionsOpen} onOpenChange={setFormSubmissionsOpen}>
                    <SheetContent className="w-full sm:max-w-xl overflow-y-auto">
                        <SheetHeader>
                            <SheetTitle>Form submissions</SheetTitle>
                        </SheetHeader>
                        <WorkflowFormSubmissionsPanel workflowDefinitionId={workflowId} />
                    </SheetContent>
                </Sheet>
            ) : null}

            <ConfirmDialog
                open={leaveConfirmOpen}
                onOpenChange={handleLeaveDialogOpenChange}
                title="Unsaved changes"
                description="You have unsaved changes. Leave without saving?"
                confirmLabel="Leave"
                cancelLabel="Stay"
                destructive
                onConfirm={confirmLeave}
            />

            <PublishWorkflowDialog
                open={publishDialogOpen}
                onOpenChange={setPublishDialogOpen}
                workflowName={workflowName}
                currentPublishedVersion={savedDefinition?.publishedVersion}
                isDirty={isDirty}
                hasWorkflowId={Boolean(workflowId)}
                isPublishing={isPublishing}
                onConfirm={handleConfirmPublish}
            />

            <UnpublishWorkflowDialog
                open={unpublishDialogOpen}
                onOpenChange={setUnpublishDialogOpen}
                workflowName={workflowName}
                publishedVersion={savedDefinition?.publishedVersion}
                isUnpublishing={isUnpublishing}
                onConfirm={handleConfirmUnpublish}
            />

            <VersionHistoryDrawer
                open={historyDrawerOpen}
                onOpenChange={setHistoryDrawerOpen}
                workflowId={workflowId}
                currentDraft={currentDraftForHistory}
                isDirty={isDirty}
                refreshKey={historyRefreshKey}
                onRequestRestore={(version) => {
                    if (
                        !activeMutationRef.current &&
                        !isSaving &&
                        !isRunning &&
                        !isPublishing &&
                        !isUnpublishing &&
                        !isRestoring
                    ) {
                        setRestoreTargetVersion(version);
                    }
                }}
            />

            <RestoreVersionDialog
                open={restoreTargetVersion !== null}
                onOpenChange={(open) => {
                    if (!open && !isRestoring) setRestoreTargetVersion(null);
                }}
                version={restoreTargetVersion}
                currentPublishedVersion={savedDefinition?.publishedVersion}
                isDirty={isDirty}
                isRestoring={isRestoring}
                onConfirmRestore={handleRestoreVersion}
            />
        </div>
    );
}
