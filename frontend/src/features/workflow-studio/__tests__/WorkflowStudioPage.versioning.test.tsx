// Should read the rules before creating/updating the test files
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import WorkflowStudioPage from '@/features/workflow-studio/WorkflowStudioPage';
import { workflowApi } from '@/api/workflowApi';
import { workflowAuditApi } from '@/api/workflowAuditApi';
import { useWorkflowStore } from '@/features/workflow-studio/store/workflowStore';
import type {
    PublishWorkflowResponse,
    RestoreWorkflowVersionResponse,
    WorkflowDefinition,
    WorkflowVersionDetail,
} from '@/types/api';

vi.mock('@/api/workflowApi', () => ({
    workflowApi: {
        getById: vi.fn(),
        create: vi.fn(),
        update: vi.fn(),
        publish: vi.fn(),
        unpublish: vi.fn(),
        listVersions: vi.fn(),
        getVersion: vi.fn(),
        restoreVersion: vi.fn(),
    },
}));

vi.mock('@/api/workflowAuditApi', () => ({
    workflowAuditApi: {
        getWorkflowAudits: vi.fn(),
    },
}));

vi.mock('@/api/executionApi', () => ({
    executionApi: {
        trigger: vi.fn(),
    },
}));

vi.mock('@/api/orgWebhookSettingsApi', () => ({
    orgWebhookSettingsApi: {
        get: vi.fn().mockResolvedValue({ allowOpenWebhooks: true }),
    },
}));

vi.mock('@/api/webhookTriggerApi', () => ({
    webhookTriggerApi: {
        getWebhookState: vi.fn().mockResolvedValue({ webhookUrl: null }),
        getLogs: vi.fn().mockResolvedValue({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 10 }),
    },
}));

vi.mock('@/auth/authStore', () => ({
    isSignedIn: () => false,
    useAuthStore: (selector: (state: { me: null }) => unknown) => selector({ me: null }),
}));

vi.mock('@/features/workflow-studio/WorkflowCanvas', () => ({
    WorkflowCanvas: ({ onStartNodeClick }: { onStartNodeClick?: () => void }) => (
        <button type="button" data-testid="mock-start-node-trigger" onClick={onStartNodeClick}>
            Configure trigger
        </button>
    ),
}));

vi.mock('@/features/workflow-studio/StudioTaskCatalog', () => ({
    StudioTaskCatalog: () => null,
}));

vi.mock('@/features/workflow-studio/TaskConfigDialog', () => ({
    TaskConfigDialog: () => null,
}));

vi.mock('@/features/workflow-studio/AssignIntegrationDialog', () => ({
    AssignIntegrationDialog: () => null,
}));

vi.mock('@/features/executions/ExecutionView', () => ({
    ExecutionView: () => null,
}));

function makeWorkflow(overrides: Partial<WorkflowDefinition> = {}): WorkflowDefinition {
    return {
        id: 'wf-1',
        name: 'Order Flow',
        status: 'DRAFT',
        draftVersion: 1,
        publishedVersion: null,
        hasUnpublishedChanges: true,
        tasks: [
            {
                taskId: 'wait_1',
                type: 'WAIT',
                parameters: { duration: 1500 },
            },
        ],
        trigger: { type: 'MANUAL' },
        variables: {},
        ...overrides,
    };
}

function makeVersionDetail(version: number, overrides: Partial<WorkflowVersionDetail> = {}): WorkflowVersionDetail {
    return {
        id: `ver-${version}`,
        workflowDefinitionId: 'wf-1',
        version,
        snapshotType: 'PUBLISHED',
        name: `Order Flow v${version}`,
        taskCount: 1,
        triggerType: 'MANUAL',
        publishedAt: '2026-12-24T10:00:00Z',
        publishedByEmail: 'admin@example.com',
        tasks: [{ taskId: 'wait_1', type: 'WAIT', parameters: { duration: 1500 } }],
        trigger: { type: 'MANUAL' },
        ...overrides,
    };
}

function renderStudio(initialEntry: string | { pathname: string; state?: unknown }) {
    const router = createMemoryRouter(
        [
            { path: '/workflows/:id', element: <WorkflowStudioPage /> },
            { path: '/workflows', element: <div>Workflows List</div> },
        ],
        { initialEntries: [initialEntry] },
    );

    return render(
        <TooltipProvider>
            <RouterProvider router={router} />
        </TooltipProvider>,
    );
}

describe('WorkflowStudioPage versioning concurrency & dirty-state races', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        useWorkflowStore.getState().resetCanvas([], []);
        useWorkflowStore.temporal.getState().clear();
        vi.mocked(workflowApi.listVersions).mockResolvedValue({
            content: [],
            totalElements: 0,
            totalPages: 0,
            number: 0,
            size: 10,
        });
        vi.mocked(workflowAuditApi.getWorkflowAudits).mockResolvedValue({
            content: [],
            totalElements: 0,
            totalPages: 0,
            number: 0,
            size: 10,
        });
    });

    afterEach(cleanup);

    it('[Negative] blocks concurrent Save & generate while Publish is in-flight on /workflows/new without duplicate create or wedged button', async () => {
        const user = userEvent.setup();
        let resolveCreate!: (value: WorkflowDefinition) => void;
        vi.mocked(workflowApi.create).mockImplementation(
            () =>
                new Promise<WorkflowDefinition>((resolve) => {
                    resolveCreate = resolve;
                }),
        );
        const created = makeWorkflow({ id: 'wf-new-1', name: 'New Workflow' });
        const published: PublishWorkflowResponse = {
            workflow: makeWorkflow({
                id: 'wf-new-1',
                name: 'New Workflow',
                status: 'PUBLISHED',
                publishedVersion: 1,
                hasUnpublishedChanges: false,
            }),
            version: makeVersionDetail(1, { workflowDefinitionId: 'wf-new-1', name: 'New Workflow' }),
        };
        vi.mocked(workflowApi.publish).mockResolvedValue(published);

        renderStudio({
            pathname: '/workflows/new',
            state: {
                templateDefinition: makeWorkflow({ id: undefined, name: 'New Workflow' }),
            },
        });

        await screen.findByTestId('mock-start-node-trigger');
        await user.click(screen.getByTestId('mock-start-node-trigger'));
        await user.click(screen.getByRole('button', { name: 'Webhook' }));
        expect(screen.getByRole('button', { name: 'Save & generate' })).toBeInTheDocument();

        // Start Publish while TriggerConfigDialog remains open
        fireEvent.click(screen.getByTestId('publish-workflow-btn'));
        fireEvent.click(await screen.findByTestId('publish-confirm-btn'));

        await waitFor(() => {
            expect(workflowApi.create).toHaveBeenCalledTimes(1);
        });
        expect(screen.getByTestId('publish-workflow-btn')).toHaveTextContent('Publishing...');

        // Attempt concurrent save via TriggerConfigDialog's Save & generate
        fireEvent.click(screen.getByText('Save & generate'));
        expect(workflowApi.create).toHaveBeenCalledTimes(1);

        resolveCreate(created);

        await waitFor(() => {
            expect(screen.getByTestId('workflow-status-badge')).toHaveTextContent('Published v1');
        });
        expect(screen.getByTestId('publish-workflow-btn')).not.toHaveTextContent('Publishing...');
        expect(screen.getByTestId('publish-workflow-btn')).toBeDisabled();
    });

    it('[Edge] preserves immediate user edit after save resolves without setTimeout(0) clobbering isDirty', async () => {
        const user = userEvent.setup();
        const initial = makeWorkflow({ name: 'Initial Name' });
        vi.mocked(workflowApi.getById).mockResolvedValue(initial);
        vi.mocked(workflowApi.update).mockImplementation(async (_id, def) => ({
            ...initial,
            ...def,
            draftVersion: 2,
        }));

        renderStudio('/workflows/wf-1');

        const nameInput = await screen.findByTestId('workflow-name-input');
        await user.clear(nameInput);
        await user.type(nameInput, 'Saved Edit');
        await user.click(screen.getByTestId('save-workflow-btn'));

        await waitFor(() => {
            expect(screen.getByTestId('studio-status-message')).toHaveTextContent('Workflow saved');
        });

        // Immediately edit synchronously before macrotask queue flushes
        fireEvent.change(screen.getByTestId('workflow-name-input'), {
            target: { value: 'Fast Post-Save Edit' },
        });

        await new Promise((resolve) => setTimeout(resolve, 20));

        expect(screen.getByTestId('workflow-name-input')).toHaveValue('Fast Post-Save Edit');
        expect(screen.getByTestId('unsaved-badge')).toBeVisible();
        expect(screen.getByTestId('save-workflow-btn')).toBeEnabled();
    });

    it('[Negative] locks header lifecycle buttons and RestoreVersionDialog Escape dismissal while restore is pending', async () => {
        const user = userEvent.setup();
        const v1 = makeVersionDetail(1, { name: 'Order Flow v1' });
        const current = makeWorkflow({
            status: 'PUBLISHED',
            publishedVersion: 2,
            draftVersion: 2,
            hasUnpublishedChanges: false,
        });
        vi.mocked(workflowApi.getById).mockResolvedValue(current);
        vi.mocked(workflowApi.listVersions).mockResolvedValue({
            content: [
                {
                    id: v1.id,
                    workflowDefinitionId: 'wf-1',
                    version: 1,
                    snapshotType: 'PUBLISHED',
                    name: 'Order Flow v1',
                    taskCount: 1,
                    triggerType: 'MANUAL',
                    publishedAt: v1.publishedAt,
                },
            ],
            totalElements: 1,
            totalPages: 1,
            number: 0,
            size: 10,
        });
        vi.mocked(workflowApi.getVersion).mockResolvedValue(v1);

        let resolveRestore!: (value: RestoreWorkflowVersionResponse) => void;
        vi.mocked(workflowApi.restoreVersion).mockImplementation(
            () =>
                new Promise<RestoreWorkflowVersionResponse>((resolve) => {
                    resolveRestore = resolve;
                }),
        );

        renderStudio('/workflows/wf-1');

        await user.click(await screen.findByTestId('version-history-btn'));
        await user.click(await screen.findByTestId('restore-version-btn-1'));
        await user.click(screen.getByTestId('restore-confirm-btn'));

        await waitFor(() => {
            expect(workflowApi.restoreVersion).toHaveBeenCalledTimes(1);
        });
        expect(screen.getByTestId('run-workflow-btn')).toBeDisabled();
        expect(screen.getByTestId('version-history-btn')).toBeDisabled();

        await user.keyboard('{Escape}');
        expect(screen.getByTestId('restore-version-dialog')).toBeVisible();

        resolveRestore({
            workflow: makeWorkflow({
                name: 'Order Flow v1',
                status: 'PUBLISHED',
                publishedVersion: 2,
                draftVersion: 3,
                hasUnpublishedChanges: true,
            }),
            restoredFromVersion: 1,
            published: false,
        });

        await waitFor(() => {
            expect(screen.queryByTestId('restore-version-dialog')).not.toBeInTheDocument();
        });
        expect(screen.getByTestId('workflow-name-input')).toHaveValue('Order Flow v1');
        expect(screen.getByTestId('run-workflow-btn')).toBeEnabled();
    });

    it('[Edge] prevents an older applyDefinition setTimeout(0) from clobbering a newer applyDefinition dirty state', async () => {
        const user = userEvent.setup();
        const initial = makeWorkflow({ name: 'Existing Flow' });
        vi.mocked(workflowApi.getById).mockResolvedValue(initial);
        let resolveUpdate!: (value: WorkflowDefinition) => void;
        vi.mocked(workflowApi.update).mockImplementation(
            () =>
                new Promise<WorkflowDefinition>((resolve) => {
                    resolveUpdate = resolve;
                }),
        );

        const router = createMemoryRouter(
            [
                { path: '/workflows/:id', element: <WorkflowStudioPage /> },
                { path: '/workflows', element: <div>Workflows List</div> },
            ],
            { initialEntries: ['/workflows/wf-1'] },
        );

        render(
            <TooltipProvider>
                <RouterProvider router={router} />
            </TooltipProvider>,
        );

        const nameInput = await screen.findByTestId('workflow-name-input');
        await user.clear(nameInput);
        await user.type(nameInput, 'Updated Flow');
        await user.click(screen.getByTestId('save-workflow-btn'));
        await waitFor(() => {
            expect(workflowApi.update).toHaveBeenCalledTimes(1);
        });

        // Resolve save (applyDefinition #1 with markDirty: false) so React commits isDirty=false,
        // then immediately navigate to /workflows/new (applyDefinition #2 with markDirty: true)
        await act(async () => {
            resolveUpdate({ ...initial, name: 'Updated Flow', draftVersion: 2 });
        });
        await act(async () => {
            await router.navigate('/workflows/new');
        });

        await waitFor(() => {
            expect(screen.getByTestId('workflow-name-input')).toHaveValue('Untitled Workflow');
        });
        await new Promise((resolve) => setTimeout(resolve, 20));

        expect(screen.getByTestId('unsaved-badge')).toBeVisible();
        expect(screen.getByTestId('save-workflow-btn')).toBeEnabled();
    });

    it('[Edge] preserves in-flight workflow-name-input edits and unsaved-badge when workflowApi.update resolves', async () => {
        const user = userEvent.setup();
        const initial = makeWorkflow({
            name: 'Original V1',
            status: 'PUBLISHED',
            publishedVersion: 1,
            draftVersion: 1,
            hasUnpublishedChanges: false,
        });
        vi.mocked(workflowApi.getById).mockResolvedValue(initial);

        let resolveUpdate!: (value: WorkflowDefinition) => void;
        vi.mocked(workflowApi.update).mockImplementation(
            () =>
                new Promise<WorkflowDefinition>((resolve) => {
                    resolveUpdate = resolve;
                }),
        );

        renderStudio('/workflows/wf-1');

        const nameInput = await screen.findByTestId('workflow-name-input');
        await user.clear(nameInput);
        await user.type(nameInput, 'Saved V1');
        await user.click(screen.getByTestId('save-workflow-btn'));

        await waitFor(() => {
            expect(workflowApi.update).toHaveBeenCalledTimes(1);
        });
        expect(screen.getByTestId('save-workflow-btn')).toHaveTextContent('Saving...');

        // User edits workflow name while save request is still in-flight
        await user.clear(nameInput);
        await user.type(nameInput, 'In-Flight User Edit');

        await act(async () => {
            resolveUpdate({
                ...initial,
                name: 'Saved V1',
                draftVersion: 2,
                hasUnpublishedChanges: true,
            });
        });

        await waitFor(() => {
            expect(screen.getByTestId('studio-status-message')).toHaveTextContent('Workflow saved');
        });
        expect(screen.getByTestId('workflow-name-input')).toHaveValue('In-Flight User Edit');
        expect(screen.getByTestId('unsaved-badge')).toBeVisible();
        expect(screen.getByTestId('save-workflow-btn')).toBeEnabled();
        expect(screen.getByTestId('unpublished-changes-indicator')).toBeVisible();
    });
});
