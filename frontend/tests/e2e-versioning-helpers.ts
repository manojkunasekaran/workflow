import { expect, type Page, type Route } from '@playwright/test';
import type { WorkflowExecution, WorkflowTaskExecution } from '@/api/executionApi';
import {
    E2E_DEFAULT_ORGANIZATION,
    setupAuthenticatedSession,
} from '@/test-utils/e2e/setupAuthenticatedSession';
import type {
    Integration,
    PageResponse,
    RestoreWorkflowVersionResponse,
    TriggerConfig,
    WorkflowAuditAction,
    WorkflowAuditChange,
    WorkflowAuditLog,
    WorkflowDefinition,
    WorkflowTask,
    WorkflowVersionDetail,
    WorkflowVersionSummary,
} from '@/types/api';

const MASKED_SECRET = '••••••••';

export const TEST_IDS = {
    // Studio Header & Banner (M3 Actuals)
    backToWorkflowsBtn: 'back-to-workflows-btn',
    workflowNameInput: 'workflow-name-input',
    unsavedBadge: 'unsaved-badge',
    saveWorkflowBtn: 'save-workflow-btn',
    runWorkflowBtn: 'run-workflow-btn',
    studioStatusMessage: 'studio-status-message',
    studioCanvasContainer: 'studio-canvas-container',
    workflowStatusBadge: 'workflow-status-badge',
    unpublishedChangesIndicator: 'unpublished-changes-indicator',
    unpublishedChangesBanner: 'unpublished-changes-banner',
    bannerPublishBtn: 'banner-publish-btn',
    publishWorkflowBtn: 'publish-workflow-btn',
    studioMoreActionsBtn: 'studio-more-actions-btn',
    unpublishWorkflowMenuItem: 'unpublish-workflow-menu-item',
    versionHistoryBtn: 'version-history-btn',
    viewExecutionLink: 'view-execution-link',
    taskNode: (taskId: string) => `task-node-${taskId}`,

    // Publish & Unpublish Dialogs (M3 Actuals)
    publishWorkflowDialog: 'publish-workflow-dialog',
    publishSaveFirstNotice: 'publish-save-first-notice',
    publishChangeNoteInput: 'publish-change-note-input',
    publishChangeNoteError: 'publish-change-note-error',
    publishDialogError: 'publish-dialog-error',
    publishConfirmBtn: 'publish-confirm-btn',
    unpublishWorkflowDialog: 'unpublish-workflow-dialog',
    unpublishNoteInput: 'unpublish-note-input',
    unpublishNoteError: 'unpublish-note-error',
    unpublishDialogError: 'unpublish-dialog-error',
    unpublishConfirmBtn: 'unpublish-confirm-btn',

    // Version History & Audit Drawer (M3 Actuals)
    versionHistoryDrawer: 'version-history-drawer',
    historyTabVersions: 'history-tab-versions',
    historyTabAudits: 'history-tab-audits',
    versionsIncludeBackupsToggle: 'versions-include-backups-toggle',
    versionsRefreshBtn: 'versions-refresh-btn',
    versionsEmptyState: 'versions-empty-state',
    versionsErrorBanner: 'versions-error-banner',
    versionRow: (version: number) => `version-row-${version}`,
    versionLiveBadge: (version: number) => `version-live-badge-${version}`,
    versionPreviewPanel: 'version-preview-panel',
    versionDiffSummary: 'version-diff-summary',
    versionDetailErrorBanner: 'version-detail-error-banner',
    restoreVersionBtn: (version: number) => `restore-version-btn-${version}`,
    versionsPaginationPrev: 'versions-pagination-prev',
    versionsPaginationNext: 'versions-pagination-next',
    drawerAuditActionFilter: 'audit-action-filter',
    drawerAuditsRefreshBtn: 'audits-refresh-btn',
    drawerAuditsEmptyState: 'audits-empty-state',
    drawerAuditsErrorBanner: 'audits-error-banner',
    auditRow: (id: string) => `audit-row-${id}`,
    auditDiffToggle: (id: string) => `audit-diff-toggle-${id}`,
    auditDiffPanel: (id: string) => `audit-diff-panel-${id}`,
    auditsPaginationPrev: 'audits-pagination-prev',
    auditsPaginationNext: 'audits-pagination-next',

    // Restore Version Dialog (M3 Actuals)
    restoreVersionDialog: 'restore-version-dialog',
    restoreDirtyWarning: 'restore-dirty-warning',
    restoreModeDraft: 'restore-mode-draft',
    restoreModePublish: 'restore-mode-publish',
    restoreChangeNoteInput: 'restore-change-note-input',
    restoreChangeNoteError: 'restore-change-note-error',
    restoreDialogError: 'restore-dialog-error',
    restoreConfirmBtn: 'restore-confirm-btn',

    // Workflow List & Cards (Existing + Frozen M4)
    workflowListHeading: 'workflow-list-heading',
    refreshWorkflowsBtn: 'refresh-workflows-btn',
    templatesDialogBtn: 'templates-dialog-btn',
    dialogUseTemplate: (id: string) => `dialog-use-template-${id}`,
    newWorkflowBtnHeader: 'new-workflow-btn-header',
    emptyStateContainer: 'empty-state-container',
    workflowListError: 'workflow-list-error',
    workflowTableContainer: 'workflow-table-container',
    viewToggleList: 'view-toggle-list',
    viewToggleGrid: 'view-toggle-grid',
    workflowRow: (id: string) => `workflow-row-${id}`,
    workflowName: (id: string) => `workflow-name-${id}`,
    openWorkflowBtn: (id: string) => `open-workflow-btn-${id}`,
    workflowCard: (id: string) => `workflow-card-${id}`,
    workflowStatusBadgeById: (id: string) => `workflow-status-badge-${id}`,
    workflowVersionBadgeById: (id: string) => `workflow-version-badge-${id}`,
    workflowUnpublishedIndicatorById: (id: string) => `workflow-unpublished-indicator-${id}`,

    // Org-Wide Audits & Sidebar (Frozen M4)
    navLinkWorkflows: 'nav-link-workflows',
    navLinkExecutions: 'nav-link-executions',
    navLinkAudits: 'nav-link-audits',
    auditsPageHeading: 'audits-page-heading',
    auditsFilterAction: 'audits-filter-action',
    auditsFilterWorkflow: 'audits-filter-workflow',
    auditsFilterActor: 'audits-filter-actor',
    auditsFilterFrom: 'audits-filter-from',
    auditsFilterTo: 'audits-filter-to',
    auditsRefreshBtn: 'audits-refresh-btn',
    auditsTableContainer: 'audits-table-container',
    auditsEmptyState: 'audits-empty-state',
    auditsErrorBanner: 'audits-error-banner',
    auditActionBadge: (id: string) => `audit-action-badge-${id}`,

    // Versioned Execution UI (Existing + Frozen M4)
    executionsListHeading: 'executions-list-heading',
    refreshExecutionsBtn: 'refresh-executions-btn',
    executionsTableContainer: 'executions-table-container',
    executionsEmptyState: 'executions-empty-state',
    executionsErrorBanner: 'executions-error-banner',
    executionRow: (id: string) => `execution-row-${id}`,
    executionVersionBadge: (id: string) => `execution-version-badge-${id}`,
    openExecutionLink: (id: string) => `open-execution-link-${id}`,
    executionHeaderBackBtn: 'execution-header-back-btn',
    executionHeaderTitle: 'execution-header-title',
    executionHeaderRefreshBtn: 'execution-header-refresh-btn',
    openWorkflowDefinitionLink: 'open-workflow-definition-link',
    executionCanvasContainer: 'execution-canvas-container',
    executionErrorView: 'execution-error-view',
    executionWorkflowVersionBadge: 'execution-workflow-version-badge',
} as const;

export function isLiveBackendMode(): boolean {
    return process.env.E2E_LIVE_BACKEND === '1';
}

export function resolveLiveOrigin(page: Page, fallbackOrigin?: string | null): string {
    const currentUrl = page.url();
    if (currentUrl && (currentUrl.startsWith('http://') || currentUrl.startsWith('https://'))) {
        try {
            return new URL(currentUrl).origin;
        } catch {
            // Fall through to fallback origin
        }
    }
    if (fallbackOrigin) {
        return fallbackOrigin;
    }
    return process.env.E2E_ORIGIN || process.env.PLAYWRIGHT_BASE_URL || 'http://localhost:5173';
}

function liveOriginHeaders(page: Page, fallbackOrigin?: string | null): Record<string, string> {
    return { Origin: resolveLiveOrigin(page, fallbackOrigin) };
}

export async function setupLiveBackendSession(
    page: Page,
    role: 'admin' | 'org-admin' | 'user' = 'org-admin',
): Promise<{
    email: string | null;
    userId: string | null;
    organizationId: string | null;
    origin: string;
}> {
    const initialOrigin = resolveLiveOrigin(page);
    const response = await page.request.post('/rest/auth/demo/sign-in', {
        data: { role },
        headers: { Origin: initialOrigin },
    });
    if (!response.ok()) {
        await page.goto('/login');
        const btnTestId =
            role === 'admin'
                ? 'demo-admin-sign-in-btn'
                : role === 'org-admin'
                  ? 'demo-org-admin-sign-in-btn'
                  : 'demo-user-sign-in-btn';
        const signInBtn = page.getByTestId(btnTestId);
        await expect(signInBtn).toBeVisible();
        await signInBtn.click();
        await page.waitForURL((url) => !url.pathname.startsWith('/login'));
    }

    const meResponse = await page.request.get('/rest/auth/me');
    if (!meResponse.ok()) {
        throw new Error(`Live backend /rest/auth/me failed with status ${meResponse.status()}`);
    }
    const me = (await meResponse.json()) as {
        userId?: string | null;
        email?: string | null;
        activeOrganizationId?: string | null;
    };
    if (!me.userId) {
        throw new Error('Live backend session is not authenticated after demo sign-in');
    }
    let resolvedOrigin = initialOrigin;
    const meUrl = meResponse.url();
    if (meUrl && (meUrl.startsWith('http://') || meUrl.startsWith('https://'))) {
        try {
            resolvedOrigin = new URL(meUrl).origin;
        } catch {
            // Keep initialOrigin
        }
    }
    return {
        email: me.email ?? null,
        userId: me.userId ?? null,
        organizationId: me.activeOrganizationId ?? null,
        origin: resolvedOrigin,
    };
}

export function buildHttpTask(
    taskId = 'http_1',
    displayName = 'Fetch Order',
    url = 'https://api.example.com/orders',
): WorkflowTask {
    return {
        taskId,
        type: 'HTTP_TASK',
        parameters: {
            type: 'HTTP_TASK',
            displayName,
            url,
            method: 'GET',
            headers: [],
        },
    };
}

export function buildFormTrigger(
    slug = `e2e-form-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
): TriggerConfig {
    return {
        type: 'FORM',
        form: {
            active: true,
            slug,
            authMode: 'PUBLIC',
            landingPage: {
                pages: [
                    {
                        pageId: 'landing',
                        title: 'Trigger',
                        submitButtonLabel: 'Submit',
                        fields: [{ key: 'email', type: 'EMAIL', label: 'Email', required: true }],
                    },
                ],
            },
        },
    };
}

export function buildWorkflow(overrides: Partial<WorkflowDefinition> = {}): WorkflowDefinition {
    return {
        id: 'wf-1',
        name: 'Order Processing',
        status: 'DRAFT',
        draftVersion: 1,
        publishedVersion: null,
        hasUnpublishedChanges: true,
        tasks: [buildHttpTask()],
        trigger: { type: 'MANUAL' },
        variables: {},
        inputs: [],
        createdAt: '2026-12-24T09:00:00Z',
        updatedAt: '2026-12-24T09:30:00Z',
        ...overrides,
    };
}

export function buildVersionDetail(
    workflowId: string,
    version: number,
    overrides: Partial<WorkflowVersionDetail> = {},
): WorkflowVersionDetail {
    return {
        id: `ver-${workflowId}-${version}`,
        workflowDefinitionId: workflowId,
        version,
        snapshotType: 'PUBLISHED',
        name: `Order Processing v${version}`,
        taskCount: 1,
        triggerType: 'MANUAL',
        publishedAt: `2026-12-24T10:${String(version).padStart(2, '0')}:00Z`,
        publishedBy: 'e2e-user-id',
        publishedByEmail: 'e2e-user@workflow.local',
        changeNote: `Release v${version}`,
        restoredFromVersion: null,
        tasks: [buildHttpTask()],
        trigger: { type: 'MANUAL' },
        layout: null,
        variables: {},
        inputs: [],
        integrationId: null,
        useCaseTitle: null,
        useCaseDescription: null,
        ...overrides,
    };
}

export function toVersionSummary(detail: WorkflowVersionDetail): WorkflowVersionSummary {
    return {
        id: detail.id,
        workflowDefinitionId: detail.workflowDefinitionId,
        version: detail.version,
        snapshotType: detail.snapshotType,
        name: detail.name,
        taskCount: detail.taskCount,
        triggerType: detail.triggerType,
        publishedAt: detail.publishedAt,
        publishedBy: detail.publishedBy,
        publishedByEmail: detail.publishedByEmail,
        changeNote: detail.changeNote,
        restoredFromVersion: detail.restoredFromVersion,
    };
}

export function buildAuditLog(overrides: Partial<WorkflowAuditLog> = {}): WorkflowAuditLog {
    return {
        id: `audit-${Math.random().toString(36).slice(2, 10)}`,
        organizationId: E2E_DEFAULT_ORGANIZATION.id,
        workflowDefinitionId: 'wf-1',
        workflowName: 'Order Processing',
        action: 'CREATED',
        actorUserId: 'e2e-user-id',
        actorEmail: 'e2e-user@workflow.local',
        version: 1,
        publishedVersion: null,
        restoredFromVersion: null,
        summary: 'Created workflow draft',
        changes: [],
        timestamp: '2026-12-24T10:00:00Z',
        ...overrides,
    };
}

export function buildExecution(overrides: Partial<WorkflowExecution> = {}): WorkflowExecution {
    return {
        id: 'exec-1',
        workflowId: 'wf-1',
        workflowDefinitionId: 'wf-1',
        workflowVersion: 1,
        executionType: 'ASYNC',
        triggeredBy: 'MANUAL',
        status: 'COMPLETED',
        startTime: '2026-12-24T11:00:00Z',
        endTime: '2026-12-24T11:00:05Z',
        taskExecutionSummaries: [
            {
                taskExecutionId: 'te-1',
                taskDefinitionId: 'http_1',
                status: 'COMPLETED',
            },
        ],
        ...overrides,
    };
}

export function buildTaskExecution(
    overrides: Partial<WorkflowTaskExecution> = {},
): WorkflowTaskExecution {
    return {
        id: 'te-1',
        workflowExecutionId: 'exec-1',
        workflowDefinitionId: 'wf-1',
        taskDefinitionId: 'http_1',
        taskType: 'HTTP_TASK',
        status: 'COMPLETED',
        startTime: '2026-12-24T11:00:00Z',
        endTime: '2026-12-24T11:00:04Z',
        executionData: { statusCode: 200, body: { ok: true } },
        ...overrides,
    };
}

function maskHeaderMap(headers?: Record<string, string>): Record<string, string> | undefined {
    if (!headers) return headers;
    const masked: Record<string, string> = {};
    for (const [key, value] of Object.entries(headers)) {
        if (value && /authorization|secret|token|api[-_]?key|password/i.test(key)) {
            masked[key] = MASKED_SECRET;
        } else {
            masked[key] = value;
        }
    }
    return masked;
}

export function maskTriggerSecrets(
    trigger?: TriggerConfig | null,
): TriggerConfig | null | undefined {
    if (!trigger) return trigger;
    const cloned = structuredClone(trigger);
    if (cloned.webhook?.inbound) {
        const inbound = cloned.webhook.inbound;
        const hasSecret = Boolean(inbound.secret && inbound.secret.trim().length > 0) || Boolean(inbound.hasInboundSecret);
        if (hasSecret) {
            inbound.hasInboundSecret = true;
            inbound.secret = MASKED_SECRET;
        } else {
            inbound.hasInboundSecret = false;
        }
    }
    if (cloned.webhook?.subscribeHttp?.headers) {
        cloned.webhook.subscribeHttp.headers = maskHeaderMap(cloned.webhook.subscribeHttp.headers);
    }
    if (cloned.webhook?.unsubscribeHttp?.headers) {
        cloned.webhook.unsubscribeHttp.headers = maskHeaderMap(cloned.webhook.unsubscribeHttp.headers);
    }
    if (cloned.poll?.http?.headers) {
        cloned.poll.http.headers = maskHeaderMap(cloned.poll.http.headers);
    }
    return cloned;
}

export function maskWorkflowSecrets(wf: WorkflowDefinition): WorkflowDefinition {
    const cloned = structuredClone(wf);
    if (cloned.trigger) {
        cloned.trigger = maskTriggerSecrets(cloned.trigger) ?? undefined;
    }
    return cloned;
}

export function maskVersionDetailSecrets(detail: WorkflowVersionDetail): WorkflowVersionDetail {
    const cloned = structuredClone(detail);
    if (cloned.trigger !== undefined) {
        cloned.trigger = maskTriggerSecrets(cloned.trigger) ?? null;
    }
    return cloned;
}

export interface SimulatorRouteContext {
    method: string;
    pathname: string;
    searchParams: URLSearchParams;
    route: Route;
    state: VersioningSimulatorState;
}

export type SimulatorInterceptor = (ctx: SimulatorRouteContext) => Promise<boolean> | boolean;

export interface VersioningSimulatorState {
    workflows: Map<string, WorkflowDefinition>;
    versionsByWorkflow: Map<string, WorkflowVersionDetail[]>;
    audits: WorkflowAuditLog[];
    executions: Map<string, WorkflowExecution>;
    taskExecutionsByExecution: Map<string, WorkflowTaskExecution[]>;
    integrations: Integration[];
    nextWorkflowSeq: number;
    nextAuditSeq: number;
    nextExecutionSeq: number;
    timestampTick: number;
    workflowIdMap: Map<string, string>;
    executionIdMap: Map<string, string>;
    auditIdMap: Map<string, string>;
    liveActorEmail: string | null;
    liveOrganizationId: string | null;
    liveOrigin: string | null;
    liveIntegrationId: string | null;
    resolveWorkflowId: (logicalId: string) => string;
    resolveExecutionId: (logicalId: string) => string;
    resolveAuditId: (logicalId: string) => string;
    upsertWorkflow: (
        wf: WorkflowDefinition,
        versions?: WorkflowVersionDetail[],
    ) => Promise<string>;
    seedExecution: (
        exec: WorkflowExecution,
        taskExecutions?: WorkflowTaskExecution[],
    ) => Promise<string>;
    seedAudits: (audits: WorkflowAuditLog[]) => Promise<void>;
    resolveLatestAuditId: (
        workflowLogicalId: string,
        action?: WorkflowAuditAction,
    ) => Promise<string>;
    clearOrgWorkflowsIfLive: () => Promise<void>;
}

export interface VersioningSimulationOptions {
    workflows?: WorkflowDefinition[];
    versions?: WorkflowVersionDetail[];
    audits?: WorkflowAuditLog[];
    executions?: WorkflowExecution[];
    taskExecutions?: WorkflowTaskExecution[];
    integrations?: Integration[];
    interceptor?: SimulatorInterceptor;
    actorEmail?: string;
    actorUserId?: string;
}

function paginate<T>(items: T[], page: number, size: number): PageResponse<T> {
    const safeSize = Math.min(Math.max(size, 1), 100);
    const safePage = Math.max(page, 0);
    const start = safePage * safeSize;
    return {
        content: items.slice(start, start + safeSize),
        totalElements: items.length,
        totalPages: items.length === 0 ? 0 : Math.ceil(items.length / safeSize),
        number: safePage,
        size: safeSize,
    };
}

function computeDraftChanges(
    previous: WorkflowDefinition,
    next: WorkflowDefinition,
): WorkflowAuditChange[] {
    const changes: WorkflowAuditChange[] = [];
    if (previous.name !== next.name) {
        changes.push({
            field: 'name',
            changeType: 'MODIFIED',
            detail: `Changed from '${previous.name}' to '${next.name}'`,
        });
    }
    if (JSON.stringify(previous.tasks) !== JSON.stringify(next.tasks)) {
        changes.push({
            field: 'tasks',
            changeType: 'MODIFIED',
            detail: `Task count: ${previous.tasks.length} -> ${next.tasks.length}`,
        });
    }
    if (JSON.stringify(previous.trigger ?? null) !== JSON.stringify(next.trigger ?? null)) {
        changes.push({
            field: 'trigger',
            changeType: 'MODIFIED',
            detail: `${previous.trigger?.type ?? 'MANUAL'} -> ${next.trigger?.type ?? 'MANUAL'}`,
        });
    }
    if (changes.length === 0) {
        changes.push({ field: 'draft', changeType: 'UPDATED', detail: 'Draft saved' });
    }
    return changes;
}

function parseBoundTimestamp(raw: string, isEndOfDay: boolean): number | null {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    if (/^\d{4}-\d{2}-\d{2}$/.test(trimmed)) {
        const suffix = isEndOfDay ? 'T23:59:59.999Z' : 'T00:00:00.000Z';
        const parsed = Date.parse(`${trimmed}${suffix}`);
        return Number.isNaN(parsed) ? null : parsed;
    }
    if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(trimmed)) {
        const suffix = isEndOfDay ? ':59.999Z' : ':00.000Z';
        const parsed = Date.parse(`${trimmed}${suffix}`);
        return Number.isNaN(parsed) ? null : parsed;
    }
    const parsed = Date.parse(trimmed);
    return Number.isNaN(parsed) ? null : parsed;
}

function mergeIncomingTrigger(
    existingTrigger: TriggerConfig | undefined,
    incomingTrigger: TriggerConfig | undefined,
): TriggerConfig | undefined {
    if (!incomingTrigger) return existingTrigger;
    const merged = structuredClone(incomingTrigger);
    const existingSecret = existingTrigger?.webhook?.inbound?.secret;
    if (merged.webhook?.inbound) {
        const incomingInbound = merged.webhook.inbound;
        if (
            (incomingInbound.secret === MASKED_SECRET ||
                (!incomingInbound.secret && incomingInbound.hasInboundSecret)) &&
            existingSecret
        ) {
            incomingInbound.secret = existingSecret;
        }
    }
    return merged;
}

async function ensureLiveIntegrationId(
    page: Page,
    state: VersioningSimulatorState,
    headers: Record<string, string>,
): Promise<string> {
    if (state.liveIntegrationId) {
        return state.liveIntegrationId;
    }

    const listRes = await page.request.get('/rest/integrations');
    if (listRes.ok()) {
        const integrations = (await listRes.json()) as Array<{
            id?: string;
            organizationId?: string | null;
            status?: string;
        }>;
        const orgOwned = integrations.find(
            (item) =>
                Boolean(item.id) &&
                Boolean(item.organizationId) &&
                (!state.liveOrganizationId || item.organizationId === state.liveOrganizationId),
        );
        if (orgOwned?.id) {
            state.liveIntegrationId = orgOwned.id;
            return orgOwned.id;
        }
    }

    let connectorId: string | undefined;
    const connRes = await page.request.get('/rest/connectors');
    if (connRes.ok()) {
        const connectors = (await connRes.json()) as Array<{ connectorId?: string }>;
        connectorId = connectors.find((c) => Boolean(c.connectorId))?.connectorId;
    }
    if (!connectorId) {
        connectorId = `e2e-audit-conn-${Date.now()}`;
        const createConnRes = await page.request.post('/rest/connectors', {
            headers,
            data: {
                connectorId,
                displayName: 'E2E Audit Connector',
                category: 'Utility',
                taskType: 'HTTP_TASK',
                baseUrl: 'https://api.example.com',
                authType: 'NONE',
                enabled: true,
            },
        });
        if (!createConnRes.ok()) {
            throw new Error(
                `Failed to create fallback live connector ${connectorId}: ${createConnRes.status()}`,
            );
        }
    }

    const createIntRes = await page.request.post('/rest/integrations', {
        headers,
        data: {
            name: `E2E Audit Integration ${Date.now()}`,
            sourceConnectorId: connectorId,
            destinationConnectorId: connectorId,
            description: 'Integration created for E2E audit seeding',
        },
    });
    if (!createIntRes.ok()) {
        throw new Error(`Failed to create live integration: ${createIntRes.status()}`);
    }
    const created = (await createIntRes.json()) as { id?: string };
    if (!created.id) {
        throw new Error('Created live integration missing id');
    }
    state.liveIntegrationId = created.id;
    return created.id;
}

async function seedLiveWorkflow(
    page: Page,
    state: VersioningSimulatorState,
    wf: WorkflowDefinition,
    versions: WorkflowVersionDetail[] = [],
): Promise<string> {
    const logicalId = wf.id ?? `wf-live-${++state.nextWorkflowSeq}`;
    const existingRealId = state.workflowIdMap.get(logicalId);
    const headers = liveOriginHeaders(page, state.liveOrigin);
    const basePayload: WorkflowDefinition = {
        name: wf.name,
        tasks: wf.tasks.length > 0 ? wf.tasks : [buildHttpTask()],
        trigger: wf.trigger ?? { type: 'MANUAL' },
        inputs: wf.inputs ?? [],
        variables: wf.variables ?? {},
        ...(wf.layout ? { layout: wf.layout } : {}),
    };

    let realId = existingRealId;
    let existingPublishedVersion = 0;
    if (!realId) {
        const createRes = await page.request.post('/rest/workflows', {
            data: basePayload,
            headers,
        });
        if (!createRes.ok()) {
            throw new Error(`Failed to seed live workflow ${logicalId}: ${createRes.status()}`);
        }
        const created = (await createRes.json()) as WorkflowDefinition;
        if (!created.id) {
            throw new Error(`Seeded live workflow ${logicalId} missing id`);
        }
        realId = created.id;
        state.workflowIdMap.set(logicalId, realId);
    } else {
        const currentRes = await page.request.get(`/rest/workflows/${realId}`);
        if (currentRes.ok()) {
            const currentWf = (await currentRes.json()) as WorkflowDefinition;
            existingPublishedVersion = currentWf.publishedVersion ?? 0;
        }
        const updateRes = await page.request.put(`/rest/workflows/${realId}`, {
            data: basePayload,
            headers,
        });
        if (!updateRes.ok()) {
            throw new Error(`Failed to update live workflow ${realId}: ${updateRes.status()}`);
        }
    }

    let publishedInSeed = false;
    const sortedVersions = [...versions].sort((a, b) => a.version - b.version);
    for (const ver of sortedVersions) {
        if (ver.snapshotType === 'PRE_RESTORE_BACKUP' || ver.version <= existingPublishedVersion) {
            continue;
        }
        const verPayload: WorkflowDefinition = {
            name: ver.name,
            tasks: ver.tasks.length > 0 ? ver.tasks : [buildHttpTask()],
            trigger: ver.trigger ?? { type: 'MANUAL' },
            inputs: ver.inputs ?? [],
            variables: ver.variables ?? {},
            ...(ver.layout ? { layout: ver.layout } : {}),
        };
        const verPutRes = await page.request.put(`/rest/workflows/${realId}`, {
            data: verPayload,
            headers,
        });
        if (!verPutRes.ok()) {
            throw new Error(
                `Failed to update draft for live v${ver.version} on ${realId}: ${verPutRes.status()}`,
            );
        }
        const pubRes = await page.request.post(`/rest/workflows/${realId}/publish`, {
            data: ver.changeNote ? { changeNote: ver.changeNote } : {},
            headers,
        });
        if (!pubRes.ok()) {
            throw new Error(
                `Failed to publish live version v${ver.version} for ${realId}: ${pubRes.status()}`,
            );
        }
        publishedInSeed = true;
    }

    if (sortedVersions.length === 0 && wf.status === 'PUBLISHED') {
        const targetPub = wf.publishedVersion ?? 1;
        for (let idx = existingPublishedVersion + 1; idx <= targetPub; idx += 1) {
            if (idx > 1) {
                const draftPutRes = await page.request.put(`/rest/workflows/${realId}`, {
                    data: basePayload,
                    headers,
                });
                if (!draftPutRes.ok()) {
                    throw new Error(
                        `Failed to update draft before live publish v${idx}: ${draftPutRes.status()}`,
                    );
                }
            }
            const pubRes = await page.request.post(`/rest/workflows/${realId}/publish`, {
                data: { changeNote: `Seed v${idx}` },
                headers,
            });
            if (!pubRes.ok()) {
                throw new Error(`Failed to seed live publish v${idx}: ${pubRes.status()}`);
            }
            publishedInSeed = true;
        }
    }

    if (
        wf.status === 'PUBLISHED' &&
        wf.hasUnpublishedChanges &&
        (!existingRealId || publishedInSeed)
    ) {
        const dirtyPutRes = await page.request.put(`/rest/workflows/${realId}`, {
            data: basePayload,
            headers,
        });
        if (!dirtyPutRes.ok()) {
            throw new Error(
                `Failed to mark live workflow ${realId} dirty: ${dirtyPutRes.status()}`,
            );
        }
    } else if (wf.status === 'DRAFT' && sortedVersions.length > 0) {
        const unpubRes = await page.request.post(`/rest/workflows/${realId}/unpublish`, {
            data: {},
            headers,
        });
        if (!unpubRes.ok()) {
            throw new Error(`Failed to unpublish live workflow ${realId}: ${unpubRes.status()}`);
        }
    }

    return realId;
}

async function seedLiveExecution(
    page: Page,
    state: VersioningSimulatorState,
    exec: WorkflowExecution,
): Promise<string> {
    const realWfId = state.resolveWorkflowId(exec.workflowId);
    const headers = liveOriginHeaders(page, state.liveOrigin);
    if (exec.workflowVersion == null) {
        const res = await page.request.post(`/rest/executions/${realWfId}?executionType=ASYNC`, {
            headers,
        });
        if (!res.ok()) {
            throw new Error(`Failed to trigger live draft execution: ${res.status()}`);
        }
        const created = (await res.json()) as WorkflowExecution;
        state.executionIdMap.set(exec.id, created.id);
        return created.id;
    }

    const wfRes = await page.request.get(`/rest/workflows/${realWfId}`);
    if (!wfRes.ok()) {
        throw new Error(`Failed to fetch workflow ${realWfId} for live execution seed`);
    }
    const wf = (await wfRes.json()) as WorkflowDefinition;
    let slug = wf.trigger?.type === 'FORM' ? wf.trigger.form?.slug : undefined;
    if (!slug) {
        slug = `e2e-pin-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
        const formWf: WorkflowDefinition = {
            ...wf,
            trigger: buildFormTrigger(slug),
        };
        const putRes = await page.request.put(`/rest/workflows/${realWfId}`, {
            data: formWf,
            headers,
        });
        if (!putRes.ok()) {
            throw new Error(`Failed to attach form trigger for execution seed: ${putRes.status()}`);
        }
        const pubRes = await page.request.post(`/rest/workflows/${realWfId}/publish`, {
            data: { changeNote: 'Enable form trigger for pinned execution' },
            headers,
        });
        if (!pubRes.ok()) {
            throw new Error(`Failed to publish form trigger for execution seed: ${pubRes.status()}`);
        }
    }
    const submitRes = await page.request.post(`/rest/forms/public/${slug}/submit`, {
        data: { answers: { email: 'e2e@workflow.local' } },
        headers,
    });
    if (!submitRes.ok()) {
        throw new Error(`Failed to submit live form trigger ${slug}: ${submitRes.status()}`);
    }
    const submitBody = (await submitRes.json()) as { next?: { executionId?: string } };
    const realExecId = submitBody.next?.executionId;
    if (!realExecId) {
        throw new Error(`Live form submission for ${slug} did not return executionId`);
    }
    state.executionIdMap.set(exec.id, realExecId);
    return realExecId;
}

export async function setupVersioningSimulation(
    page: Page,
    options: VersioningSimulationOptions = {},
): Promise<VersioningSimulatorState> {
    const liveMode = isLiveBackendMode();
    let liveActorEmail: string | null = options.actorEmail ?? 'e2e-user@workflow.local';
    let liveOrganizationId: string | null = null;
    let liveOrigin: string | null = null;

    if (liveMode) {
        const session = await setupLiveBackendSession(page);
        liveActorEmail = session.email;
        liveOrganizationId = session.organizationId;
        liveOrigin = session.origin;
    } else {
        await setupAuthenticatedSession(page);
    }

    const state: VersioningSimulatorState = {
        workflows: new Map(),
        versionsByWorkflow: new Map(),
        audits: structuredClone(options.audits ?? []),
        executions: new Map(),
        taskExecutionsByExecution: new Map(),
        integrations: structuredClone(options.integrations ?? []),
        nextWorkflowSeq: 100,
        nextAuditSeq: 100,
        nextExecutionSeq: 100,
        timestampTick: 0,
        workflowIdMap: new Map(),
        executionIdMap: new Map(),
        auditIdMap: new Map(),
        liveActorEmail,
        liveOrganizationId,
        liveOrigin,
        liveIntegrationId: null,
        resolveWorkflowId: (logicalId: string) => state.workflowIdMap.get(logicalId) ?? logicalId,
        resolveExecutionId: (logicalId: string) => state.executionIdMap.get(logicalId) ?? logicalId,
        resolveAuditId: (logicalId: string) => state.auditIdMap.get(logicalId) ?? logicalId,
        upsertWorkflow: async (wf: WorkflowDefinition, versions: WorkflowVersionDetail[] = []) => {
            const logicalId = wf.id ?? `wf-sim-${++state.nextWorkflowSeq}`;
            const normalizedWf = structuredClone({ ...wf, id: logicalId });
            if (liveMode) {
                return seedLiveWorkflow(page, state, normalizedWf, versions);
            }
            state.workflows.set(logicalId, normalizedWf);
            if (versions.length > 0) {
                const sorted = structuredClone(versions).sort((a, b) => b.version - a.version);
                state.versionsByWorkflow.set(logicalId, sorted);
            }
            return logicalId;
        },
        seedExecution: async (
            exec: WorkflowExecution,
            taskExecutions: WorkflowTaskExecution[] = [],
        ) => {
            if (liveMode) {
                return seedLiveExecution(page, state, exec);
            }
            state.executions.set(exec.id, structuredClone(exec));
            if (taskExecutions.length > 0) {
                state.taskExecutionsByExecution.set(exec.id, structuredClone(taskExecutions));
            }
            return exec.id;
        },
        seedAudits: async (audits: WorkflowAuditLog[]) => {
            if (!liveMode) {
                state.audits = structuredClone(audits);
                return;
            }
            const headers = liveOriginHeaders(page, state.liveOrigin);
            const chronological = [...audits].sort(
                (a, b) => Date.parse(a.timestamp) - Date.parse(b.timestamp),
            );
            for (const entry of chronological) {
                const wfLogicalId = entry.workflowDefinitionId;
                let realWfId = state.workflowIdMap.get(wfLogicalId);
                if (!realWfId && entry.action !== 'CREATED') {
                    realWfId = await seedLiveWorkflow(
                        page,
                        state,
                        buildWorkflow({
                            id: wfLogicalId,
                            name: entry.workflowName ?? 'Seeded Audit Workflow',
                        }),
                    );
                }
                if (entry.action === 'CREATED') {
                    realWfId = await seedLiveWorkflow(
                        page,
                        state,
                        buildWorkflow({
                            id: wfLogicalId,
                            name: entry.workflowName ?? 'Seeded Audit Workflow',
                        }),
                    );
                } else if (realWfId && entry.action === 'DRAFT_UPDATED') {
                    await page.request.put(`/rest/workflows/${realWfId}`, {
                        data: buildWorkflow({
                            id: realWfId,
                            name: entry.workflowName ?? 'Seeded Audit Workflow',
                        }),
                        headers,
                    });
                } else if (realWfId && entry.action === 'PUBLISHED') {
                    await page.request.post(`/rest/workflows/${realWfId}/publish`, {
                        data: { changeNote: entry.summary },
                        headers,
                    });
                } else if (realWfId && entry.action === 'UNPUBLISHED') {
                    await page.request.post(`/rest/workflows/${realWfId}/unpublish`, {
                        data: { note: entry.summary },
                        headers,
                    });
                } else if (realWfId && entry.action === 'VERSION_RESTORED') {
                    await page.request.post(
                        `/rest/workflows/${realWfId}/versions/${entry.restoredFromVersion ?? 1}/restore`,
                        { data: { publish: false, changeNote: entry.summary }, headers },
                    );
                } else if (realWfId && entry.action === 'INTEGRATION_ASSIGNED') {
                    const intId = await ensureLiveIntegrationId(page, state, headers);
                    const currentWfRes = await page.request.get(`/rest/workflows/${realWfId}`);
                    if (currentWfRes.ok()) {
                        const currentWf = (await currentWfRes.json()) as WorkflowDefinition;
                        if (currentWf.integrationId && currentWf.integrationId !== intId) {
                            await page.request.delete(
                                `/rest/integrations/${currentWf.integrationId}/use-cases/${realWfId}`,
                                { headers },
                            );
                        }
                    }
                    const assignRes = await page.request.post(
                        `/rest/integrations/${intId}/use-cases`,
                        {
                            headers,
                            data: {
                                workflowId: realWfId,
                                useCaseTitle: entry.workflowName
                                    ? `${entry.workflowName} Use Case`
                                    : 'E2E Use Case',
                                useCaseDescription: entry.summary ?? 'E2E audit integration assignment',
                            },
                        },
                    );
                    if (!assignRes.ok()) {
                        throw new Error(
                            `Failed to seed INTEGRATION_ASSIGNED for ${realWfId}: ${assignRes.status()}`,
                        );
                    }
                } else if (realWfId && entry.action === 'INTEGRATION_REMOVED') {
                    let assignedIntId: string | null | undefined = null;
                    const currentWfRes = await page.request.get(`/rest/workflows/${realWfId}`);
                    if (currentWfRes.ok()) {
                        const currentWf = (await currentWfRes.json()) as WorkflowDefinition;
                        assignedIntId = currentWf.integrationId;
                    }
                    if (!assignedIntId) {
                        assignedIntId = await ensureLiveIntegrationId(page, state, headers);
                        const assignRes = await page.request.post(
                            `/rest/integrations/${assignedIntId}/use-cases`,
                            {
                                headers,
                                data: {
                                    workflowId: realWfId,
                                    useCaseTitle: entry.workflowName
                                        ? `${entry.workflowName} Use Case`
                                        : 'E2E Use Case',
                                    useCaseDescription: 'Temporary assignment before removal audit',
                                },
                            },
                        );
                        if (!assignRes.ok()) {
                            throw new Error(
                                `Failed to assign integration before INTEGRATION_REMOVED for ${realWfId}: ${assignRes.status()}`,
                            );
                        }
                    }
                    const removeRes = await page.request.delete(
                        `/rest/integrations/${assignedIntId}/use-cases/${realWfId}`,
                        { headers },
                    );
                    if (!removeRes.ok()) {
                        throw new Error(
                            `Failed to seed INTEGRATION_REMOVED for ${realWfId}: ${removeRes.status()}`,
                        );
                    }
                } else if (realWfId && entry.action === 'DELETED') {
                    await page.request.delete(`/rest/workflows/${realWfId}`, { headers });
                }
                if (realWfId) {
                    const auditRes = await page.request.get(
                        `/rest/audits?workflowDefinitionId=${encodeURIComponent(realWfId)}&action=${encodeURIComponent(entry.action)}&size=1`,
                    );
                    if (auditRes.ok()) {
                        const pageBody = (await auditRes.json()) as PageResponse<WorkflowAuditLog>;
                        const realAudit = pageBody.content[0];
                        if (realAudit) {
                            state.auditIdMap.set(entry.id, realAudit.id);
                        }
                    }
                }
            }
        },
        resolveLatestAuditId: async (workflowLogicalId: string, action?: WorkflowAuditAction) => {
            const resolvedWfId = state.resolveWorkflowId(workflowLogicalId);
            if (!liveMode) {
                const match = [...state.audits]
                    .sort((a, b) => Date.parse(b.timestamp) - Date.parse(a.timestamp))
                    .find(
                        (a) =>
                            a.workflowDefinitionId === resolvedWfId &&
                            (!action || a.action === action),
                    );
                if (!match) {
                    throw new Error(
                        `No simulated audit found for workflow=${resolvedWfId}, action=${action ?? 'ANY'}`,
                    );
                }
                return match.id;
            }
            const query = new URLSearchParams({
                workflowDefinitionId: resolvedWfId,
                size: '1',
                ...(action ? { action } : {}),
            });
            const res = await page.request.get(`/rest/audits?${query.toString()}`);
            if (!res.ok()) {
                throw new Error(`Failed to resolve live audit ID: ${res.status()}`);
            }
            const body = (await res.json()) as PageResponse<WorkflowAuditLog>;
            const found = body.content[0];
            if (!found) {
                throw new Error(
                    `No live audit found for workflow=${resolvedWfId}, action=${action ?? 'ANY'}`,
                );
            }
            return found.id;
        },
        clearOrgWorkflowsIfLive: async () => {
            if (!liveMode) {
                state.workflows.clear();
                return;
            }
            const headers = liveOriginHeaders(page, state.liveOrigin);
            const res = await page.request.get('/rest/workflows');
            if (!res.ok()) return;
            const existing = (await res.json()) as WorkflowDefinition[];
            for (const wf of existing) {
                if (wf.id) {
                    await page.request.delete(`/rest/workflows/${wf.id}`, { headers });
                }
            }
        },
    };

    if (liveMode) {
        const versionsByWf = new Map<string, WorkflowVersionDetail[]>();
        for (const ver of options.versions ?? []) {
            const list = versionsByWf.get(ver.workflowDefinitionId) ?? [];
            list.push(ver);
            versionsByWf.set(ver.workflowDefinitionId, list);
        }
        for (const wf of options.workflows ?? []) {
            await state.upsertWorkflow(wf, wf.id ? versionsByWf.get(wf.id) ?? [] : []);
        }
        if (options.audits && options.audits.length > 0) {
            await state.seedAudits(options.audits);
        }
        for (const exec of options.executions ?? []) {
            await state.seedExecution(exec);
        }

        await page.route('**/rest/**', async (route) => {
            const url = new URL(route.request().url());
            const rawPathname = url.pathname;
            const pathname = rawPathname.startsWith('/rest')
                ? rawPathname.slice('/rest'.length) || '/'
                : rawPathname;
            const method = route.request().method().toUpperCase();
            const searchParams = url.searchParams;

            if (options.interceptor) {
                const handled = await options.interceptor({
                    method,
                    pathname,
                    searchParams,
                    route,
                    state,
                });
                if (handled) {
                    return;
                }
            }

            await route.fallback();
        });

        return state;
    }

    for (const wf of options.workflows ?? []) {
        if (wf.id) {
            state.workflows.set(wf.id, structuredClone(wf));
        }
    }

    for (const ver of options.versions ?? []) {
        const list = state.versionsByWorkflow.get(ver.workflowDefinitionId) ?? [];
        list.push(structuredClone(ver));
        list.sort((a, b) => b.version - a.version);
        state.versionsByWorkflow.set(ver.workflowDefinitionId, list);
    }

    for (const exec of options.executions ?? []) {
        state.executions.set(exec.id, structuredClone(exec));
    }

    for (const te of options.taskExecutions ?? []) {
        const list = state.taskExecutionsByExecution.get(te.workflowExecutionId) ?? [];
        list.push(structuredClone(te));
        state.taskExecutionsByExecution.set(te.workflowExecutionId, list);
    }

    const actorEmail = options.actorEmail ?? 'e2e-user@workflow.local';
    const actorUserId = options.actorUserId ?? 'e2e-user-id';

    const nextTimestamp = (): string => {
        state.timestampTick += 1;
        const base = Date.parse('2026-12-24T12:00:00Z');
        return new Date(base + state.timestampTick * 1000).toISOString();
    };

    const appendAudit = (entry: Omit<WorkflowAuditLog, 'id' | 'organizationId' | 'timestamp'>): void => {
        state.nextAuditSeq += 1;
        state.audits.unshift({
            id: `audit-sim-${state.nextAuditSeq}`,
            organizationId: E2E_DEFAULT_ORGANIZATION.id,
            timestamp: nextTimestamp(),
            ...entry,
        });
    };

    await page.route('**/rest/**', async (route) => {
        const url = new URL(route.request().url());
        const rawPathname = url.pathname;
        const pathname = rawPathname.startsWith('/rest')
            ? rawPathname.slice('/rest'.length) || '/'
            : rawPathname;
        const method = route.request().method().toUpperCase();
        const searchParams = url.searchParams;

        if (options.interceptor) {
            const handled = await options.interceptor({
                method,
                pathname,
                searchParams,
                route,
                state,
            });
            if (handled) {
                return;
            }
        }

        // POST /workflows/test-node -> never produces audit logs
        if (method === 'POST' && pathname === '/workflows/test-node') {
            await route.fulfill({
                json: {
                    success: true,
                    targetResult: { statusCode: 200 },
                    newSampleData: {},
                },
            });
            return;
        }

        // POST /workflows/:id/publish
        const publishMatch = pathname.match(/^\/workflows\/([^/]+)\/publish$/);
        if (method === 'POST' && publishMatch) {
            const wfId = decodeURIComponent(publishMatch[1]);
            const wf = state.workflows.get(wfId);
            if (!wf) {
                await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                return;
            }
            if (!wf.name?.trim() || !Array.isArray(wf.tasks) || wf.tasks.length === 0) {
                await route.fulfill({
                    status: 400,
                    json: {
                        message: 'Workflow must have a name and at least one task before publishing',
                    },
                });
                return;
            }
            const body = (route.request().postDataJSON() ?? {}) as { changeNote?: string };
            if (body.changeNote && body.changeNote.length > 500) {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Change note must be 500 characters or fewer' },
                });
                return;
            }

            const existingVersions = state.versionsByWorkflow.get(wfId) ?? [];
            const nextVersionNum = existingVersions.reduce((max, v) => Math.max(max, v.version), 0) + 1;
            const now = nextTimestamp();

            const createdVersion: WorkflowVersionDetail = {
                id: `ver-${wfId}-${nextVersionNum}`,
                workflowDefinitionId: wfId,
                version: nextVersionNum,
                snapshotType: 'PUBLISHED',
                name: wf.name,
                taskCount: wf.tasks.length,
                triggerType: wf.trigger?.type ?? 'MANUAL',
                publishedAt: now,
                publishedBy: actorUserId,
                publishedByEmail: actorEmail,
                changeNote: body.changeNote ?? null,
                restoredFromVersion: null,
                tasks: structuredClone(wf.tasks),
                trigger: wf.trigger ? structuredClone(wf.trigger) : { type: 'MANUAL' },
                layout: wf.layout ? structuredClone(wf.layout) : null,
                variables: wf.variables ? structuredClone(wf.variables) : {},
                inputs: wf.inputs ? structuredClone(wf.inputs) : [],
                integrationId: wf.integrationId ?? null,
                useCaseTitle: wf.useCaseTitle ?? null,
                useCaseDescription: wf.useCaseDescription ?? null,
            };

            state.versionsByWorkflow.set(wfId, [createdVersion, ...existingVersions]);
            const updatedWorkflow: WorkflowDefinition = {
                ...wf,
                status: 'PUBLISHED',
                publishedVersion: nextVersionNum,
                hasUnpublishedChanges: false,
                updatedAt: now,
            };
            state.workflows.set(wfId, updatedWorkflow);

            appendAudit({
                workflowDefinitionId: wfId,
                workflowName: updatedWorkflow.name,
                action: 'PUBLISHED',
                actorUserId,
                actorEmail,
                version: updatedWorkflow.draftVersion ?? 1,
                publishedVersion: nextVersionNum,
                restoredFromVersion: null,
                summary: body.changeNote
                    ? `Published v${nextVersionNum}: ${body.changeNote}`
                    : `Published version v${nextVersionNum}`,
                changes: [
                    {
                        field: 'publishedVersion',
                        changeType: 'UPDATED',
                        detail: `${wf.publishedVersion ?? 'none'} -> v${nextVersionNum}`,
                    },
                ],
            });

            await route.fulfill({
                json: {
                    workflow: maskWorkflowSecrets(updatedWorkflow),
                    version: maskVersionDetailSecrets(createdVersion),
                },
            });
            return;
        }

        // POST /workflows/:id/unpublish
        const unpublishMatch = pathname.match(/^\/workflows\/([^/]+)\/unpublish$/);
        if (method === 'POST' && unpublishMatch) {
            const wfId = decodeURIComponent(unpublishMatch[1]);
            const wf = state.workflows.get(wfId);
            if (!wf) {
                await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                return;
            }
            if (wf.status !== 'PUBLISHED' || wf.publishedVersion == null) {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Workflow is not currently published' },
                });
                return;
            }
            const body = (route.request().postDataJSON() ?? {}) as { note?: string };
            if (body.note && body.note.length > 500) {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Note must be 500 characters or fewer' },
                });
                return;
            }
            const prevPublished = wf.publishedVersion ?? null;
            const now = nextTimestamp();
            const updatedWorkflow: WorkflowDefinition = {
                ...wf,
                status: 'DRAFT',
                publishedVersion: null,
                hasUnpublishedChanges: true,
                updatedAt: now,
            };
            state.workflows.set(wfId, updatedWorkflow);

            appendAudit({
                workflowDefinitionId: wfId,
                workflowName: updatedWorkflow.name,
                action: 'UNPUBLISHED',
                actorUserId,
                actorEmail,
                version: updatedWorkflow.draftVersion ?? 1,
                publishedVersion: null,
                restoredFromVersion: null,
                summary: body.note
                    ? `Unpublished workflow: ${body.note}`
                    : 'Unpublished workflow and deactivated live triggers',
                changes: [
                    {
                        field: 'status',
                        changeType: 'UPDATED',
                        detail: `PUBLISHED (v${prevPublished ?? '?'}) -> DRAFT`,
                    },
                ],
            });

            await route.fulfill({ json: maskWorkflowSecrets(updatedWorkflow) });
            return;
        }

        // POST /workflows/:id/versions/:version/restore
        const restoreMatch = pathname.match(/^\/workflows\/([^/]+)\/versions\/(\d+)\/restore$/);
        if (method === 'POST' && restoreMatch) {
            const wfId = decodeURIComponent(restoreMatch[1]);
            const targetVerNum = Number(restoreMatch[2]);
            const wf = state.workflows.get(wfId);
            if (!wf) {
                await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                return;
            }
            const versions = [...(state.versionsByWorkflow.get(wfId) ?? [])];
            const target = versions.find((v) => v.version === targetVerNum);
            if (!target) {
                await route.fulfill({
                    status: 404,
                    json: { message: `Version v${targetVerNum} not found` },
                });
                return;
            }
            if (!target.name?.trim() || !Array.isArray(target.tasks) || target.tasks.length === 0) {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Target snapshot failed workflow validation' },
                });
                return;
            }
            const body = (route.request().postDataJSON() ?? {}) as {
                publish?: boolean;
                changeNote?: string;
            };
            if (body.changeNote && body.changeNote.length > 500) {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Change note must be 500 characters or fewer' },
                });
                return;
            }

            const now = nextTimestamp();
            let backupSummary: WorkflowVersionSummary | null = null;
            if (wf.hasUnpublishedChanges) {
                const backupVerNum = versions.reduce((m, v) => Math.max(m, v.version), 0) + 1;
                const backupDetail: WorkflowVersionDetail = {
                    id: `ver-${wfId}-${backupVerNum}`,
                    workflowDefinitionId: wfId,
                    version: backupVerNum,
                    snapshotType: 'PRE_RESTORE_BACKUP',
                    name: wf.name,
                    taskCount: wf.tasks.length,
                    triggerType: wf.trigger?.type ?? 'MANUAL',
                    publishedAt: now,
                    publishedBy: actorUserId,
                    publishedByEmail: actorEmail,
                    changeNote: `Pre-restore backup before restoring v${targetVerNum}`,
                    restoredFromVersion: null,
                    tasks: structuredClone(wf.tasks),
                    trigger: wf.trigger ? structuredClone(wf.trigger) : { type: 'MANUAL' },
                    layout: wf.layout ? structuredClone(wf.layout) : null,
                    variables: wf.variables ? structuredClone(wf.variables) : {},
                    inputs: wf.inputs ? structuredClone(wf.inputs) : [],
                    integrationId: wf.integrationId ?? null,
                    useCaseTitle: wf.useCaseTitle ?? null,
                    useCaseDescription: wf.useCaseDescription ?? null,
                };
                versions.unshift(backupDetail);
                backupSummary = toVersionSummary(backupDetail);
            }

            const nextDraftVersion = (wf.draftVersion ?? 1) + 1;
            let publishedDetail: WorkflowVersionDetail | null = null;
            let updatedWorkflow: WorkflowDefinition = {
                ...wf,
                name: target.name,
                tasks: structuredClone(target.tasks),
                trigger: target.trigger ? structuredClone(target.trigger) : { type: 'MANUAL' },
                layout: target.layout ? structuredClone(target.layout) : undefined,
                variables: target.variables ? structuredClone(target.variables) : {},
                inputs: target.inputs ? structuredClone(target.inputs) : [],
                integrationId: target.integrationId ?? undefined,
                useCaseTitle: target.useCaseTitle ?? undefined,
                useCaseDescription: target.useCaseDescription ?? undefined,
                draftVersion: nextDraftVersion,
                updatedAt: now,
            };

            appendAudit({
                workflowDefinitionId: wfId,
                workflowName: updatedWorkflow.name,
                action: 'VERSION_RESTORED',
                actorUserId,
                actorEmail,
                version: nextDraftVersion,
                publishedVersion: wf.publishedVersion ?? null,
                restoredFromVersion: targetVerNum,
                summary: body.changeNote
                    ? `Restored v${targetVerNum}: ${body.changeNote}`
                    : `Restored draft from v${targetVerNum}`,
                changes: [
                    {
                        field: 'draftVersion',
                        changeType: 'RESTORED',
                        detail: `Restored from v${targetVerNum}`,
                    },
                ],
            });

            if (body.publish) {
                const nextPubNum = versions.reduce((m, v) => Math.max(m, v.version), 0) + 1;
                publishedDetail = {
                    id: `ver-${wfId}-${nextPubNum}`,
                    workflowDefinitionId: wfId,
                    version: nextPubNum,
                    snapshotType: 'PUBLISHED',
                    name: updatedWorkflow.name,
                    taskCount: updatedWorkflow.tasks.length,
                    triggerType: updatedWorkflow.trigger?.type ?? 'MANUAL',
                    publishedAt: nextTimestamp(),
                    publishedBy: actorUserId,
                    publishedByEmail: actorEmail,
                    changeNote: body.changeNote ?? null,
                    restoredFromVersion: targetVerNum,
                    tasks: structuredClone(updatedWorkflow.tasks),
                    trigger: updatedWorkflow.trigger
                        ? structuredClone(updatedWorkflow.trigger)
                        : { type: 'MANUAL' },
                    layout: updatedWorkflow.layout ? structuredClone(updatedWorkflow.layout) : null,
                    variables: updatedWorkflow.variables
                        ? structuredClone(updatedWorkflow.variables)
                        : {},
                    inputs: updatedWorkflow.inputs ? structuredClone(updatedWorkflow.inputs) : [],
                    integrationId: updatedWorkflow.integrationId ?? null,
                    useCaseTitle: updatedWorkflow.useCaseTitle ?? null,
                    useCaseDescription: updatedWorkflow.useCaseDescription ?? null,
                };
                versions.unshift(publishedDetail);
                updatedWorkflow = {
                    ...updatedWorkflow,
                    status: 'PUBLISHED',
                    publishedVersion: nextPubNum,
                    hasUnpublishedChanges: false,
                };

                appendAudit({
                    workflowDefinitionId: wfId,
                    workflowName: updatedWorkflow.name,
                    action: 'PUBLISHED',
                    actorUserId,
                    actorEmail,
                    version: nextDraftVersion,
                    publishedVersion: nextPubNum,
                    restoredFromVersion: targetVerNum,
                    summary: `Published v${nextPubNum} (restored from v${targetVerNum})`,
                    changes: [
                        {
                            field: 'publishedVersion',
                            changeType: 'UPDATED',
                            detail: `Published v${nextPubNum}`,
                        },
                    ],
                });
            } else {
                updatedWorkflow = {
                    ...updatedWorkflow,
                    hasUnpublishedChanges: true,
                };
            }

            versions.sort((a, b) => b.version - a.version);
            state.versionsByWorkflow.set(wfId, versions);
            state.workflows.set(wfId, updatedWorkflow);

            const payload: RestoreWorkflowVersionResponse = {
                workflow: maskWorkflowSecrets(updatedWorkflow),
                restoredFromVersion: targetVerNum,
                published: Boolean(body.publish),
                publishedVersion: publishedDetail ? maskVersionDetailSecrets(publishedDetail) : null,
                backupVersion: backupSummary,
            };
            await route.fulfill({ json: payload });
            return;
        }

        // GET /workflows/:id/versions/:version
        const versionDetailMatch = pathname.match(/^\/workflows\/([^/]+)\/versions\/(\d+)$/);
        if (method === 'GET' && versionDetailMatch) {
            const wfId = decodeURIComponent(versionDetailMatch[1]);
            const verNum = Number(versionDetailMatch[2]);
            const detail = (state.versionsByWorkflow.get(wfId) ?? []).find(
                (v) => v.version === verNum,
            );
            if (!detail) {
                await route.fulfill({ status: 404, json: { message: `Version v${verNum} not found` } });
                return;
            }
            await route.fulfill({ json: maskVersionDetailSecrets(detail) });
            return;
        }

        // GET /workflows/:id/versions
        const versionsListMatch = pathname.match(/^\/workflows\/([^/]+)\/versions$/);
        if (method === 'GET' && versionsListMatch) {
            const wfId = decodeURIComponent(versionsListMatch[1]);
            if (!state.workflows.has(wfId)) {
                await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                return;
            }
            const pageNum = Number(searchParams.get('page') ?? '0');
            const size = Number(searchParams.get('size') ?? '20');
            const includeBackups = searchParams.get('includeBackups') !== 'false';
            const all = [...(state.versionsByWorkflow.get(wfId) ?? [])]
                .sort((a, b) => b.version - a.version)
                .filter((v) => (includeBackups ? true : v.snapshotType === 'PUBLISHED'));
            await route.fulfill({ json: paginate(all.map(toVersionSummary), pageNum, size) });
            return;
        }

        // GET /workflows/:id/audits
        const wfAuditsMatch = pathname.match(/^\/workflows\/([^/]+)\/audits$/);
        if (method === 'GET' && wfAuditsMatch) {
            const wfId = decodeURIComponent(wfAuditsMatch[1]);
            const hasRetainedAudits = state.audits.some((a) => a.workflowDefinitionId === wfId);
            if (!state.workflows.has(wfId) && !hasRetainedAudits) {
                await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                return;
            }
            const pageNum = Number(searchParams.get('page') ?? '0');
            const size = Number(searchParams.get('size') ?? '20');
            const actionFilter = searchParams.get('action') as WorkflowAuditAction | null;
            const filtered = state.audits
                .filter((a) => a.workflowDefinitionId === wfId)
                .filter((a) => (!actionFilter ? true : a.action === actionFilter))
                .sort((a, b) => Date.parse(b.timestamp) - Date.parse(a.timestamp));
            await route.fulfill({ json: paginate(filtered, pageNum, size) });
            return;
        }

        // GET /audits
        if (method === 'GET' && pathname === '/audits') {
            const pageNum = Number(searchParams.get('page') ?? '0');
            const size = Number(searchParams.get('size') ?? '20');
            const wfFilter = searchParams.get('workflowDefinitionId')?.trim() ?? '';
            const actionFilter = (searchParams.get('action')?.trim() ?? '') as WorkflowAuditAction | '';
            const actorFilter = searchParams.get('actor')?.trim().toLowerCase() ?? '';
            const fromBound = parseBoundTimestamp(searchParams.get('from') ?? '', false);
            const toBound = parseBoundTimestamp(searchParams.get('to') ?? '', true);

            const filtered = state.audits
                .filter((a) => (!wfFilter ? true : a.workflowDefinitionId === wfFilter))
                .filter((a) => (!actionFilter ? true : a.action === actionFilter))
                .filter((a) => {
                    if (!actorFilter) return true;
                    const email = (a.actorEmail ?? '').toLowerCase();
                    const uid = (a.actorUserId ?? '').toLowerCase();
                    return email.includes(actorFilter) || uid.includes(actorFilter);
                })
                .filter((a) => {
                    const ts = Date.parse(a.timestamp);
                    if (fromBound !== null && ts < fromBound) return false;
                    if (toBound !== null && ts > toBound) return false;
                    return true;
                })
                .sort((a, b) => Date.parse(b.timestamp) - Date.parse(a.timestamp));

            await route.fulfill({ json: paginate(filtered, pageNum, size) });
            return;
        }

        // GET / PUT / DELETE /workflows/:id
        const wfItemMatch = pathname.match(/^\/workflows\/([^/]+)$/);
        if (wfItemMatch) {
            const wfId = decodeURIComponent(wfItemMatch[1]);
            const existing = state.workflows.get(wfId);
            if (method === 'GET') {
                if (!existing) {
                    await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                    return;
                }
                await route.fulfill({ json: maskWorkflowSecrets(existing) });
                return;
            }
            if (method === 'PUT') {
                if (!existing) {
                    await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                    return;
                }
                const body = route.request().postDataJSON() as Record<string, unknown>;
                const nextName =
                    typeof body.name === 'string' ? body.name : existing.name;
                if (!nextName.trim()) {
                    await route.fulfill({
                        status: 400,
                        json: { message: 'Workflow name is required' },
                    });
                    return;
                }
                const nextDraftVer = (existing.draftVersion ?? 1) + 1;
                const now = nextTimestamp();
                const mergedTrigger = mergeIncomingTrigger(
                    existing.trigger,
                    body.trigger as TriggerConfig | undefined,
                );
                // Ignore client-supplied status/publishedVersion/draftVersion/hasUnpublishedChanges
                // Honor explicit null clearing on integrationId / useCaseTitle / useCaseDescription
                const updated: WorkflowDefinition = {
                    ...existing,
                    name: nextName,
                    tasks: (body.tasks as WorkflowTask[] | undefined) ?? existing.tasks,
                    trigger: mergedTrigger,
                    inputs: (body.inputs as WorkflowDefinition['inputs']) ?? existing.inputs,
                    variables:
                        (body.variables as WorkflowDefinition['variables']) ?? existing.variables,
                    layout: (body.layout as WorkflowDefinition['layout']) ?? existing.layout,
                    integrationId:
                        'integrationId' in body
                            ? ((body.integrationId as string | null | undefined) ?? undefined)
                            : existing.integrationId,
                    useCaseTitle:
                        'useCaseTitle' in body
                            ? ((body.useCaseTitle as string | null | undefined) ?? undefined)
                            : existing.useCaseTitle,
                    useCaseDescription:
                        'useCaseDescription' in body
                            ? ((body.useCaseDescription as string | null | undefined) ?? undefined)
                            : existing.useCaseDescription,
                    id: existing.id,
                    draftVersion: nextDraftVer,
                    publishedVersion: existing.publishedVersion ?? null,
                    status: existing.status ?? 'DRAFT',
                    hasUnpublishedChanges: true,
                    updatedAt: now,
                };
                state.workflows.set(wfId, updated);
                appendAudit({
                    workflowDefinitionId: wfId,
                    workflowName: updated.name,
                    action: 'DRAFT_UPDATED',
                    actorUserId,
                    actorEmail,
                    version: nextDraftVer,
                    publishedVersion: updated.publishedVersion ?? null,
                    restoredFromVersion: null,
                    summary: `Updated draft v${nextDraftVer}`,
                    changes: computeDraftChanges(existing, updated),
                });
                await route.fulfill({ json: maskWorkflowSecrets(updated) });
                return;
            }
            if (method === 'DELETE') {
                if (!existing) {
                    await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                    return;
                }
                state.workflows.delete(wfId);
                appendAudit({
                    workflowDefinitionId: wfId,
                    workflowName: existing.name,
                    action: 'DELETED',
                    actorUserId,
                    actorEmail,
                    version: existing.draftVersion ?? 1,
                    publishedVersion: existing.publishedVersion ?? null,
                    restoredFromVersion: null,
                    summary: `Deleted workflow ${existing.name}`,
                    changes: [{ field: 'deleted', changeType: 'DELETED', detail: existing.name }],
                });
                await route.fulfill({ status: 204, body: '' });
                return;
            }
        }

        // GET / POST /workflows
        if (pathname === '/workflows') {
            if (method === 'GET') {
                await route.fulfill({
                    json: Array.from(state.workflows.values()).map(maskWorkflowSecrets),
                });
                return;
            }
            if (method === 'POST') {
                const body = route.request().postDataJSON() as WorkflowDefinition;
                if (!body.name?.trim() || !Array.isArray(body.tasks) || body.tasks.length === 0) {
                    await route.fulfill({
                        status: 400,
                        json: {
                            message: 'Workflow name and at least one task are required',
                        },
                    });
                    return;
                }
                state.nextWorkflowSeq += 1;
                const newId = `wf-sim-${state.nextWorkflowSeq}`;
                const now = nextTimestamp();
                // Ignore client-supplied id/status/draftVersion/publishedVersion/hasUnpublishedChanges
                const created: WorkflowDefinition = {
                    name: body.name,
                    tasks: body.tasks,
                    trigger: body.trigger ?? { type: 'MANUAL' },
                    inputs: body.inputs ?? [],
                    variables: body.variables ?? {},
                    layout: body.layout,
                    integrationId: body.integrationId ?? undefined,
                    useCaseTitle: body.useCaseTitle ?? undefined,
                    useCaseDescription: body.useCaseDescription ?? undefined,
                    id: newId,
                    draftVersion: 1,
                    publishedVersion: null,
                    status: 'DRAFT',
                    hasUnpublishedChanges: true,
                    createdAt: now,
                    updatedAt: now,
                };
                state.workflows.set(newId, created);
                appendAudit({
                    workflowDefinitionId: newId,
                    workflowName: created.name,
                    action: 'CREATED',
                    actorUserId,
                    actorEmail,
                    version: 1,
                    publishedVersion: null,
                    restoredFromVersion: null,
                    summary: `Created workflow ${created.name}`,
                    changes: [{ field: 'name', changeType: 'CREATED', detail: created.name }],
                });
                await route.fulfill({ status: 201, json: maskWorkflowSecrets(created) });
                return;
            }
        }

        // GET /executions/:id/stream
        const execStreamMatch = pathname.match(/^\/executions\/([^/]+)\/stream$/);
        if (method === 'GET' && execStreamMatch) {
            await route.fulfill({
                status: 200,
                contentType: 'text/event-stream',
                body: '',
            });
            return;
        }

        // GET /executions/:id/tasks
        const execTasksMatch = pathname.match(/^\/executions\/([^/]+)\/tasks$/);
        if (method === 'GET' && execTasksMatch) {
            const execId = decodeURIComponent(execTasksMatch[1]);
            await route.fulfill({ json: state.taskExecutionsByExecution.get(execId) ?? [] });
            return;
        }

        // GET /executions/:id
        const execItemMatch = pathname.match(/^\/executions\/([^/]+)$/);
        if (method === 'GET' && execItemMatch) {
            const execId = decodeURIComponent(execItemMatch[1]);
            const exec = state.executions.get(execId);
            if (!exec) {
                await route.fulfill({ status: 404, json: { message: 'Execution not found' } });
                return;
            }
            await route.fulfill({ json: exec });
            return;
        }

        // POST /executions/:definitionId -> manual Studio run always executes Draft (workflowVersion: null)
        if (method === 'POST' && execItemMatch) {
            const wfId = decodeURIComponent(execItemMatch[1]);
            const wf = state.workflows.get(wfId);
            if (!wf) {
                await route.fulfill({ status: 404, json: { message: 'Workflow not found' } });
                return;
            }
            state.nextExecutionSeq += 1;
            const execId = `exec-sim-${state.nextExecutionSeq}`;
            const createdExec = buildExecution({
                id: execId,
                workflowId: wfId,
                workflowDefinitionId: wfId,
                workflowVersion: null,
                triggeredBy: 'MANUAL',
                status: 'COMPLETED',
                startTime: nextTimestamp(),
                endTime: nextTimestamp(),
            });
            state.executions.set(execId, createdExec);
            await route.fulfill({ status: 202, json: createdExec });
            return;
        }

        // GET /executions
        if (method === 'GET' && pathname === '/executions') {
            const pageNum = Number(searchParams.get('page') ?? '0');
            const size = Number(searchParams.get('size') ?? '20');
            const all = Array.from(state.executions.values()).sort(
                (a, b) => Date.parse(b.startTime) - Date.parse(a.startTime),
            );
            await route.fulfill({ json: paginate(all, pageNum, size) });
            return;
        }

        // GET /settings/mcp/logs
        if (method === 'GET' && pathname === '/settings/mcp/logs') {
            const pageNum = Number(searchParams.get('page') ?? '0');
            const size = Number(searchParams.get('size') ?? '20');
            await route.fulfill({ json: paginate([], pageNum, size) });
            return;
        }

        // Integrations & Connectors
        if (pathname === '/integrations' && method === 'GET') {
            await route.fulfill({ json: state.integrations });
            return;
        }
        const integrationDeleteMatch = pathname.match(/^\/integrations\/([^/]+)$/);
        if (method === 'DELETE' && integrationDeleteMatch) {
            const intId = decodeURIComponent(integrationDeleteMatch[1]);
            state.integrations = state.integrations.filter((i) => i.id !== intId);
            for (const [wfId, wf] of state.workflows.entries()) {
                if (wf.integrationId === intId) {
                    state.workflows.set(wfId, {
                        ...wf,
                        integrationId: undefined,
                        useCaseTitle: undefined,
                        useCaseDescription: undefined,
                    });
                    appendAudit({
                        workflowDefinitionId: wfId,
                        workflowName: wf.name,
                        action: 'INTEGRATION_REMOVED',
                        actorUserId,
                        actorEmail,
                        version: wf.draftVersion ?? 1,
                        publishedVersion: wf.publishedVersion ?? null,
                        restoredFromVersion: null,
                        summary: `Integration ${intId} deleted`,
                        changes: [{ field: 'integrationId', changeType: 'REMOVED', detail: intId }],
                    });
                }
            }
            await route.fulfill({ status: 204, body: '' });
            return;
        }
        const assignUseCaseMatch = pathname.match(/^\/integrations\/([^/]+)\/use-cases$/);
        if (method === 'POST' && assignUseCaseMatch) {
            const body = (route.request().postDataJSON() ?? {}) as {
                workflowId?: string;
                useCaseTitle?: string;
                useCaseDescription?: string;
            };
            const wf = body.workflowId ? state.workflows.get(body.workflowId) : undefined;
            if (wf && wf.id) {
                const updated = {
                    ...wf,
                    integrationId: decodeURIComponent(assignUseCaseMatch[1]),
                    useCaseTitle: body.useCaseTitle,
                    useCaseDescription: body.useCaseDescription,
                };
                state.workflows.set(wf.id, updated);
                appendAudit({
                    workflowDefinitionId: wf.id,
                    workflowName: wf.name,
                    action: 'INTEGRATION_ASSIGNED',
                    actorUserId,
                    actorEmail,
                    version: wf.draftVersion ?? 1,
                    publishedVersion: wf.publishedVersion ?? null,
                    restoredFromVersion: null,
                    summary: `Assigned integration ${body.useCaseTitle ?? ''}`.trim(),
                    changes: [
                        {
                            field: 'integrationId',
                            changeType: 'ASSIGNED',
                            detail: updated.integrationId,
                        },
                    ],
                });
            }
            await route.fulfill({ json: { ok: true } });
            return;
        }
        const removeUseCaseMatch = pathname.match(/^\/integrations\/([^/]+)\/use-cases\/([^/]+)$/);
        if (method === 'DELETE' && removeUseCaseMatch) {
            const wfId = decodeURIComponent(removeUseCaseMatch[2]);
            const wf = state.workflows.get(wfId);
            if (wf) {
                const updated = {
                    ...wf,
                    integrationId: undefined,
                    useCaseTitle: undefined,
                    useCaseDescription: undefined,
                };
                state.workflows.set(wfId, updated);
                appendAudit({
                    workflowDefinitionId: wfId,
                    workflowName: wf.name,
                    action: 'INTEGRATION_REMOVED',
                    actorUserId,
                    actorEmail,
                    version: wf.draftVersion ?? 1,
                    publishedVersion: wf.publishedVersion ?? null,
                    restoredFromVersion: null,
                    summary: 'Removed integration assignment',
                    changes: [{ field: 'integrationId', changeType: 'REMOVED', detail: null }],
                });
            }
            await route.fulfill({ status: 204, body: '' });
            return;
        }
        if (pathname.startsWith('/connectors')) {
            await route.fulfill({ json: [] });
            return;
        }

        // Fall back to previously registered handlers (setupAuthenticatedSession)
        await route.fallback();
    });

    return state;
}
