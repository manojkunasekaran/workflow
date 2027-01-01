// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import WorkflowAuditsPage from '../WorkflowAuditsPage';
import { workflowAuditApi } from '@/api/workflowAuditApi';
import { workflowApi } from '@/api/workflowApi';
import type { PageResponse, WorkflowAuditLog } from '@/types/api';

vi.mock('@/api/workflowAuditApi', () => ({
    workflowAuditApi: {
        getOrgAudits: vi.fn(),
    },
}));

vi.mock('@/api/workflowApi', () => ({
    workflowApi: {
        getAll: vi.fn(),
    },
}));

function makePage(
    content: WorkflowAuditLog[],
    overrides: Partial<PageResponse<WorkflowAuditLog>> = {},
): PageResponse<WorkflowAuditLog> {
    return {
        content,
        totalElements: content.length,
        totalPages: 1,
        number: 0,
        size: 20,
        ...overrides,
    };
}

function renderAuditsPage() {
    return render(
        <MemoryRouter>
            <WorkflowAuditsPage />
        </MemoryRouter>,
    );
}

describe('WorkflowAuditsPage', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(workflowApi.getAll).mockResolvedValue([
            { id: 'wf-1', name: 'Order Flow', tasks: [] },
        ]);
    });

    it('[Happy] renders audit logs, toggles structured diff panel, and resets page to 0 on filter change', async () => {
        const page0 = makePage(
            [
                {
                    id: 'aud-1',
                    organizationId: 'org-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Flow',
                    action: 'DRAFT_UPDATED',
                    actorEmail: 'alice@acme.io',
                    version: 2,
                    summary: 'Updated HTTP endpoint',
                    changes: [
                        {
                            field: 'tasks[0].parameters.url',
                            changeType: 'MODIFIED',
                            detail: 'https://v1.example.com -> https://v2.example.com',
                        },
                    ],
                    timestamp: '2026-12-24T12:00:00Z',
                },
            ],
            { totalElements: 25, totalPages: 2, number: 0 },
        );
        const page1 = makePage(
            [
                {
                    id: 'aud-2',
                    organizationId: 'org-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Flow',
                    action: 'CREATED',
                    actorEmail: 'bob@acme.io',
                    version: 1,
                    summary: 'Created workflow',
                    timestamp: '2026-12-23T12:00:00Z',
                },
            ],
            { totalElements: 25, totalPages: 2, number: 1 },
        );

        vi.mocked(workflowAuditApi.getOrgAudits)
            .mockResolvedValueOnce(page0)
            .mockResolvedValueOnce(page1)
            .mockResolvedValueOnce(page0);

        renderAuditsPage();

        await waitFor(() => {
            expect(screen.getByTestId('audit-row-aud-1')).toBeInTheDocument();
        });

        expect(screen.getByTestId('audit-action-badge-aud-1')).toHaveTextContent('Draft updated');
        expect(screen.queryByTestId('audit-diff-panel-aud-1')).not.toBeInTheDocument();

        fireEvent.click(screen.getByTestId('audit-diff-toggle-aud-1'));
        expect(screen.getByTestId('audit-diff-panel-aud-1')).toHaveTextContent(
            'tasks[0].parameters.url',
        );
        fireEvent.click(screen.getByTestId('audit-diff-toggle-aud-1'));
        expect(screen.queryByTestId('audit-diff-panel-aud-1')).not.toBeInTheDocument();

        fireEvent.click(screen.getByTestId('audits-pagination-next'));
        await waitFor(() => {
            expect(screen.getByTestId('audit-row-aud-2')).toBeInTheDocument();
        });

        fireEvent.change(screen.getByTestId('audits-filter-action'), {
            target: { value: 'PUBLISHED' },
        });
        await waitFor(() => {
            expect(workflowAuditApi.getOrgAudits).toHaveBeenLastCalledWith(
                expect.objectContaining({ page: 0, action: 'PUBLISHED' }),
            );
        });
    });

    it('[Happy] flushes actor filter immediately on Enter and sends date range bounds', async () => {
        vi.mocked(workflowAuditApi.getOrgAudits).mockResolvedValue(makePage([]));

        renderAuditsPage();

        await waitFor(() => {
            expect(screen.getByTestId('audits-empty-state')).toBeInTheDocument();
        });

        const actorInput = screen.getByTestId('audits-filter-actor');
        fireEvent.change(actorInput, { target: { value: 'alice@acme.io' } });
        fireEvent.keyDown(actorInput, { key: 'Enter' });

        await waitFor(() => {
            expect(workflowAuditApi.getOrgAudits).toHaveBeenCalledWith(
                expect.objectContaining({ page: 0, actor: 'alice@acme.io' }),
            );
        });

        fireEvent.change(screen.getByTestId('audits-filter-from'), {
            target: { value: '2026-12-20' },
        });
        fireEvent.change(screen.getByTestId('audits-filter-to'), {
            target: { value: '2026-12-24' },
        });

        await waitFor(() => {
            expect(workflowAuditApi.getOrgAudits).toHaveBeenLastCalledWith(
                expect.objectContaining({
                    from: '2026-12-20T00:00:00.000Z',
                    to: '2026-12-24T23:59:59.999Z',
                }),
            );
        });
    });

    it('[Negative] renders audits-error-banner and omits table when audit API fails, while surviving workflow list failure', async () => {
        const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {});
        vi.mocked(workflowApi.getAll).mockRejectedValueOnce(new Error('Workflow list failed'));
        vi.mocked(workflowAuditApi.getOrgAudits).mockRejectedValueOnce(
            new Error('Audit service unavailable'),
        );

        renderAuditsPage();

        await waitFor(() => {
            expect(screen.getByTestId('audits-error-banner')).toBeInTheDocument();
        });

        expect(screen.getByTestId('audits-error-banner')).toHaveTextContent(
            'Audit service unavailable',
        );
        expect(screen.queryByTestId('audits-table-container')).not.toBeInTheDocument();
        warnSpy.mockRestore();
    });

    it('[Negative] discards stale out-of-order audit responses using monotonic request guard', async () => {
        let resolveFirst!: (value: PageResponse<WorkflowAuditLog>) => void;
        let resolveSecond!: (value: PageResponse<WorkflowAuditLog>) => void;

        vi.mocked(workflowAuditApi.getOrgAudits)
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

        renderAuditsPage();

        fireEvent.change(screen.getByTestId('audits-filter-action'), {
            target: { value: 'PUBLISHED' },
        });

        resolveSecond(
            makePage([
                {
                    id: 'aud-fresh',
                    organizationId: 'org-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Flow',
                    action: 'PUBLISHED',
                    summary: 'Fresh response',
                    timestamp: '2026-12-24T12:00:00Z',
                },
            ]),
        );

        await waitFor(() => {
            expect(screen.getByTestId('audit-row-aud-fresh')).toBeInTheDocument();
        });

        resolveFirst(
            makePage([
                {
                    id: 'aud-stale',
                    organizationId: 'org-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Flow',
                    action: 'CREATED',
                    summary: 'Stale response',
                    timestamp: '2026-12-20T12:00:00Z',
                },
            ]),
        );

        await waitFor(() => {
            expect(screen.getByTestId('audit-row-aud-fresh')).toBeInTheDocument();
        });
        expect(screen.queryByTestId('audit-row-aud-stale')).not.toBeInTheDocument();
    });

    it('[Edge] renders deleted workflow without studio link and shows System fallback when actor is null', async () => {
        vi.mocked(workflowAuditApi.getOrgAudits).mockResolvedValue(
            makePage([
                {
                    id: 'aud-del',
                    organizationId: 'org-1',
                    workflowDefinitionId: 'wf-gone',
                    workflowName: 'Retired Flow',
                    action: 'DELETED',
                    actorUserId: null,
                    actorEmail: null,
                    summary: 'Workflow deleted',
                    timestamp: '2026-12-24T12:00:00Z',
                },
            ]),
        );

        renderAuditsPage();

        await waitFor(() => {
            expect(screen.getByTestId('audit-row-aud-del')).toBeInTheDocument();
        });

        const row = screen.getByTestId('audit-row-aud-del');
        expect(row).toHaveTextContent('Retired Flow');
        expect(row).toHaveTextContent('Removed');
        expect(row).toHaveTextContent('System');
        expect(screen.getByTestId('audit-action-badge-aud-del')).toHaveTextContent('Deleted');
        expect(screen.queryByRole('link', { name: 'Retired Flow' })).not.toBeInTheDocument();
    });
});
