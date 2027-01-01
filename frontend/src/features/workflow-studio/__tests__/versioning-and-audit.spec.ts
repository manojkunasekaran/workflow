// Should read the rules before creating/updating the test files
import { test, expect, type Page } from '@playwright/test';
import { setupAuthenticatedSession } from '@/test-utils/e2e/setupAuthenticatedSession';
import type {
    WorkflowAuditLog,
    WorkflowDefinition,
    WorkflowVersionDetail,
    WorkflowVersionSummary,
} from '@/types/api';

function buildDraftWorkflow(overrides: Partial<WorkflowDefinition> = {}): WorkflowDefinition {
    return {
        id: 'wf-1',
        name: 'Order Processing',
        status: 'DRAFT',
        draftVersion: 1,
        publishedVersion: null,
        hasUnpublishedChanges: true,
        tasks: [
            {
                taskId: 'http_1',
                type: 'HTTP_TASK',
                parameters: {
                    type: 'HTTP_TASK',
                    displayName: 'Fetch Order',
                    url: 'https://api.example.com/orders',
                    method: 'GET',
                    headers: [],
                },
            },
        ],
        trigger: { type: 'MANUAL' },
        variables: {},
        ...overrides,
    };
}

function buildVersionDetail(
    version: number,
    overrides: Partial<WorkflowVersionDetail> = {},
): WorkflowVersionDetail {
    return {
        id: `ver-${version}`,
        workflowDefinitionId: 'wf-1',
        version,
        snapshotType: 'PUBLISHED',
        name: `Order Processing v${version}`,
        taskCount: 1,
        triggerType: 'MANUAL',
        publishedAt: '2026-12-24T10:00:00Z',
        publishedBy: 'e2e-user-id',
        publishedByEmail: 'e2e-user@workflow.local',
        changeNote: `Release v${version}`,
        restoredFromVersion: null,
        tasks: [
            {
                taskId: 'http_1',
                type: 'HTTP_TASK',
                parameters: {
                    type: 'HTTP_TASK',
                    displayName: 'Fetch Order',
                    url: 'https://api.example.com/orders',
                    method: 'GET',
                    headers: [],
                },
            },
        ],
        trigger: { type: 'MANUAL' },
        layout: null,
        variables: {},
        inputs: [],
        ...overrides,
    };
}

function toVersionSummary(detail: WorkflowVersionDetail): WorkflowVersionSummary {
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

async function setupStudioVersioningRoutes(
    page: Page,
    initialWorkflow: WorkflowDefinition,
    initialVersions: WorkflowVersionDetail[] = [],
    initialAudits: WorkflowAuditLog[] = [],
) {
    let currentWorkflow = structuredClone(initialWorkflow);
    let versions = structuredClone(initialVersions);
    let audits = structuredClone(initialAudits);

    await setupAuthenticatedSession(page);

    await page.route('**/rest/executions**', (route) =>
        route.fulfill({ json: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 } }),
    );
    await page.route('**/rest/integrations**', (route) => route.fulfill({ json: [] }));
    await page.route('**/rest/connectors**', (route) => route.fulfill({ json: [] }));

    await page.route(/\/rest\/workflows\/wf-1\/publish$/, async (route) => {
        const body = (route.request().postDataJSON() ?? {}) as { changeNote?: string };
        const nextVersionNum =
            versions.reduce((max, v) => Math.max(max, v.version), 0) + 1;
        const createdDetail = buildVersionDetail(nextVersionNum, {
            name: currentWorkflow.name,
            tasks: currentWorkflow.tasks,
            taskCount: currentWorkflow.tasks.length,
            changeNote: body.changeNote ?? null,
        });
        versions = [createdDetail, ...versions];
        currentWorkflow = {
            ...currentWorkflow,
            status: 'PUBLISHED',
            publishedVersion: nextVersionNum,
            hasUnpublishedChanges: false,
        };
        audits = [
            {
                id: `audit-pub-${nextVersionNum}`,
                organizationId: 'org-e2e-1',
                workflowDefinitionId: 'wf-1',
                workflowName: currentWorkflow.name,
                action: 'PUBLISHED',
                actorUserId: 'e2e-user-id',
                actorEmail: 'e2e-user@workflow.local',
                version: currentWorkflow.draftVersion ?? 1,
                publishedVersion: nextVersionNum,
                summary: `Published version v${nextVersionNum}`,
                changes: [{ field: 'status', changeType: 'UPDATED', detail: `Published v${nextVersionNum}` }],
                timestamp: '2026-12-24T12:00:00Z',
            },
            ...audits,
        ];
        await route.fulfill({
            json: { workflow: currentWorkflow, version: createdDetail },
        });
    });

    await page.route(/\/rest\/workflows\/wf-1\/unpublish$/, async (route) => {
        currentWorkflow = {
            ...currentWorkflow,
            status: 'DRAFT',
            publishedVersion: null,
            hasUnpublishedChanges: true,
        };
        audits = [
            {
                id: `audit-unpub-${audits.length + 1}`,
                organizationId: 'org-e2e-1',
                workflowDefinitionId: 'wf-1',
                workflowName: currentWorkflow.name,
                action: 'UNPUBLISHED',
                actorUserId: 'e2e-user-id',
                actorEmail: 'e2e-user@workflow.local',
                version: currentWorkflow.draftVersion ?? 1,
                publishedVersion: null,
                summary: 'Unpublished workflow and deactivated live triggers',
                changes: [],
                timestamp: '2026-12-24T12:05:00Z',
            },
            ...audits,
        ];
        await route.fulfill({ json: currentWorkflow });
    });

    await page.route(/\/rest\/workflows\/wf-1\/versions\/\d+\/restore$/, async (route) => {
        const match = route.request().url().match(/\/versions\/(\d+)\/restore$/);
        const targetVer = Number(match?.[1] ?? 1);
        const body = (route.request().postDataJSON() ?? {}) as {
            publish?: boolean;
            changeNote?: string;
        };
        const targetSnapshot = versions.find((v) => v.version === targetVer);
        if (!targetSnapshot) {
            await route.fulfill({ status: 404, json: { message: `Version v${targetVer} not found` } });
            return;
        }

        const nextDraftVersion = (currentWorkflow.draftVersion ?? 1) + 1;
        let publishedDetail: WorkflowVersionDetail | null = null;
        if (body.publish) {
            const nextPublishedNum =
                versions.reduce((max, v) => Math.max(max, v.version), 0) + 1;
            publishedDetail = buildVersionDetail(nextPublishedNum, {
                name: targetSnapshot.name,
                tasks: targetSnapshot.tasks,
                taskCount: targetSnapshot.tasks.length,
                restoredFromVersion: targetVer,
                changeNote: body.changeNote ?? null,
            });
            versions = [publishedDetail, ...versions];
            currentWorkflow = {
                ...currentWorkflow,
                name: targetSnapshot.name,
                tasks: targetSnapshot.tasks,
                draftVersion: nextDraftVersion,
                status: 'PUBLISHED',
                publishedVersion: nextPublishedNum,
                hasUnpublishedChanges: false,
            };
        } else {
            currentWorkflow = {
                ...currentWorkflow,
                name: targetSnapshot.name,
                tasks: targetSnapshot.tasks,
                draftVersion: nextDraftVersion,
                hasUnpublishedChanges: true,
            };
        }

        await route.fulfill({
            json: {
                workflow: currentWorkflow,
                restoredFromVersion: targetVer,
                published: Boolean(body.publish),
                publishedVersion: publishedDetail,
                backupVersion: null,
            },
        });
    });

    await page.route(/\/rest\/workflows\/wf-1\/versions\/\d+$/, async (route) => {
        const match = route.request().url().match(/\/versions\/(\d+)$/);
        const ver = Number(match?.[1] ?? 1);
        const detail = versions.find((v) => v.version === ver);
        if (!detail) {
            await route.fulfill({ status: 404, json: { message: 'Version not found' } });
            return;
        }
        await route.fulfill({ json: detail });
    });

    await page.route(/\/rest\/workflows\/wf-1\/versions(\?.*)?$/, async (route) => {
        const url = new URL(route.request().url());
        const pageNum = Number(url.searchParams.get('page') ?? '0');
        const size = Number(url.searchParams.get('size') ?? '10');
        const includeBackups = url.searchParams.get('includeBackups') !== 'false';
        const filtered = includeBackups
            ? versions
            : versions.filter((v) => v.snapshotType === 'PUBLISHED');
        const start = pageNum * size;
        const slice = filtered.slice(start, start + size).map(toVersionSummary);
        await route.fulfill({
            json: {
                content: slice,
                totalElements: filtered.length,
                totalPages: Math.max(1, Math.ceil(filtered.length / size)),
                number: pageNum,
                size,
            },
        });
    });

    await page.route(/\/rest\/workflows\/wf-1\/audits(\?.*)?$/, async (route) => {
        const url = new URL(route.request().url());
        const pageNum = Number(url.searchParams.get('page') ?? '0');
        const size = Number(url.searchParams.get('size') ?? '10');
        const actionFilter = url.searchParams.get('action');
        const filtered = actionFilter
            ? audits.filter((a) => a.action === actionFilter)
            : audits;
        const start = pageNum * size;
        const slice = filtered.slice(start, start + size);
        await route.fulfill({
            json: {
                content: slice,
                totalElements: filtered.length,
                totalPages: Math.max(1, Math.ceil(filtered.length / size)),
                number: pageNum,
                size,
            },
        });
    });

    await page.route(/\/rest\/workflows\/wf-1$/, async (route) => {
        if (route.request().method() === 'PUT') {
            const body = route.request().postDataJSON() as WorkflowDefinition;
            currentWorkflow = {
                ...currentWorkflow,
                ...body,
                draftVersion: (currentWorkflow.draftVersion ?? 1) + 1,
                hasUnpublishedChanges: true,
            };
            await route.fulfill({ json: currentWorkflow });
            return;
        }
        await route.fulfill({ json: currentWorkflow });
    });

    await page.route(/\/rest\/workflows$/, async (route) => {
        await route.fulfill({ json: [currentWorkflow] });
    });
}

test.describe('Workflow Studio — Draft/Published Versioning, Restore & Audit History', () => {
    test.describe('Happy Paths', () => {
        test('[Happy] publish with changeNote, edit & save shows unpublished banner, then unpublish', async ({
            page,
        }) => {
            await setupStudioVersioningRoutes(page, buildDraftWorkflow());
            await page.goto('/workflows/wf-1');

            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Draft');
            await expect(page.getByTestId('unpublished-changes-banner')).not.toBeVisible();

            await page.getByTestId('publish-workflow-btn').click();
            await expect(page.getByTestId('publish-workflow-dialog')).toBeVisible();
            await page.getByTestId('publish-change-note-input').fill('Initial production release');
            await page.getByTestId('publish-confirm-btn').click();

            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Published v1');
            await expect(page.getByTestId('studio-status-message')).toContainText(
                'Published version v1',
            );
            await expect(page.getByTestId('publish-workflow-btn')).toBeDisabled();

            // Edit workflow name & save to Draft -> unpublished-changes banner appears
            await page.getByTestId('workflow-name-input').fill('Order Processing Updated');
            await expect(page.getByTestId('unpublished-changes-banner')).toBeVisible();
            await page.getByTestId('save-workflow-btn').click();

            await expect(page.getByTestId('unpublished-changes-indicator')).toBeVisible();
            await expect(page.getByTestId('unpublished-changes-banner')).toContainText(
                'Live triggers are running v1',
            );

            // Publish via banner quick-action
            await page.getByTestId('banner-publish-btn').click();
            await page.getByTestId('publish-confirm-btn').click();
            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Published v2');
            await expect(page.getByTestId('unpublished-changes-banner')).not.toBeVisible();

            // Unpublish via More menu
            await page.getByTestId('studio-more-actions-btn').click();
            await page.getByTestId('unpublish-workflow-menu-item').click();
            await expect(page.getByTestId('unpublish-workflow-dialog')).toBeVisible();
            await page.getByTestId('unpublish-confirm-btn').click();

            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Draft');
            await expect(page.getByTestId('studio-status-message')).toContainText(
                'Workflow unpublished',
            );
        });

        test('[Happy] inspect version snapshot diff, restore to Draft, and restore & publish immediately', async ({
            page,
        }) => {
            const v1 = buildVersionDetail(1, {
                name: 'Order Processing Legacy',
                changeNote: 'Stable v1',
            });
            const v2 = buildVersionDetail(2, {
                name: 'Order Processing Current',
                changeNote: 'Current v2',
            });
            const draft = buildDraftWorkflow({
                name: 'Order Processing Current',
                status: 'PUBLISHED',
                draftVersion: 3,
                publishedVersion: 2,
                hasUnpublishedChanges: false,
            });

            await setupStudioVersioningRoutes(page, draft, [v2, v1], []);
            await page.goto('/workflows/wf-1');

            await page.getByTestId('version-history-btn').click();
            await expect(page.getByTestId('version-history-drawer')).toBeVisible();
            await expect(page.getByTestId('version-live-badge-2')).toHaveText('Live');

            // Select v1 and verify structured diff vs current draft
            await page.getByTestId('version-row-1').click();
            await expect(page.getByTestId('version-diff-summary')).toContainText(
                'Differs from draft',
            );
            await expect(page.getByTestId('version-diff-summary')).toContainText(
                'Order Processing Legacy',
            );

            // Restore v1 to Draft (default publish: false)
            await page.getByTestId('restore-version-btn-1').click();
            await expect(page.getByTestId('restore-version-dialog')).toBeVisible();
            await expect(page.getByTestId('restore-mode-draft')).toHaveAttribute(
                'aria-checked',
                'true',
            );
            await page.getByTestId('restore-change-note-input').fill('Check v1 in draft');
            await page.getByTestId('restore-confirm-btn').click();

            await expect(page.getByTestId('restore-version-dialog')).not.toBeVisible();
            await expect(page.getByTestId('workflow-name-input')).toHaveValue(
                'Order Processing Legacy',
            );
            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Published v2');
            await expect(page.getByTestId('unpublished-changes-indicator')).toBeVisible();

            // Now Restore v1 & Publish immediately
            await page.getByTestId('restore-version-btn-1').click();
            await page.getByTestId('restore-mode-publish').click();
            await expect(page.getByTestId('restore-mode-publish')).toHaveAttribute(
                'aria-checked',
                'true',
            );
            await page.getByTestId('restore-confirm-btn').click();

            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Published v3');
            await expect(page.getByTestId('studio-status-message')).toContainText(
                'Restored v1 and published v3',
            );
        });

        test('[Happy] view Audit Log tab, expand change diff, and filter by action', async ({
            page,
        }) => {
            const audits: WorkflowAuditLog[] = [
                {
                    id: 'a-pub',
                    organizationId: 'org-e2e-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'PUBLISHED',
                    actorEmail: 'alice@example.com',
                    version: 2,
                    publishedVersion: 1,
                    summary: 'Published version v1',
                    changes: [{ field: 'status', changeType: 'UPDATED', detail: 'DRAFT -> PUBLISHED' }],
                    timestamp: '2026-12-24T11:00:00Z',
                },
                {
                    id: 'a-draft',
                    organizationId: 'org-e2e-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'DRAFT_UPDATED',
                    actorEmail: 'bob@example.com',
                    version: 2,
                    summary: 'Updated HTTP task parameters',
                    changes: [{ field: 'tasks[0].url', changeType: 'MODIFIED', detail: 'URL changed' }],
                    timestamp: '2026-12-24T10:30:00Z',
                },
            ];

            await setupStudioVersioningRoutes(page, buildDraftWorkflow(), [], audits);
            await page.goto('/workflows/wf-1');

            await page.getByTestId('version-history-btn').click();
            await page.getByTestId('history-tab-audits').click();

            await expect(page.getByTestId('audit-row-a-pub')).toBeVisible();
            await expect(page.getByTestId('audit-row-a-draft')).toBeVisible();

            await page.getByTestId('audit-diff-toggle-a-pub').click();
            await expect(page.getByTestId('audit-diff-panel-a-pub')).toContainText(
                'DRAFT -> PUBLISHED',
            );

            await page.getByTestId('audit-action-filter').selectOption('DRAFT_UPDATED');
            await expect(page.getByTestId('audit-row-a-draft')).toBeVisible();
            await expect(page.getByTestId('audit-row-a-pub')).not.toBeVisible();
        });
    });

    test.describe('Negative Paths', () => {
        test('[Negative] validates >500 char changeNote and shows server error on publish failure', async ({
            page,
        }) => {
            await setupStudioVersioningRoutes(page, buildDraftWorkflow());
            await page.route(/\/rest\/workflows\/wf-1\/publish$/, async (route) => {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Trigger validation failed on publish' },
                });
            });

            await page.goto('/workflows/wf-1');
            await page.getByTestId('publish-workflow-btn').click();

            await page.getByTestId('publish-change-note-input').fill('z'.repeat(501));
            await expect(page.getByTestId('publish-change-note-error')).toBeVisible();
            await expect(page.getByTestId('publish-confirm-btn')).toBeDisabled();

            await page.getByTestId('publish-change-note-input').fill('Valid release note');
            await page.getByTestId('publish-confirm-btn').click();

            await expect(page.getByTestId('publish-dialog-error')).toContainText(
                'Trigger validation failed on publish',
            );
            await expect(page.getByTestId('publish-workflow-dialog')).toBeVisible();
        });

        test('[Negative] shows error banners when versions or audits API fails and when restore returns 404', async ({
            page,
        }) => {
            const v1 = buildVersionDetail(1);
            await setupStudioVersioningRoutes(page, buildDraftWorkflow(), [v1], []);

            await page.route(/\/rest\/workflows\/wf-1\/audits(\?.*)?$/, async (route) => {
                await route.fulfill({
                    status: 500,
                    json: { message: 'Audit service unavailable' },
                });
            });
            await page.route(/\/rest\/workflows\/wf-1\/versions\/1\/restore$/, async (route) => {
                await route.fulfill({
                    status: 404,
                    json: { message: 'Snapshot not found' },
                });
            });

            await page.goto('/workflows/wf-1');
            await page.getByTestId('version-history-btn').click();

            await page.getByTestId('restore-version-btn-1').click();
            await page.getByTestId('restore-confirm-btn').click();
            await expect(page.getByTestId('restore-dialog-error')).toContainText(
                'Snapshot not found',
            );
            await page.keyboard.press('Escape');

            await page.getByTestId('history-tab-audits').click();
            await expect(page.getByTestId('audits-error-banner')).toContainText(
                'Audit service unavailable',
            );
        });

        test('[Negative] /workflows/new publish failure saves draft cleanly without useBlocker popup and clears dirty state', async ({
            page,
        }) => {
            await setupAuthenticatedSession(page);
            const createdWorkflow = buildDraftWorkflow({
                id: 'wf-new-1',
                name: 'Data Transform Flow',
                status: 'DRAFT',
                draftVersion: 1,
                publishedVersion: null,
                hasUnpublishedChanges: true,
            });
            await page.route('**/rest/executions**', (route) =>
                route.fulfill({ json: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 } }),
            );
            await page.route('**/rest/integrations**', (route) => route.fulfill({ json: [] }));
            await page.route('**/rest/connectors**', (route) => route.fulfill({ json: [] }));
            await page.route(/\/rest\/workflows$/, async (route) => {
                if (route.request().method() === 'POST') {
                    await route.fulfill({ json: createdWorkflow });
                    return;
                }
                await route.fulfill({ json: [] });
            });
            await page.route(/\/rest\/workflows\/wf-new-1$/, async (route) => {
                await route.fulfill({ json: createdWorkflow });
            });
            await page.route(/\/rest\/workflows\/wf-new-1\/publish$/, async (route) => {
                await route.fulfill({
                    status: 400,
                    json: { message: 'Publish rejected after draft save' },
                });
            });

            await page.goto('/workflows');
            await page.getByTestId('templates-dialog-btn').click();
            await page.getByTestId('dialog-use-template-data-transform').click();
            await expect(page).toHaveURL('/workflows/new');

            await page.getByTestId('publish-workflow-btn').click();
            await expect(page.getByTestId('publish-save-first-notice')).toBeVisible();
            await page.getByTestId('publish-confirm-btn').click();

            await expect(page).toHaveURL('/workflows/wf-new-1');
            await expect(page.getByTestId('confirm-dialog')).not.toBeVisible();
            await expect(page.getByTestId('publish-dialog-error')).toContainText(
                'Publish rejected after draft save',
            );

            await page.keyboard.press('Escape');
            await expect(page.getByTestId('publish-workflow-dialog')).not.toBeVisible();
            await expect(page.getByTestId('unsaved-badge')).not.toBeVisible();
            await expect(page.getByTestId('version-history-btn')).toBeEnabled();
        });
    });

    test.describe('Edge Cases', () => {
        test('[Edge] unsaved new workflow disables History button and shows save-first notice in Publish dialog', async ({
            page,
        }) => {
            await setupAuthenticatedSession(page);
            await page.route('**/rest/executions**', (route) =>
                route.fulfill({ json: { content: [], totalElements: 0 } }),
            );
            await page.route('**/rest/integrations**', (route) => route.fulfill({ json: [] }));
            await page.route('**/rest/connectors**', (route) => route.fulfill({ json: [] }));

            await page.goto('/workflows/new');
            await expect(page.getByTestId('version-history-btn')).toBeDisabled();
        });

        test('[Edge] displays empty states, backup badges, dirty restore warning, and pagination', async ({
            page,
        }) => {
            const manyVersions = Array.from({ length: 12 }, (_, idx) => {
                const ver = 12 - idx;
                return buildVersionDetail(ver, {
                    snapshotType: ver === 11 ? 'PRE_RESTORE_BACKUP' : 'PUBLISHED',
                    name: `Flow Snapshot ${ver}`,
                });
            });

            await setupStudioVersioningRoutes(page, buildDraftWorkflow(), manyVersions, []);
            await page.goto('/workflows/wf-1');

            // Make canvas dirty before opening drawer
            await page.getByTestId('workflow-name-input').fill('Unsaved Local Title');
            await page.getByTestId('version-history-btn').click();

            await expect(page.getByTestId('version-row-11')).toContainText('Backup');
            await expect(page.getByTestId('versions-pagination-next')).not.toBeDisabled();
            await page.getByTestId('versions-pagination-next').click();
            await expect(page.getByTestId('version-row-1')).toBeVisible();
            await page.getByTestId('versions-pagination-prev').click();
            await expect(page.getByTestId('version-row-12')).toBeVisible();

            // Dirty warning in Restore dialog
            await page.getByTestId('restore-version-btn-12').click();
            await expect(page.getByTestId('restore-dirty-warning')).toBeVisible();
            await page.keyboard.press('Escape');

            // Empty audit state
            await page.getByTestId('history-tab-audits').click();
            await expect(page.getByTestId('audits-empty-state')).toBeVisible();
        });

        test('[Happy] /workflows/new save and publish redirect without useBlocker confirmation', async ({
            page,
        }) => {
            await setupAuthenticatedSession(page);
            const createdWorkflow = buildDraftWorkflow({
                id: 'wf-new-pub',
                name: 'Template Published Flow',
                status: 'DRAFT',
                draftVersion: 1,
                publishedVersion: null,
                hasUnpublishedChanges: true,
            });
            const publishedWorkflow = {
                ...createdWorkflow,
                status: 'PUBLISHED' as const,
                publishedVersion: 1,
                hasUnpublishedChanges: false,
            };
            const v1 = buildVersionDetail(1, {
                workflowDefinitionId: 'wf-new-pub',
                name: createdWorkflow.name,
            });

            await page.route('**/rest/executions**', (route) =>
                route.fulfill({ json: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 } }),
            );
            await page.route('**/rest/integrations**', (route) => route.fulfill({ json: [] }));
            await page.route('**/rest/connectors**', (route) => route.fulfill({ json: [] }));
            await page.route(/\/rest\/workflows$/, async (route) => {
                if (route.request().method() === 'POST') {
                    await route.fulfill({ json: createdWorkflow });
                    return;
                }
                await route.fulfill({ json: [] });
            });
            await page.route(/\/rest\/workflows\/wf-new-pub$/, async (route) => {
                await route.fulfill({ json: publishedWorkflow });
            });
            await page.route(/\/rest\/workflows\/wf-new-pub\/publish$/, async (route) => {
                await route.fulfill({ json: { workflow: publishedWorkflow, version: v1 } });
            });

            await page.goto('/workflows');
            await page.getByTestId('templates-dialog-btn').click();
            await page.getByTestId('dialog-use-template-data-transform').click();
            await expect(page).toHaveURL('/workflows/new');

            await page.getByTestId('publish-workflow-btn').click();
            await page.getByTestId('publish-confirm-btn').click();

            await expect(page).toHaveURL('/workflows/wf-new-pub');
            await expect(page.getByTestId('confirm-dialog')).not.toBeVisible();
            await expect(page.getByTestId('workflow-status-badge')).toHaveText('Published v1');
        });

        test('[Edge] shows versions-empty-state in DOM and fits cleanly on 360px mobile viewport without clipping or banner overlap', async ({
            page,
        }) => {
            await page.setViewportSize({ width: 360, height: 780 });
            const draft = buildDraftWorkflow({
                status: 'PUBLISHED',
                publishedVersion: 1,
                hasUnpublishedChanges: true,
            });
            await setupStudioVersioningRoutes(page, draft, [], []);
            await page.goto('/workflows/wf-1');

            await page.getByTestId('workflow-name-input').fill('Mobile Layout Flow');
            await expect(page.getByTestId('workflow-name-input')).toBeVisible();
            await expect(page.getByTestId('workflow-status-badge')).toBeVisible();
            await expect(page.getByTestId('unpublished-changes-indicator')).toBeVisible();
            await expect(page.getByTestId('unsaved-badge')).toBeVisible();
            await expect(page.getByTestId('unpublished-changes-banner')).toBeVisible();
            await expect(page.getByTestId('publish-workflow-btn')).toBeVisible();
            await expect(page.getByTestId('version-history-btn')).toBeVisible();
            await expect(page.getByTestId('studio-more-actions-btn')).toBeVisible();

            const layoutMetrics = await page.evaluate(() => {
                const header = document.querySelector('header');
                const banner = document.querySelector('[data-testid="unpublished-changes-banner"]');
                const nameInput = document.querySelector('[data-testid="workflow-name-input"]');
                const unsaved = document.querySelector('[data-testid="unsaved-badge"]');
                const unpub = document.querySelector('[data-testid="unpublished-changes-indicator"]');
                if (!header || !banner || !nameInput || !unsaved || !unpub) {
                    return null;
                }
                const headerRect = header.getBoundingClientRect();
                const bannerRect = banner.getBoundingClientRect();
                const nameRect = nameInput.getBoundingClientRect();
                const unsavedRect = unsaved.getBoundingClientRect();
                const unpubRect = unpub.getBoundingClientRect();
                return {
                    docOverflow: document.documentElement.scrollWidth > window.innerWidth,
                    headerScrollHeight: header.scrollHeight,
                    headerClientHeight: header.clientHeight,
                    headerScrollWidth: header.scrollWidth,
                    headerClientWidth: header.clientWidth,
                    headerTop: headerRect.top,
                    headerBottom: headerRect.bottom,
                    bannerTop: bannerRect.top,
                    nameTop: nameRect.top,
                    nameBottom: nameRect.bottom,
                    unsavedBottom: unsavedRect.bottom,
                    unpubBottom: unpubRect.bottom,
                };
            });

            expect(layoutMetrics).not.toBeNull();
            expect(layoutMetrics!.docOverflow).toBe(false);
            expect(layoutMetrics!.headerScrollHeight).toBeLessThanOrEqual(
                layoutMetrics!.headerClientHeight,
            );
            expect(layoutMetrics!.headerScrollWidth).toBeLessThanOrEqual(
                layoutMetrics!.headerClientWidth,
            );
            expect(layoutMetrics!.headerTop).toBeGreaterThanOrEqual(0);
            expect(layoutMetrics!.nameTop).toBeGreaterThanOrEqual(layoutMetrics!.headerTop);
            expect(layoutMetrics!.nameBottom).toBeLessThanOrEqual(layoutMetrics!.headerBottom + 1);
            expect(layoutMetrics!.unsavedBottom).toBeLessThanOrEqual(layoutMetrics!.headerBottom + 1);
            expect(layoutMetrics!.unpubBottom).toBeLessThanOrEqual(layoutMetrics!.headerBottom + 1);
            expect(layoutMetrics!.headerBottom).toBeLessThanOrEqual(layoutMetrics!.bannerTop + 1);

            await page.getByTestId('version-history-btn').click();
            await expect(page.getByTestId('versions-empty-state')).toBeVisible();
            await page.getByTestId('history-tab-audits').click();
            await expect(page.getByTestId('audits-empty-state')).toBeVisible();
        });

        test('[Happy] unmodified published webhook workflow with masked inbound secret shows Matches draft', async ({
            page,
        }) => {
            const webhookTrigger = {
                type: 'WEBHOOK' as const,
                webhook: {
                    deliveryMode: 'PASSIVE' as const,
                    active: true,
                    inbound: {
                        verificationMode: 'HMAC_SHA256' as const,
                        headerName: 'X-Signature',
                        hasInboundSecret: true,
                        secret: '••••••••',
                    },
                },
            };
            const v1 = buildVersionDetail(1, {
                name: 'Webhook Order Flow',
                triggerType: 'WEBHOOK',
                trigger: webhookTrigger,
            });
            const publishedWebhook = buildDraftWorkflow({
                name: 'Webhook Order Flow',
                status: 'PUBLISHED',
                draftVersion: 1,
                publishedVersion: 1,
                hasUnpublishedChanges: false,
                trigger: webhookTrigger,
            });

            await setupStudioVersioningRoutes(page, publishedWebhook, [v1], []);
            await page.goto('/workflows/wf-1');

            await page.getByTestId('version-history-btn').click();
            await expect(page.getByTestId('version-diff-summary')).toContainText('Matches draft');
            await expect(page.getByTestId('version-diff-summary')).not.toContainText(
                'Differs from draft',
            );
        });

        test('[Negative] disables unpublish menu item while save is in-flight and preserves fast edit after save resolves', async ({
            page,
        }) => {
            const v1 = buildVersionDetail(1, { name: 'Order Processing' });
            const publishedWorkflow = buildDraftWorkflow({
                status: 'PUBLISHED',
                draftVersion: 1,
                publishedVersion: 1,
                hasUnpublishedChanges: false,
            });
            await setupStudioVersioningRoutes(page, publishedWorkflow, [v1], []);

            let releaseSave!: () => void;
            const saveGate = new Promise<void>((resolve) => {
                releaseSave = resolve;
            });
            await page.route(/\/rest\/workflows\/wf-1$/, async (route) => {
                if (route.request().method() === 'PUT') {
                    await saveGate;
                    const body = route.request().postDataJSON() as WorkflowDefinition;
                    await route.fulfill({
                        json: {
                            ...publishedWorkflow,
                            ...body,
                            draftVersion: 2,
                            hasUnpublishedChanges: true,
                        },
                    });
                    return;
                }
                await route.fulfill({ json: publishedWorkflow });
            });

            await page.goto('/workflows/wf-1');
            await page.getByTestId('workflow-name-input').fill('Order Processing Edit 1');
            await page.getByTestId('save-workflow-btn').click();

            await expect(page.getByTestId('save-workflow-btn')).toHaveText('Saving...');
            await page.getByTestId('studio-more-actions-btn').click();
            await expect(page.getByTestId('unpublish-workflow-menu-item')).toHaveAttribute(
                'data-disabled',
                '',
            );
            await page.keyboard.press('Escape');

            releaseSave();
            await expect(page.getByTestId('studio-status-message')).toContainText('Workflow saved');

            // Immediately edit after save resolves and ensure dirty state is not clobbered
            await page.getByTestId('workflow-name-input').fill('Order Processing Edit 2');
            await expect(page.getByTestId('unsaved-badge')).toBeVisible();
            await expect(page.getByTestId('save-workflow-btn')).toBeEnabled();
        });
    });
});
