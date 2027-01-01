import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { executionApi } from '@/api/executionApi';
import LandingPage from '../LandingPage';

vi.mock('@/layouts/PageHeader', () => ({ PageHeader: () => <header>Overview</header> }));
vi.mock('@/api/executionApi', () => ({ executionApi: { getPage: vi.fn(), getAll: vi.fn(), getById: vi.fn() } }));
afterEach(cleanup);

describe('Organization overview', () => {
    it('offers operational navigation without loading execution entities or implying live metrics', () => {
        render(<MemoryRouter><LandingPage /></MemoryRouter>);
        expect(screen.getByRole('heading', { name: 'Organization overview' })).toBeVisible();
        const operations = screen.getByRole('region', { name: 'Execution operations' });
        expect(within(operations).getByRole('link', { name: 'Open execution history' })).toHaveAttribute('href', '/executions');
        const actions = screen.getByRole('navigation', { name: 'Quick actions' });
        expect(within(actions).getByRole('link', { name: /Workflows/ })).toHaveAttribute('href', '/workflows');
        expect(within(actions).getByRole('link', { name: /Audits/ })).toHaveAttribute('href', '/audits');
        expect(within(actions).getByRole('link', { name: /Settings/ })).toHaveAttribute('href', '/settings');
        expect(executionApi.getPage).not.toHaveBeenCalled();
        expect(executionApi.getAll).not.toHaveBeenCalled();
        expect(executionApi.getById).not.toHaveBeenCalled();
        expect(screen.queryByRole('meter')).not.toBeInTheDocument();
    });

    it('supports keyboard navigation into the actual execution history route', async () => {
        render(<MemoryRouter><Routes>
            <Route path="/" element={<LandingPage />} />
            <Route path="/executions" element={<h1>Executions</h1>} />
        </Routes></MemoryRouter>);
        const user = userEvent.setup();
        await user.tab();
        expect(screen.getByRole('link', { name: 'Open execution history' })).toHaveFocus();
        await user.keyboard('{Enter}');
        expect(screen.getByRole('heading', { name: 'Executions' })).toBeVisible();
    });
});
