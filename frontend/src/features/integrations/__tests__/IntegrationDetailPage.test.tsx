import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/auth/authStore';
import { integrationApi } from '@/api/integrationApi';
import type { Integration, IntegrationInsights, IntegrationInsightsRetryResponse } from '@/types/api';
import { downloadBlob } from '@/features/integrations/lib/downloadBlob';
import IntegrationDetailPage from '../IntegrationDetailPage';

vi.mock('@/api/integrationApi', () => ({
    integrationApi: {
        getIntegration: vi.fn(), listUseCases: vi.fn(), getInsights: vi.fn(),
        exportInsightsCsv: vi.fn(), retryFailedExecutions: vi.fn(), publishIntegration: vi.fn(),
        deprecateIntegration: vi.fn(), removeUseCase: vi.fn(),
    },
}));
vi.mock('@/features/integrations/lib/downloadBlob', () => ({ downloadBlob: vi.fn() }));
vi.mock('@/organization/OrganizationBreadcrumbSwitcher', () => ({ OrganizationBreadcrumbSwitcher: () => null }));
vi.mock('../components/AddUseCaseDialog', () => ({ AddUseCaseDialog: () => null }));
vi.mock('../components/EditIntegrationDialog', () => ({ EditIntegrationDialog: () => null }));
vi.mock('../components/UseCaseInsightsSheet', () => ({ UseCaseInsightsSheet: () => null }));
vi.mock('@/components/ui/confirm-dialog', () => ({
    ConfirmDialog: ({ open, onConfirm, isConfirming, confirmLabel }: {
        open: boolean; onConfirm: () => Promise<void>; isConfirming: boolean; confirmLabel: string;
    }) => open ? <button disabled={isConfirming} onClick={() => void onConfirm()}>{confirmLabel}</button> : null,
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

function integration(id: string, name: string, org = 'org-one'): Integration {
    return {
        id, name, sourceConnectorId: 'source', destinationConnectorId: 'destination',
        scope: 'USER', status: 'DRAFT', organizationId: org, tags: [],
    };
}

function insights(integrationId: string, failedRuns = 2): IntegrationInsights {
    return {
        integrationId, totalRuns: failedRuns, failedRuns, completedRuns: 0, inProgressRuns: 0,
        useCaseCount: 0, useCases: [],
    };
}

function Navigation() {
    const navigate = useNavigate();
    return <>
        <button onClick={() => navigate('/integrations/first')}>First integration</button>
        <button onClick={() => navigate('/integrations/second')}>Second integration</button>
    </>;
}
function app() {
    return <MemoryRouter initialEntries={['/integrations/first']}>
        <Navigation /><Routes><Route path="/integrations/:id" element={<IntegrationDetailPage />} /></Routes>
    </MemoryRouter>;
}

describe('integration detail and insights identity', () => {
    beforeEach(() => {
        vi.resetAllMocks();
        setScope('org-one');
        vi.mocked(integrationApi.listUseCases).mockResolvedValue([]);
    });
    afterEach(() => {
        cleanup();
        useAuthStore.setState({ me: null, hydrated: false });
    });

    it('discards late old detail after navigating to a different integration', async () => {
        const old = deferred<Integration>();
        const next = deferred<Integration>();
        vi.mocked(integrationApi.getIntegration).mockReturnValueOnce(old.promise).mockReturnValueOnce(next.promise);
        render(app());
        fireEvent.click(screen.getByText('Second integration'));
        expect(screen.getByRole('status', { name: 'Loading integration details' })).toBeInTheDocument();
        await act(async () => next.resolve(integration('second', 'Current detail')));
        await act(async () => old.resolve(integration('first', 'Obsolete detail')));
        expect(screen.getAllByRole('heading', { name: 'Current detail' }).length).toBeGreaterThan(0);
        expect(screen.queryByText('Obsolete detail')).not.toBeInTheDocument();
        expect(integrationApi.getIntegration).toHaveBeenNthCalledWith(2, 'second');
    });

    it('clears old tenant metrics and does not download a late CSV into the new tenant', async () => {
        const oldExport = deferred<{ blob: Blob; filename: string }>();
        const nextDetails = deferred<Integration>();
        vi.mocked(integrationApi.getIntegration)
            .mockResolvedValueOnce(integration('first', 'Prior tenant')).mockReturnValueOnce(nextDetails.promise);
        vi.mocked(integrationApi.getInsights).mockResolvedValueOnce(insights('first'));
        vi.mocked(integrationApi.exportInsightsCsv).mockReturnValueOnce(oldExport.promise);
        render(app());
        await screen.findAllByRole('heading', { name: 'Prior tenant' });
        fireEvent.click(screen.getByTestId('integration-tab-insights'));
        await screen.findByTestId('integration-insights-panel');
        expect(screen.getByTestId('integration-insights-retry-failed')).toBeEnabled();
        fireEvent.click(screen.getByTestId('integration-insights-export'));
        expect(integrationApi.exportInsightsCsv).toHaveBeenCalledWith('first');
        act(() => setScope('org-two'));
        expect(screen.queryByText('Prior tenant')).not.toBeInTheDocument();
        expect(screen.queryByTestId('integration-insights-panel')).not.toBeInTheDocument();
        await act(async () => nextDetails.resolve(integration('first', 'New tenant', 'org-two')));
        await act(async () => oldExport.resolve({ blob: new Blob(['private data']), filename: 'old.csv' }));
        expect(downloadBlob).not.toHaveBeenCalled();
        expect(screen.queryByTestId('integration-insights-action-message')).not.toBeInTheDocument();
        expect(screen.getAllByRole('heading', { name: 'New tenant' }).length).toBeGreaterThan(0);
    });

    it('clears the parent action snapshot when refreshing; rejects a mismatched response', async () => {
        const refreshed = deferred<IntegrationInsights>();
        vi.mocked(integrationApi.getIntegration).mockResolvedValue(integration('first', 'Current'));
        vi.mocked(integrationApi.getInsights)
            .mockResolvedValueOnce(insights('first')).mockReturnValueOnce(refreshed.promise);
        render(app());
        await screen.findAllByRole('heading', { name: 'Current' });
        fireEvent.click(screen.getByTestId('integration-tab-insights'));
        await screen.findByTestId('integration-insights-panel');
        expect(screen.getByTestId('integration-insights-retry-failed')).toBeEnabled();
        fireEvent.click(screen.getByTestId('integration-insights-refresh'));
        expect(screen.getByTestId('integration-insights-export')).toBeDisabled();
        expect(screen.getByTestId('integration-insights-retry-failed')).toBeDisabled();
        await act(async () => refreshed.resolve(insights('foreign')));
        expect(screen.getByRole('alert')).toHaveTextContent("We couldn't load integration insights");
        expect(screen.getByTestId('integration-insights-retry-failed')).toBeDisabled();
        expect(screen.getByTestId('integration-insights-export')).toBeDisabled();
        expect(integrationApi.retryFailedExecutions).not.toHaveBeenCalled();
    });

    it('retains a retry lock across route changes and reloads before allowing further actions', async () => {
        const retry = deferred<IntegrationInsightsRetryResponse>();
        const finalDetails = deferred<Integration>();
        vi.mocked(integrationApi.getIntegration)
            .mockResolvedValueOnce(integration('first', 'Original'))
            .mockResolvedValueOnce(integration('second', 'Other'))
            .mockResolvedValueOnce(integration('first', 'Returned'))
            .mockReturnValueOnce(finalDetails.promise);
        vi.mocked(integrationApi.getInsights)
            .mockResolvedValueOnce(insights('first')).mockResolvedValueOnce(insights('first'));
        vi.mocked(integrationApi.retryFailedExecutions).mockReturnValueOnce(retry.promise);
        render(app());
        await screen.findAllByRole('heading', { name: 'Original' });
        fireEvent.click(screen.getByTestId('integration-tab-insights'));
        await screen.findByTestId('integration-insights-panel');
        fireEvent.click(screen.getByTestId('integration-insights-retry-failed'));
        fireEvent.click(screen.getByRole('button', { name: 'Yes, retry failed runs' }));
        expect(integrationApi.retryFailedExecutions).toHaveBeenCalledWith('first');
        fireEvent.click(screen.getByText('Second integration'));
        await screen.findAllByRole('heading', { name: 'Other' });
        fireEvent.click(screen.getByText('First integration'));
        await screen.findAllByRole('heading', { name: 'Returned' });
        fireEvent.click(screen.getByTestId('integration-tab-insights'));
        await screen.findByTestId('integration-insights-panel');
        expect(screen.getByTestId('integration-insights-retry-failed')).toBeDisabled();
        fireEvent.click(screen.getByTestId('integration-insights-retry-failed'));
        expect(integrationApi.retryFailedExecutions).toHaveBeenCalledTimes(1);
        await act(async () => retry.resolve({
            integrationId: 'first', eligibleFailedExecutions: 2, batchLimit: 50,
            selectedForRetry: 2, queuedCount: 2, triggerFailureCount: 0, batchLimitApplied: false, results: [],
        }));
        expect(screen.queryByTestId('integration-insights-action-message')).not.toBeInTheDocument();
        expect(screen.getByRole('status', { name: 'Loading integration details' })).toBeInTheDocument();
        await act(async () => finalDetails.resolve(integration('first', 'Fresh detail')));
        expect(screen.getAllByRole('heading', { name: 'Fresh detail' }).length).toBeGreaterThan(0);
        expect(integrationApi.getIntegration).toHaveBeenCalledTimes(4);
        expect(integrationApi.retryFailedExecutions).toHaveBeenCalledTimes(1);
    });
});
