import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/auth/authStore';
import { integrationApi } from '@/api/integrationApi';
import type { IntegrationInsightsRetryResponse, UseCaseInsightsDetail } from '@/types/api';
import { downloadBlob } from '@/features/integrations/lib/downloadBlob';
import { UseCaseInsightsSheet } from '../UseCaseInsightsSheet';

vi.mock('@/api/integrationApi', () => ({
    integrationApi: {
        getUseCaseInsights: vi.fn(),
        exportUseCaseInsightsCsv: vi.fn(),
        retryFailedExecutions: vi.fn(),
    },
}));
vi.mock('@/features/integrations/lib/downloadBlob', () => ({ downloadBlob: vi.fn() }));
// The actual sheet and action controls remain mounted. Isolate the nested
// confirmation dialog primitive so we can explicitly invoke the confirm action.
vi.mock('@/components/ui/confirm-dialog', () => ({
    ConfirmDialog: ({ open, onConfirm, isConfirming }: {
        open: boolean; onConfirm: () => Promise<void>; isConfirming: boolean;
    }) => open ? <button data-testid="confirm-retry" disabled={isConfirming}
        onClick={() => void onConfirm()}>Confirm retry</button> : null,
}));

function deferred<T>() {
    let resolve!: (value: T) => void;
    const promise = new Promise<T>((success) => { resolve = success; });
    return { promise, resolve };
}

function setScope(org: string) {
    useAuthStore.getState().applyMe({
        userId: 'actor', activeOrganizationId: org, platformAdmin: false, signInRequired: true,
        organizations: [{ id: org, name: org, role: 'ORGANIZATION_ADMIN' }],
    });
}

function detail(workflowDefinitionId: string, title: string): UseCaseInsightsDetail {
    return {
        integrationId: 'integration', workflowDefinitionId, useCaseTitle: title,
        totalRuns: 2, completedRuns: 1, failedRuns: 1, inProgressRuns: 0,
        recentExecutions: [],
    };
}

function sheet(workflowDefinitionId: string, open = true, onRefresh = vi.fn()) {
    return <MemoryRouter><UseCaseInsightsSheet integrationId="integration"
        workflowDefinitionId={workflowDefinitionId} open={open} onOpenChange={() => {}}
        onIntegrationInsightsRefresh={onRefresh} /></MemoryRouter>;
}

describe('use case insights identity and action lifecycle', () => {
    beforeEach(() => {
        vi.resetAllMocks();
        setScope('org-one');
    });
    afterEach(() => {
        cleanup();
        useAuthStore.setState({ me: null, hydrated: false });
    });

    it('ignores a late result after changing the selected use case', async () => {
        const old = deferred<UseCaseInsightsDetail>();
        const next = deferred<UseCaseInsightsDetail>();
        vi.mocked(integrationApi.getUseCaseInsights)
            .mockReturnValueOnce(old.promise).mockReturnValueOnce(next.promise);
        const view = render(sheet('first'));
        view.rerender(sheet('second'));
        expect(screen.getByRole('status', { name: 'Loading use case insights' })).toBeInTheDocument();
        expect(screen.getByTestId('use-case-insights-export')).toBeDisabled();
        await act(async () => next.resolve(detail('second', 'Second use case')));
        await act(async () => old.resolve(detail('first', 'First use case')));
        expect(screen.getByRole('heading', { name: 'Second use case' })).toBeInTheDocument();
        expect(screen.queryByText('First use case')).not.toBeInTheDocument();
    });

    it('suppresses an obsolete CSV download after an organization switch', async () => {
        const oldExport = deferred<{ blob: Blob; filename: string }>();
        const next = deferred<UseCaseInsightsDetail>();
        vi.mocked(integrationApi.getUseCaseInsights)
            .mockResolvedValueOnce(detail('first', 'Old organization data')).mockReturnValueOnce(next.promise);
        vi.mocked(integrationApi.exportUseCaseInsightsCsv).mockReturnValueOnce(oldExport.promise);
        render(sheet('first'));
        await screen.findByRole('heading', { name: 'Old organization data' });
        fireEvent.click(screen.getByTestId('use-case-insights-export'));
        expect(integrationApi.exportUseCaseInsightsCsv).toHaveBeenCalledWith('integration', 'first');
        act(() => setScope('org-two'));
        expect(screen.queryByText('Old organization data')).not.toBeInTheDocument();
        expect(screen.getByTestId('use-case-insights-export')).toBeDisabled();
        await act(async () => next.resolve(detail('first', 'New organization data')));
        await act(async () => oldExport.resolve({ blob: new Blob(['private']), filename: 'old.csv' }));
        expect(downloadBlob).not.toHaveBeenCalled();
        expect(screen.queryByTestId('use-case-insights-action-message')).not.toBeInTheDocument();
        expect(screen.getByRole('heading', { name: 'New organization data' })).toBeInTheDocument();
    });

    it('refuses a mismatched detail projection instead of enabling its actions', async () => {
        vi.mocked(integrationApi.getUseCaseInsights).mockResolvedValue(detail('foreign', 'Unrelated case'));
        render(sheet('first'));
        expect(await screen.findByRole('alert')).toHaveTextContent("We couldn't load use case insights");
        expect(screen.queryByText('Unrelated case')).not.toBeInTheDocument();
        expect(screen.getByTestId('use-case-insights-export')).toBeDisabled();
        expect(screen.getByTestId('use-case-insights-retry-failed')).toBeDisabled();
    });

    it.each(['first', '__proto__', 'constructor'])('holds the retry lock across close/reopen for scope %s and refreshes before another retry', async (workflowId) => {
        const pending = deferred<IntegrationInsightsRetryResponse>();
        const refreshed = deferred<UseCaseInsightsDetail>();
        const onRefresh = vi.fn();
        vi.mocked(integrationApi.getUseCaseInsights)
            .mockResolvedValueOnce(detail(workflowId, 'First view'))
            .mockResolvedValueOnce(detail(workflowId, 'Reopened view'))
            .mockReturnValueOnce(refreshed.promise);
        vi.mocked(integrationApi.retryFailedExecutions).mockReturnValueOnce(pending.promise);
        const view = render(sheet(workflowId, true, onRefresh));
        await screen.findByRole('heading', { name: 'First view' });
        fireEvent.click(screen.getByTestId('use-case-insights-retry-failed'));
        fireEvent.click(screen.getByTestId('confirm-retry'));
        expect(integrationApi.retryFailedExecutions).toHaveBeenCalledWith('integration', workflowId);
        expect(screen.getByTestId('confirm-retry')).toBeDisabled();
        view.rerender(sheet(workflowId, false, onRefresh));
        view.rerender(sheet(workflowId, true, onRefresh));
        await screen.findByRole('heading', { name: 'Reopened view' });
        expect(screen.getByTestId('use-case-insights-retry-failed')).toBeDisabled();
        fireEvent.click(screen.getByTestId('use-case-insights-retry-failed'));
        expect(integrationApi.retryFailedExecutions).toHaveBeenCalledTimes(1);
        await act(async () => pending.resolve({
            integrationId: 'integration', eligibleFailedExecutions: 1, batchLimit: 50,
            selectedForRetry: 1, queuedCount: 1, triggerFailureCount: 0,
            batchLimitApplied: false, results: [],
        }));
        expect(screen.getByTestId('use-case-insights-retry-failed')).toBeDisabled();
        expect(screen.queryByText('Reopened view')).not.toBeInTheDocument();
        await act(async () => refreshed.resolve({ ...detail(workflowId, 'Fresh view'), failedRuns: 0 }));
        expect(screen.getByRole('heading', { name: 'Fresh view' })).toBeInTheDocument();
        expect(screen.getByTestId('use-case-insights-retry-failed')).toBeDisabled();
        expect(integrationApi.getUseCaseInsights).toHaveBeenCalledTimes(3);
        expect(integrationApi.retryFailedExecutions).toHaveBeenCalledTimes(1);
        expect(onRefresh).not.toHaveBeenCalled();
    });
});
