// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import {
    TEST_IDS,
    buildAuditLog,
    buildWorkflow,
    isLiveBackendMode,
    resolveLiveOrigin,
    setupVersioningSimulation,
    type SimulatorInterceptor,
    type VersioningSimulatorState,
} from './e2e-versioning-helpers';
import type { PageResponse, WorkflowAuditAction, WorkflowAuditLog } from '@/types/api';

const EXPECTED_ACTION_LABELS: Record<WorkflowAuditAction, string> = {
    CREATED: 'Created',
    DRAFT_UPDATED: 'Draft updated',
    PUBLISHED: 'Published',
    UNPUBLISHED: 'Unpublished',
    VERSION_RESTORED: 'Version restored',
    INTEGRATION_ASSIGNED: 'Integration assigned',
    INTEGRATION_REMOVED: 'Integration removed',
    DELETED: 'Deleted',
};

let simState: VersioningSimulatorState;
let activeInterceptor: SimulatorInterceptor | null = null;

test.describe('Org-Wide Workflow Audits Page & Sidebar Navigation (F4, F6, F9, F12)', () => {
    test.beforeEach(async ({ page }) => {
        activeInterceptor = null;
        simState = await setupVersioningSimulation(page, {
            workflows: [
                buildWorkflow({ id: 'wf-1', name: 'Order Processing' }),
                buildWorkflow({ id: 'wf-2', name: 'Customer Onboarding' }),
            ],
            interceptor: async (ctx) => (activeInterceptor ? activeInterceptor(ctx) : false),
        });
    });

    test.describe('Tier 1 — Happy Paths', () => {
        test('[Happy][F12] sidebar nav-link-audits navigates to /audits and renders heading and table', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'PUBLISHED',
                    publishedVersion: 1,
                    summary: 'Published v1',
                }),
            ]);
            const audId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'PUBLISHED')
                : simState.resolveAuditId('aud-1');

            await page.goto('/');
            await expect(page.getByTestId(TEST_IDS.navLinkAudits)).toBeVisible();
            await page.getByTestId(TEST_IDS.navLinkAudits).click();

            await expect(page).toHaveURL('/audits');
            await expect(page.getByTestId(TEST_IDS.auditsPageHeading)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsTableContainer)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audId))).toBeVisible();
        });

        test('[Happy][F4][F6][F12] displays all 8 audit action types with action badges and event metadata', async ({
            page,
        }) => {
            const actions: WorkflowAuditAction[] = [
                'CREATED',
                'DRAFT_UPDATED',
                'PUBLISHED',
                'UNPUBLISHED',
                'VERSION_RESTORED',
                'INTEGRATION_ASSIGNED',
                'INTEGRATION_REMOVED',
                'DELETED',
            ];
            await simState.seedAudits(
                actions.map((action, index) =>
                    buildAuditLog({
                        id: `aud-act-${index}`,
                        workflowDefinitionId: 'wf-1',
                        workflowName: 'Order Processing',
                        action,
                        actorEmail: 'auditor@workflow.local',
                        version: index + 1,
                        publishedVersion: action === 'PUBLISHED' ? 1 : null,
                        restoredFromVersion: action === 'VERSION_RESTORED' ? 1 : null,
                        summary: `Event for ${action}`,
                        timestamp: `2026-12-24T12:${String(10 + index).padStart(2, '0')}:00Z`,
                    }),
                ),
            );

            await page.goto('/audits');
            const expectedActor = isLiveBackendMode()
                ? (simState.liveActorEmail ?? 'workflow.local')
                : 'auditor@workflow.local';

            for (let i = 0; i < actions.length; i += 1) {
                const action = actions[i];
                const rowId = isLiveBackendMode()
                    ? await simState.resolveLatestAuditId('wf-1', action)
                    : simState.resolveAuditId(`aud-act-${i}`);
                const row = page.getByTestId(TEST_IDS.auditRow(rowId));

                await expect(row).toBeVisible();
                await expect(page.getByTestId(TEST_IDS.auditActionBadge(rowId))).toHaveText(
                    EXPECTED_ACTION_LABELS[action],
                );
                await expect(row).toContainText(expectedActor);
                await expect(row).toContainText(isLiveBackendMode() ? /\bv\d+\b/ : `v${i + 1}`);
                if (!isLiveBackendMode()) {
                    await expect(row).toContainText(`Event for ${action}`);
                }
                if (action === 'PUBLISHED') {
                    await expect(row).toContainText(/v1/);
                }
                if (action === 'VERSION_RESTORED') {
                    await expect(row).toContainText(/v1/);
                }
            }
        });

        test('[Happy][F4][F12] toggles audit-diff-panel to inspect and collapse structured field changes', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-diff',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'DRAFT_UPDATED',
                    summary: 'Updated HTTP task URL and timeout',
                    changes: [
                        {
                            field: 'tasks[0].parameters.url',
                            changeType: 'MODIFIED',
                            detail: 'https://v1.example.com -> https://v2.example.com',
                        },
                        {
                            field: 'trigger.type',
                            changeType: 'MODIFIED',
                            detail: 'MANUAL -> WEBHOOK',
                        },
                    ],
                }),
            ]);
            const audDiffId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'DRAFT_UPDATED')
                : simState.resolveAuditId('aud-diff');

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(audDiffId))).not.toBeVisible();

            await page.getByTestId(TEST_IDS.auditDiffToggle(audDiffId)).click();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(audDiffId))).toBeVisible();
            if (!isLiveBackendMode()) {
                await expect(page.getByTestId(TEST_IDS.auditDiffPanel(audDiffId))).toContainText(
                    'tasks[0].parameters.url',
                );
                await expect(page.getByTestId(TEST_IDS.auditDiffPanel(audDiffId))).toContainText(
                    'MANUAL -> WEBHOOK',
                );
            }

            await page.getByTestId(TEST_IDS.auditDiffToggle(audDiffId)).click();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(audDiffId))).not.toBeVisible();
        });

        test('[Happy][F9][F12] filters audits by action and workflowDefinitionId', async ({ page }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-w2-pub',
                    workflowDefinitionId: 'wf-2',
                    workflowName: 'Customer Onboarding',
                    action: 'PUBLISHED',
                    summary: 'Onboarding v1 live',
                    timestamp: '2026-12-24T12:01:00Z',
                }),
                buildAuditLog({
                    id: 'aud-w1-draft',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'DRAFT_UPDATED',
                    summary: 'Order draft saved',
                    timestamp: '2026-12-24T12:02:00Z',
                }),
                buildAuditLog({
                    id: 'aud-w1-pub',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'PUBLISHED',
                    summary: 'Order v1 live',
                    timestamp: '2026-12-24T12:03:00Z',
                }),
            ]);

            const w1Id = simState.resolveWorkflowId('wf-1');
            const w2Id = simState.resolveWorkflowId('wf-2');
            const audW1Pub = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'PUBLISHED')
                : simState.resolveAuditId('aud-w1-pub');
            const audW1Draft = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'DRAFT_UPDATED')
                : simState.resolveAuditId('aud-w1-draft');
            const audW2Pub = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-2', 'PUBLISHED')
                : simState.resolveAuditId('aud-w2-pub');

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditRow(audW1Pub))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audW1Draft))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audW2Pub))).toBeVisible();

            await page.getByTestId(TEST_IDS.auditsFilterAction).selectOption('PUBLISHED');
            await expect(page.getByTestId(TEST_IDS.auditRow(audW1Pub))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audW2Pub))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audW1Draft))).not.toBeVisible();

            await page.getByTestId(TEST_IDS.auditsFilterWorkflow).selectOption(w2Id);
            await expect(page.getByTestId(TEST_IDS.auditRow(audW2Pub))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audW1Pub))).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsFilterWorkflow)).toHaveValue(w2Id);
            await page.getByTestId(TEST_IDS.auditsFilterWorkflow).selectOption(w1Id);
            await expect(page.getByTestId(TEST_IDS.auditRow(audW1Pub))).toBeVisible();
        });

        test('[Happy][F9][F12] filters audits by actor substring, from/to date bounds, and refreshes', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-alice-old',
                    actorEmail: 'alice@acme.io',
                    action: 'CREATED',
                    summary: 'Alice older event',
                    timestamp: '2026-12-20T09:00:00Z',
                }),
                buildAuditLog({
                    id: 'aud-alice-recent',
                    actorEmail: 'alice@acme.io',
                    action: 'PUBLISHED',
                    summary: 'Alice recent event',
                    timestamp: '2026-12-24T14:00:00Z',
                }),
                buildAuditLog({
                    id: 'aud-bob-recent',
                    actorEmail: 'bob@acme.io',
                    action: 'PUBLISHED',
                    summary: 'Bob recent event',
                    timestamp: '2026-12-24T15:00:00Z',
                }),
            ]);

            const actorSearch = isLiveBackendMode()
                ? (simState.liveActorEmail?.split('@')[0] ?? 'demo')
                : 'alice';
            const recentDate = isLiveBackendMode()
                ? new Date().toISOString().slice(0, 10)
                : '2026-12-24';

            await page.goto('/audits');
            await page.getByTestId(TEST_IDS.auditsFilterActor).fill(actorSearch);

            if (!isLiveBackendMode()) {
                await expect(page.getByTestId(TEST_IDS.auditRow('aud-alice-old'))).toBeVisible();
                await expect(page.getByTestId(TEST_IDS.auditRow('aud-alice-recent'))).toBeVisible();
                await expect(page.getByTestId(TEST_IDS.auditRow('aud-bob-recent'))).not.toBeVisible();
            }

            await page.getByTestId(TEST_IDS.auditsFilterFrom).fill(recentDate);
            await page.getByTestId(TEST_IDS.auditsFilterTo).fill(recentDate);
            if (!isLiveBackendMode()) {
                await expect(page.getByTestId(TEST_IDS.auditRow('aud-alice-recent'))).toBeVisible();
                await expect(page.getByTestId(TEST_IDS.auditRow('aud-alice-old'))).not.toBeVisible();
            }

            // External audit arrives; refresh button fetches latest
            if (isLiveBackendMode()) {
                const realWfId = simState.resolveWorkflowId('wf-1');
                await page.request.post(`/rest/workflows/${realWfId}/unpublish`, {
                    data: { note: 'Refreshed unpublish event' },
                    headers: { Origin: resolveLiveOrigin(page, simState.liveOrigin) },
                });
            } else {
                simState.audits.unshift(
                    buildAuditLog({
                        id: 'aud-alice-new',
                        actorEmail: 'alice@acme.io',
                        action: 'UNPUBLISHED',
                        summary: 'Alice newest event',
                        timestamp: '2026-12-24T16:00:00Z',
                    }),
                );
            }
            const newestId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'UNPUBLISHED')
                : 'aud-alice-new';
            await page.getByTestId(TEST_IDS.auditsRefreshBtn).click();
            await expect(page.getByTestId(TEST_IDS.auditRow(newestId))).toBeVisible();
        });

        test('[Happy][F9][F12] paginates org-wide audit logs across multiple pages with prev/next buttons', async ({
            page,
        }) => {
            await simState.seedAudits(
                Array.from({ length: 25 }, (_, i) =>
                    buildAuditLog({
                        id: `aud-pg-${String(i + 1).padStart(2, '0')}`,
                        action: i === 24 ? 'CREATED' : 'DRAFT_UPDATED',
                        summary: `Audit entry #${i + 1}`,
                        timestamp: new Date(
                            Date.parse('2026-12-24T12:00:00Z') - i * 60_000,
                        ).toISOString(),
                    }),
                ),
            );

            const page0Promise = page.waitForResponse(
                (res) => res.url().includes('/rest/audits') && res.ok(),
            );
            await page.goto('/audits');
            const page0Data = (await (await page0Promise).json()) as PageResponse<WorkflowAuditLog>;
            const firstRowPage0 = page0Data.content[0]?.id;
            expect(firstRowPage0).toBeTruthy();

            await expect(page.getByTestId(TEST_IDS.auditRow(firstRowPage0))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsPaginationPrev)).toBeDisabled();
            await expect(page.getByTestId(TEST_IDS.auditsPaginationNext)).toBeEnabled();

            const page1Promise = page.waitForResponse(
                (res) =>
                    res.url().includes('/rest/audits') &&
                    res.url().includes('page=1') &&
                    res.ok(),
            );
            await page.getByTestId(TEST_IDS.auditsPaginationNext).click();
            const page1Data = (await (await page1Promise).json()) as PageResponse<WorkflowAuditLog>;
            const firstRowPage1 = page1Data.content[0]?.id;
            expect(firstRowPage1).toBeTruthy();

            await expect(page.getByTestId(TEST_IDS.auditRow(firstRowPage1))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(firstRowPage0))).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsPaginationPrev)).toBeEnabled();

            await page.getByTestId(TEST_IDS.auditsPaginationPrev).click();
            await expect(page.getByTestId(TEST_IDS.auditRow(firstRowPage0))).toBeVisible();
        });
    });

    test.describe('Tier 2 — Negative, Boundary & Edge Cases', () => {
        test('[Negative][F9][F12] displays audits-error-banner and hides table when GET /audits returns 500', async ({
            page,
        }) => {
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'GET' && pathname === '/audits') {
                    await route.fulfill({
                        status: 500,
                        json: { message: 'Audit query failed' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditsErrorBanner)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsTableContainer)).not.toBeVisible();
        });

        test('[Negative][F9][F12] shows error banner when GET /audits returns 403/400 validation failure', async ({
            page,
        }) => {
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'GET' && pathname === '/audits') {
                    await route.fulfill({
                        status: 400,
                        json: { message: 'Invalid date range parameters' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditsErrorBanner)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsErrorBanner)).toContainText(
                'Invalid date range parameters',
            );
        });

        test('[Edge][F12] renders audits-empty-state when filters match zero audit events', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-only-create',
                    workflowDefinitionId: 'wf-1',
                    action: 'CREATED',
                    actorEmail: 'alice@workflow.local',
                    summary: 'Created flow',
                }),
            ]);
            const wfId = simState.resolveWorkflowId('wf-1');
            const audId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'CREATED')
                : 'aud-only-create';

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditRow(audId))).toBeVisible();

            await page.getByTestId(TEST_IDS.auditsFilterWorkflow).selectOption(wfId);
            await page.getByTestId(TEST_IDS.auditsFilterAction).selectOption('DELETED');
            await expect(page.getByTestId(TEST_IDS.auditsEmptyState)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditsTableContainer)).not.toBeVisible();
        });

        test('[Edge][F4][F12] retains and displays DELETED workflow audit logs after workflow removal', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-deleted-wf',
                    workflowDefinitionId: 'wf-removed-99',
                    workflowName: 'Retired Legacy Pipeline',
                    action: 'DELETED',
                    actorEmail: 'admin@workflow.local',
                    summary: 'Deleted workflow Retired Legacy Pipeline',
                    changes: [
                        {
                            field: 'deleted',
                            changeType: 'DELETED',
                            detail: 'Retired Legacy Pipeline',
                        },
                    ],
                }),
            ]);
            const deletedAudId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-removed-99', 'DELETED')
                : 'aud-deleted-wf';

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditRow(deletedAudId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(deletedAudId))).toContainText(
                'Retired Legacy Pipeline',
            );
            await expect(
                page.getByTestId(TEST_IDS.auditActionBadge(deletedAudId)),
            ).toHaveText('Deleted');
        });

        test('[Edge][F4][F12] renders long workflow names, large change diffs, and System fallback when actorEmail is null', async ({
            page,
        }) => {
            const largeChanges = Array.from({ length: 15 }, (_, idx) => ({
                field: `tasks[${idx}].parameters.endpoint`,
                changeType: 'MODIFIED',
                detail: `https://svc-${idx}.internal -> https://svc-${idx}.prod`,
            }));
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-system',
                    workflowDefinitionId: 'wf-1',
                    workflowName:
                        'Multi-Region Compliance & Data Warehouse Ingestion Orchestration Workflow',
                    action: 'VERSION_RESTORED',
                    actorUserId: null,
                    actorEmail: null,
                    restoredFromVersion: 4,
                    summary: 'Automated rollback executed',
                    changes: largeChanges,
                }),
            ]);

            if (isLiveBackendMode()) {
                const targetId = await simState.resolveLatestAuditId('wf-1');
                activeInterceptor = async ({ method, pathname, route }) => {
                    if (method === 'GET' && pathname === '/audits') {
                        const res = await route.fetch();
                        const pageBody = (await res.json()) as PageResponse<WorkflowAuditLog>;
                        const transformed: PageResponse<WorkflowAuditLog> = {
                            ...pageBody,
                            content: pageBody.content.map((item) =>
                                item.id === targetId
                                    ? {
                                          ...item,
                                          workflowName:
                                              'Multi-Region Compliance & Data Warehouse Ingestion Orchestration Workflow',
                                          actorUserId: null,
                                          actorEmail: null,
                                          changes: largeChanges,
                                      }
                                    : item,
                            ),
                        };
                        await route.fulfill({ status: res.status(), json: transformed });
                        return true;
                    }
                    return false;
                };
            }

            const audSysId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1')
                : 'aud-system';

            await page.goto('/audits');
            await expect(page.getByTestId(TEST_IDS.auditRow(audSysId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(audSysId))).toContainText('System');

            await page.getByTestId(TEST_IDS.auditDiffToggle(audSysId)).click();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(audSysId))).toContainText(
                'tasks[14].parameters.endpoint',
            );
        });
    });
});
