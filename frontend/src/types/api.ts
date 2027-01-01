import type { FormTriggerConfig } from '@/types/form';

export const TaskType = {
    HTTP_TASK: 'HTTP_TASK',
    SCRIPT_TASK: 'SCRIPT_TASK',
    CONDITIONAL: 'CONDITIONAL',
    ITERATOR_TASK: 'ITERATOR_TASK',
    HUMAN_TASK: 'HUMAN_TASK',
    BRANCH: 'BRANCH',
    JOIN: 'JOIN',
    WAIT: 'WAIT',
    DATA_TRANSFORM: 'DATA_TRANSFORM',
    SMTP_TASK: 'SMTP_TASK',
    CONNECTOR_TASK: 'CONNECTOR_TASK',
    AGENTS_TASK: 'AGENTS_TASK',
    MONGO_TASK: 'MONGO_TASK',
    REDIS_TASK: 'REDIS_TASK',
    NEO4J_TASK: 'NEO4J_TASK',
    DB_TASK: 'DB_TASK',
    MCP_TOOL: 'MCP_TOOL',
    FORM: 'FORM',
} as const;

export type TaskType = typeof TaskType[keyof typeof TaskType];

export interface TaskParameters {
    [key: string]: unknown;
}

export interface WorkflowTask {
    taskId: string;
    type: TaskType;
    parameters: TaskParameters;
    isTool?: boolean;
    nextTaskId?: string;
}

export type ExecutionType = 'SYNC' | 'ASYNC';

export type VariableType = 'string' | 'number' | 'boolean' | 'object' | 'array';

export interface WorkflowInput {
    name: string;
    type: VariableType;
    description?: string;
    required?: boolean;
    defaultValue?: unknown;
}

export interface VariableValue {
    name: string;
    type: VariableType;
    value?: unknown;
}

export type TriggerType = 'MANUAL' | 'WEBHOOK' | 'SCHEDULE' | 'POLL' | 'MCP' | 'FORM';

export type McpResponseMode = 'TASK_OUTPUT' | 'EXECUTION_ID';

export type McpExposureMode = 'GLOBAL' | 'PER_WORKFLOW' | 'BOTH';

export interface McpTriggerConfig {
    toolName?: string;
    description?: string;
    responseMode?: McpResponseMode;
    responseTaskId?: string;
    waitTimeoutSeconds?: number;
    active?: boolean;
}

export type WebhookDeliveryMode = 'PASSIVE' | 'SUBSCRIBE';

export type WebhookVerificationMode = 'NONE' | 'HEADER_SECRET' | 'HMAC_SHA256' | 'CHALLENGE';

export interface WebhookInboundConfig {
    verificationMode?: WebhookVerificationMode;
    headerName?: string;
    secret?: string;
    eventIdPath?: string;
    payloadPath?: string;
    ignoreDuplicates?: boolean;
    challengeQueryParam?: string;
    challengeResponseField?: string;
    timestampHeaderName?: string;
    /** Set by the server when open (NONE) delivery is accepted. Read-only for the client. */
    openAcceptedBy?: string;
    openAcceptedAt?: string;
    hasInboundSecret?: boolean;
}

export interface WebhookConfig {
    deliveryMode?: WebhookDeliveryMode;
    path?: string;
    method?: string;
    active?: boolean;
    inbound?: WebhookInboundConfig;
    subscribeHttp?: PollHttpConfig;
    unsubscribeHttp?: PollHttpConfig;
    subscriptionIdPath?: string;
    connectorId?: string;
    connectorTriggerId?: string;
    connectorInputs?: Record<string, string>;
}

export interface ScheduleConfig {
    cronExpression?: string;
    timezone?: string;
    active?: boolean;
}

export type PollScheduleMode = 'FIXED_INTERVAL' | 'CRON';
export type PollEventSemantics = 'NEW_ITEMS' | 'UPDATED' | 'NEW_OR_UPDATED' | 'RESPONSE_CHANGED';
export type PollEpoch = 'NOW' | 'ALL' | 'FROM_DATE';
export type PollRunMode = 'PER_ITEM' | 'BATCH';

export interface PollScheduleConfig {
    mode: PollScheduleMode;
    intervalSeconds?: number;
    cronExpression?: string;
    timezone?: string;
}

export interface PollHttpConfig {
    url?: string;
    method?: string;
    headers?: Record<string, string>;
    body?: string;
    timeoutMs?: number;
    credentialId?: string;
}

export type UniqueKeyMode = 'FIELD' | 'CONTENT_HASH';

export interface ChangeDetectionConfig {
    itemsPath?: string;
    keyPaths?: string[];
    updateKeyPath?: string;
    hashIgnorePaths?: string[];
    uniqueKeyMode?: UniqueKeyMode;
    contentHashPaths?: string[];
    timestampPath?: string;
    maxItemsPerPoll?: number;
}

export interface PollFilter {
    field?: string;
    operator?: string;
    value?: unknown;
}

export interface PollConfig {
    active?: boolean;
    schedule: PollScheduleConfig;
    semantics: PollEventSemantics;
    epoch: PollEpoch;
    epochDate?: string;
    runMode: PollRunMode;
    http: PollHttpConfig;
    detection?: ChangeDetectionConfig;
    filters?: PollFilter[];
    connectorId?: string;
    connectorTriggerId?: string;
    connectorInputs?: Record<string, string>;
}

export interface TriggerConfig {
    type?: TriggerType;
    webhook?: WebhookConfig;
    schedule?: ScheduleConfig;
    poll?: PollConfig;
    mcp?: McpTriggerConfig;
    form?: FormTriggerConfig;
}

export type WorkflowStatus = 'DRAFT' | 'PUBLISHED';

export type WorkflowVersionSnapshotType = 'PUBLISHED' | 'PRE_RESTORE_BACKUP';

export type WorkflowAuditAction =
    | 'CREATED'
    | 'DRAFT_UPDATED'
    | 'PUBLISHED'
    | 'UNPUBLISHED'
    | 'VERSION_RESTORED'
    | 'INTEGRATION_ASSIGNED'
    | 'INTEGRATION_REMOVED'
    | 'DELETED';

export interface WorkflowAuditChange {
    field: string;
    changeType: string;
    detail?: string | null;
}

export interface PageResponse<T> {
    content: T[];
    totalElements: number;
    totalPages: number;
    number: number;
    size: number;
}

export interface WorkflowDefinition {
    id?: string;
    name: string;
    tasks: WorkflowTask[];
    trigger?: TriggerConfig;
    inputs?: WorkflowInput[];
    variables?: Record<string, VariableValue>;
    /** UI-only canvas layout: taskId -> node position. Engine ignores this. */
    layout?: Record<string, NodePosition>;
    createdAt?: string;
    updatedAt?: string;
    integrationId?: string;
    useCaseTitle?: string;
    useCaseDescription?: string;
    draftVersion?: number;
    publishedVersion?: number | null;
    status?: WorkflowStatus;
    hasUnpublishedChanges?: boolean;
}

export interface WorkflowVersionSummary {
    id: string;
    workflowDefinitionId: string;
    version: number;
    snapshotType: WorkflowVersionSnapshotType;
    name: string;
    taskCount: number;
    triggerType?: TriggerType | null;
    publishedAt: string;
    publishedBy?: string | null;
    publishedByEmail?: string | null;
    changeNote?: string | null;
    restoredFromVersion?: number | null;
}

export interface WorkflowVersionDetail extends WorkflowVersionSummary {
    tasks: WorkflowTask[];
    trigger?: TriggerConfig | null;
    layout?: Record<string, NodePosition> | null;
    variables?: Record<string, VariableValue> | null;
    inputs?: WorkflowInput[] | null;
    integrationId?: string | null;
    useCaseTitle?: string | null;
    useCaseDescription?: string | null;
}

export interface PublishWorkflowRequest {
    changeNote?: string;
}

export interface UnpublishWorkflowRequest {
    note?: string;
    expectedDraftVersion?: number;
    expectedPublishedVersion?: number;
    expectedUpdatedAt?: string;
}

/** Confirmed guarded transition, not a current workflow graph or execution-cancellation claim. */
export interface GuardedUnpublishReceipt {
    status: 'ACCEPTED';
    eventId: string;
    draftVersion: number;
    previousPublishedVersion: number;
    committedUpdatedAt: string;
}

export interface PublishWorkflowResponse {
    workflow: WorkflowDefinition;
    version: WorkflowVersionDetail;
}

export interface RestoreWorkflowVersionRequest {
    publish?: boolean;
    changeNote?: string;
}

export interface RestoreWorkflowVersionResponse {
    workflow: WorkflowDefinition;
    restoredFromVersion: number;
    published: boolean;
    publishedVersion?: WorkflowVersionDetail | null;
    backupVersion?: WorkflowVersionSummary | null;
}

export interface WorkflowAuditLog {
    id: string;
    organizationId: string;
    workflowDefinitionId: string;
    workflowName?: string | null;
    action: WorkflowAuditAction;
    actorUserId?: string | null;
    actorEmail?: string | null;
    version?: number | null;
    publishedVersion?: number | null;
    restoredFromVersion?: number | null;
    summary: string;
    changes?: WorkflowAuditChange[];
    timestamp: string;
}

export interface NodePosition {
    x: number;
    y: number;
    /** Friendly step name — UI only; engine ignores this. */
    displayName?: string;
    /**
     * Studio-only Loop Done wire (`""` = explicitly unwired).
     * Mirrors iterator `doneNextTaskId` so routing survives API round-trips.
     */
    studioDoneWire?: string;
    /**
     * Studio-only branch-path successor (off-spine MAIN_OUT → MAIN_IN).
     * Persists nested branch chains across save/load.
     */
    studioChainOut?: string;
}

export type ConnectionStatus = 'ACTIVE' | 'EXPIRED' | 'REVOKED' | 'UNKNOWN' | 'ERROR';

export type McpTransport = 'STREAMABLE_HTTP' | 'SSE' | 'STDIO';

export interface IntegrationCredential {
    id?: string;
    organizationId?: string;
    userId?: string;
    name: string;
    type: string;
    connectorId?: string;
    credentials?: Record<string, string>;
    createdAt?: string;
    updatedAt?: string;
    connectionStatus?: ConnectionStatus;
    connectedAs?: string;
    lastUsedAt?: string;
    credentialScope?: 'PERSONAL' | 'ORG_SHARED' | 'PLATFORM';
    mcpServerUrl?: string;
    mcpEndpointPath?: string;
    mcpTransport?: McpTransport;
    mcpStdioCommand?: string;
    mcpStdioArgs?: string[];
}

export interface McpToolDescriptor {
    name: string;
    description?: string;
    inputSchema?: Record<string, unknown>;
}

export type AgentToolSource = 'TASK' | 'MCP';

export interface AgentTool {
    name: string;
    description?: string;
    targetTaskId?: string;
    inputSchema?: Record<string, unknown>;
    sourceType?: AgentToolSource;
    credentialId?: string;
    remoteToolName?: string;
}

// Integration types
export type IntegrationScope = 'SYSTEM' | 'USER';
export type IntegrationStatus = 'DRAFT' | 'PUBLISHED' | 'DEPRECATED';

export interface Integration {
  id: string;
  name: string;
  description?: string;
  sourceConnectorId: string;
  destinationConnectorId: string;
  sourceConnectorName?: string;
  sourceConnectorIcon?: string;
  destinationConnectorName?: string;
  destinationConnectorIcon?: string;
  scope: IntegrationScope;
  status: IntegrationStatus;
  organizationId: string;
  ownerId?: string;
  tags: string[];
  useCaseCount: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface UseCase {
  id: string;
  name: string;
  useCaseTitle?: string;
  useCaseDescription?: string;
  integrationId?: string;
}

export interface UseCaseInsights {
  workflowDefinitionId: string;
  workflowName?: string;
  useCaseTitle?: string;
  totalRuns: number;
  completedRuns: number;
  failedRuns: number;
  inProgressRuns: number;
  lastRunAt?: string;
}

export interface RecentExecutionInsight {
  executionId: string;
  status: string;
  startTime?: string;
  endTime?: string;
}

export interface UseCaseInsightsDetail {
  integrationId: string;
  workflowDefinitionId: string;
  workflowName?: string;
  useCaseTitle?: string;
  useCaseDescription?: string;
  totalRuns: number;
  completedRuns: number;
  failedRuns: number;
  inProgressRuns: number;
  lastRunAt?: string;
  recentExecutions: RecentExecutionInsight[];
}

export interface IntegrationInsights {
  integrationId: string;
  useCaseCount: number;
  totalRuns: number;
  completedRuns: number;
  failedRuns: number;
  inProgressRuns: number;
  lastRunAt?: string;
  useCases: UseCaseInsights[];
}

export interface IntegrationInsightsRetryItemResult {
  sourceExecutionId: string;
  workflowDefinitionId: string;
  newExecutionId?: string;
  queued: boolean;
  errorMessage?: string;
}

export interface IntegrationInsightsRetryResponse {
  integrationId: string;
  eligibleFailedExecutions: number;
  batchLimit: number;
  selectedForRetry: number;
  queuedCount: number;
  triggerFailureCount: number;
  batchLimitApplied: boolean;
  results: IntegrationInsightsRetryItemResult[];
}

export interface CreateIntegrationRequest {
  name: string;
  sourceConnectorId: string;
  destinationConnectorId: string;
  description?: string;
  tags?: string[];
  scope?: IntegrationScope;
}

export interface UpdateIntegrationRequest {
  name?: string;
  description?: string;
  tags?: string[];
}

export interface AssignUseCaseRequest {
  workflowId: string;
  useCaseTitle: string;
  useCaseDescription?: string;
}
