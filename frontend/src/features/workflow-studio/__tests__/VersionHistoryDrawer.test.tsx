// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, cleanup, fireEvent, waitFor } from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { workflowApi } from '@/api/workflowApi';
import { workflowAuditApi } from '@/api/workflowAuditApi';
import type { WorkflowDefinition, WorkflowVersionDetail, WorkflowVersionSummary } from '@/types/api';
import { VersionHistoryDrawer } from '@/features/workflow-studio/VersionHistoryDrawer';

vi.mock('@/api/workflowApi', () => ({
    workflowApi: {
        listVersions: vi.fn(),
        getVersion: vi.fn(),
    },
}));

vi.mock('@/api/workflowAuditApi', () => ({
    workflowAuditApi: {
        getWorkflowAudits: vi.fn(),
    },
}));

const CURRENT_DRAFT: WorkflowDefinition = {
    id: 'wf-1',
    name: 'Billing Flow v2',
    status: 'PUBLISHED',
    publishedVersion: 2,
    hasUnpublishedChanges: true,
    tasks: [
        { taskId: 't1', type: 'HTTP_TASK', parameters: { url: 'https://api.example.com' } },
        { taskId: 't2', type: 'WAIT', parameters: { duration: 1000 } },
    ],
};

const VERSIONS: WorkflowVersionSummary[] = [
    {
        id: 'ver-2',
        workflowDefinitionId: 'wf-1',
        version: 2,
        snapshotType: 'PUBLISHED',
        name: 'Billing Flow',
        taskCount: 1,
        triggerType: 'MANUAL',
        publishedAt: '2026-12-24T10:00:00Z',
        publishedByEmail: 'admin@example.com',
        changeNote: 'Second publish',
    },
    {
        id: 'ver-1',
        workflowDefinitionId: 'wf-1',
        version: 1,
        snapshotType: 'PRE_RESTORE_BACKUP',
        name: 'Billing Flow Backup',
        taskCount: 1,
        triggerType: 'MANUAL',
        publishedAt: '2026-12-23T10:00:00Z',
        publishedByEmail: 'admin@example.com',
    },
];

const VERSION_2_DETAIL: WorkflowVersionDetail = {
    ...VERSIONS[0],
    tasks: [{ taskId: 't1', type: 'HTTP_TASK', parameters: { url: 'https://api.example.com' } }],
};

describe('VersionHistoryDrawer', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(workflowApi.listVersions).mockResolvedValue({
            content: VERSIONS,
            totalElements: 2,
            totalPages: 1,
            number: 0,
            size: 10,
        });
        vi.mocked(workflowApi.getVersion).mockResolvedValue(VERSION_2_DETAIL);
        vi.mocked(workflowAuditApi.getWorkflowAudits).mockResolvedValue({
            content: [
                {
                    id: 'audit-1',
                    organizationId: 'org-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Billing Flow',
                    action: 'PUBLISHED',
                    actorEmail: 'admin@example.com',
                    version: 2,
                    publishedVersion: 2,
                    summary: 'Published version v2',
                    changes: [{ field: 'tasks', changeType: 'ADDED', detail: 'Added t2' }],
                    timestamp: '2026-12-24T10:00:00Z',
                },
            ],
            totalElements: 1,
            totalPages: 1,
            number: 0,
            size: 10,
        });
    });

    afterEach(cleanup);

    it('[Happy] loads versions, renders Live badge, structured diff, and triggers restore callback', async () => {
        const onRequestRestore = vi.fn();
        render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={onRequestRestore}
            />,
        );

        await waitFor(() => {
            expect(screen.getByTestId('version-row-2')).toBeInTheDocument();
        });

        expect(screen.getByTestId('version-live-badge-2')).toHaveTextContent('Live');
        expect(screen.getByTestId('version-row-1')).toHaveTextContent('Backup');

        await waitFor(() => {
            expect(screen.getByTestId('version-diff-summary')).toHaveTextContent(
                'Differs from draft',
            );
        });
        expect(screen.getByTestId('version-diff-summary')).toHaveTextContent('Added in draft: t2');

        fireEvent.click(screen.getByTestId('restore-version-btn-2'));
        expect(onRequestRestore).toHaveBeenCalledWith(VERSIONS[0]);
    });

    it('[Happy] switches to Audit Log tab, filters by action, and expands change diff', async () => {
        render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        fireEvent.click(screen.getByTestId('history-tab-audits'));

        await waitFor(() => {
            expect(screen.getByTestId('audit-row-audit-1')).toBeInTheDocument();
        });

        fireEvent.click(screen.getByTestId('audit-diff-toggle-audit-1'));
        expect(screen.getByTestId('audit-diff-panel-audit-1')).toHaveTextContent('Added t2');

        fireEvent.change(screen.getByTestId('audit-action-filter'), {
            target: { value: 'PUBLISHED' },
        });

        await waitFor(() => {
            expect(workflowAuditApi.getWorkflowAudits).toHaveBeenLastCalledWith('wf-1', {
                page: 0,
                size: 10,
                action: 'PUBLISHED',
            });
        });
    });

    it('[Edge] toggles includeBackups filter and shows empty state when no versions exist', async () => {
        vi.mocked(workflowApi.listVersions).mockResolvedValueOnce({
            content: [],
            totalElements: 0,
            totalPages: 0,
            number: 0,
            size: 10,
        });

        render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        await waitFor(() => {
            expect(screen.getByTestId('versions-empty-state')).toBeInTheDocument();
        });

        fireEvent.click(screen.getByTestId('versions-include-backups-toggle'));

        await waitFor(() => {
            expect(workflowApi.listVersions).toHaveBeenLastCalledWith('wf-1', {
                page: 0,
                size: 10,
                includeBackups: false,
            });
        });
    });

    it('[Negative] displays error banner when versions or audits API fails', async () => {
        vi.mocked(workflowApi.listVersions).mockRejectedValueOnce(new Error('Versions 500'));
        vi.mocked(workflowAuditApi.getWorkflowAudits).mockRejectedValueOnce(new Error('Audits 500'));

        render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        await waitFor(() => {
            expect(screen.getByTestId('versions-error-banner')).toHaveTextContent('Versions 500');
        });

        fireEvent.click(screen.getByTestId('history-tab-audits'));

        await waitFor(() => {
            expect(screen.getByTestId('audits-error-banner')).toHaveTextContent('Audits 500');
        });
    });

    it('[Edge] displays audits-empty-state and clears selectedDetail when versions become empty', async () => {
        vi.mocked(workflowApi.listVersions)
            .mockResolvedValueOnce({
                content: VERSIONS,
                totalElements: 2,
                totalPages: 1,
                number: 0,
                size: 10,
            })
            .mockResolvedValueOnce({
                content: [],
                totalElements: 0,
                totalPages: 0,
                number: 0,
                size: 10,
            });
        vi.mocked(workflowAuditApi.getWorkflowAudits).mockResolvedValueOnce({
            content: [],
            totalElements: 0,
            totalPages: 0,
            number: 0,
            size: 10,
        });

        render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        await waitFor(() => {
            expect(screen.getByTestId('version-diff-summary')).toBeInTheDocument();
        });

        fireEvent.click(screen.getByTestId('versions-include-backups-toggle'));

        await waitFor(() => {
            expect(screen.getByTestId('versions-empty-state')).toBeInTheDocument();
        });
        expect(screen.queryByTestId('version-diff-summary')).not.toBeInTheDocument();

        fireEvent.click(screen.getByTestId('history-tab-audits'));

        await waitFor(() => {
            expect(screen.getByTestId('audits-empty-state')).toBeInTheDocument();
        });
    });

    it('[Edge] resets pagination, filter, expanded audit diffs, and selected version when workflowId changes', async () => {
        vi.mocked(workflowApi.listVersions).mockResolvedValue({
            content: VERSIONS,
            totalElements: 25,
            totalPages: 3,
            number: 0,
            size: 10,
        });

        const { rerender } = render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        await waitFor(() => {
            expect(screen.getByTestId('version-row-2')).toBeInTheDocument();
        });
        fireEvent.click(screen.getByTestId('versions-pagination-next'));
        await waitFor(() => {
            expect(workflowApi.listVersions).toHaveBeenLastCalledWith('wf-1', {
                page: 1,
                size: 10,
                includeBackups: true,
            });
        });

        fireEvent.click(screen.getByTestId('history-tab-audits'));
        await waitFor(() => {
            expect(screen.getByTestId('audit-row-audit-1')).toBeInTheDocument();
        });
        fireEvent.click(screen.getByTestId('audit-diff-toggle-audit-1'));
        expect(screen.getByTestId('audit-diff-panel-audit-1')).toBeInTheDocument();
        fireEvent.change(screen.getByTestId('audit-action-filter'), {
            target: { value: 'PUBLISHED' },
        });

        rerender(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-2"
                currentDraft={{ ...CURRENT_DRAFT, id: 'wf-2' }}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        await waitFor(() => {
            expect(workflowAuditApi.getWorkflowAudits).toHaveBeenLastCalledWith('wf-2', {
                page: 0,
                size: 10,
            });
        });
        expect(screen.getByTestId('audit-action-filter')).toHaveValue('');
        expect(screen.queryByTestId('audit-diff-panel-audit-1')).not.toBeInTheDocument();

        fireEvent.click(screen.getByTestId('history-tab-versions'));
        await waitFor(() => {
            expect(workflowApi.listVersions).toHaveBeenLastCalledWith('wf-2', {
                page: 0,
                size: 10,
                includeBackups: true,
            });
        });
    });

    it('[Negative] displays detail error banner when getVersion snapshot fetch fails', async () => {
        vi.mocked(workflowApi.getVersion).mockRejectedValueOnce(new Error('Snapshot corrupt'));

        render(
            <VersionHistoryDrawer
                open={true}
                onOpenChange={vi.fn()}
                workflowId="wf-1"
                currentDraft={CURRENT_DRAFT}
                isDirty={false}
                onRequestRestore={vi.fn()}
            />,
        );

        await waitFor(() => {
            expect(screen.getByTestId('version-detail-error-banner')).toHaveTextContent(
                'Snapshot corrupt',
            );
        });
    });
});
