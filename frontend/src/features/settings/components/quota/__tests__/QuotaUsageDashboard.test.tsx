import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { QuotaUsageDashboard } from '../QuotaUsageDashboard';
import { largeQuotaFixture, quotaFixture } from './quotaFixtures';

afterEach(cleanup);

describe('QuotaUsageDashboard', () => {
    it('shows both authoritative pools, cap reduction, zero cap, named timezone and UTC reset', () => {
        render(<QuotaUsageDashboard state={{ status: 'available', snapshot: quotaFixture() }} />);
        const prod = screen.getByRole('region', { name: 'Production pool' });
        const productionDaily = within(prod).getByRole('region', { name: 'Daily' });
        expect(within(productionDaily).getByText('1,200')).toBeVisible();
        expect(within(productionDaily).getByText('1,000')).toBeVisible();
        expect(within(productionDaily).getByText('Above cap', { exact: true })).toBeVisible();
        expect(within(productionDaily).getByRole('meter', { name: 'Production daily quota utilization' })).toHaveAttribute('value', '100');
        expect(within(prod).getByText('Daily window has no remaining quota.')).toBeVisible();
        expect(within(productionDaily).getByText('2026-12-31T18:30:00Z')).toBeVisible();
        expect(screen.getByText('Asia/Kolkata')).toBeVisible();
        const testDaily = within(screen.getByRole('region', { name: 'Test pool' })).getByRole('region', { name: 'Daily' });
        expect(within(testDaily).queryByRole('meter')).not.toBeInTheDocument();
        expect(within(testDaily).getByText(/No new executions allowed by this cap/)).toBeVisible();
        expect(within(testDaily).getByText(/Earlier accepted executions remain counted/)).toBeVisible();
        expect(screen.getByText(/Current policy changes are tightening only/)).toBeVisible();
        expect(screen.getByText(/Editing is unavailable/)).toBeVisible();
        expect(screen.queryByRole('textbox')).not.toBeInTheDocument();
        expect(screen.queryByRole('button')).not.toBeInTheDocument();
    });

    it('renders the exact long counts and revision without scientific notation or precision loss', () => {
        render(<QuotaUsageDashboard state={{ status: 'available', snapshot: largeQuotaFixture() }} />);
        expect(screen.getByText('9,007,199,254,740,993')).toBeVisible();
        expect(screen.getByText('9,214,364,837,600,034,814')).toBeVisible();
        expect(screen.getAllByText('9,223,372,036,854,775,807').length).toBeGreaterThan(1);
    });

    it('removes previously rendered values on loading, denied, empty and unavailable states', () => {
        const onRefresh = vi.fn();
        const { rerender } = render(<QuotaUsageDashboard state={{ status: 'available', snapshot: quotaFixture() }} onRefresh={onRefresh} />);
        expect(screen.getByRole('region', { name: 'Production pool' })).toBeVisible();
        rerender(<QuotaUsageDashboard state={{ status: 'loading' }} onRefresh={onRefresh} />);
        expect(screen.getByRole('status')).toHaveTextContent('Loading quota snapshot');
        expect(screen.getByRole('button', { name: 'Refresh' })).toBeDisabled();
        expect(screen.queryByRole('region', { name: 'Production pool' })).not.toBeInTheDocument();
        rerender(<QuotaUsageDashboard state={{ status: 'denied' }} onRefresh={onRefresh} />);
        expect(screen.getByText('Permission required')).toBeVisible();
        expect(screen.queryByRole('button')).not.toBeInTheDocument();
        expect(screen.queryByText('42')).not.toBeInTheDocument();
        rerender(<QuotaUsageDashboard state={{ status: 'empty' }} onRefresh={onRefresh} />);
        expect(screen.getByText('No quota snapshot')).toBeVisible();
        expect(screen.queryByRole('meter')).not.toBeInTheDocument();
        rerender(<QuotaUsageDashboard state={{ status: 'unavailable' }} onRefresh={onRefresh} />);
        expect(screen.getByRole('alert')).toHaveTextContent('Quota snapshot unavailable');
        expect(screen.queryByRole('meter')).not.toBeInTheDocument();
    });

    it('fails closed for invalid snapshot and exposes only a generic retry action', async () => {
        const onRefresh = vi.fn();
        render(<QuotaUsageDashboard state={{ status: 'available', snapshot: { ...quotaFixture(), zone: '<img src=x>' } }} onRefresh={onRefresh} />);
        expect(screen.getByRole('alert')).toHaveTextContent('Current usage and limits could not be verified');
        expect(screen.queryByText('<img src=x>')).not.toBeInTheDocument();
        expect(screen.queryByText('1,200')).not.toBeInTheDocument();
        const user = userEvent.setup();
        await user.tab();
        expect(screen.getByRole('button', { name: 'Retry' })).toHaveFocus();
        await user.keyboard('{Enter}');
        expect(onRefresh).toHaveBeenCalledTimes(1);
    });

    it('uses keyboard refresh only through the supplied read callback', async () => {
        const onRefresh = vi.fn();
        render(<QuotaUsageDashboard state={{ status: 'available', snapshot: quotaFixture() }} onRefresh={onRefresh} />);
        const user = userEvent.setup();
        await user.tab();
        expect(screen.getByRole('button', { name: 'Refresh' })).toHaveFocus();
        await user.keyboard('{Enter}');
        expect(onRefresh).toHaveBeenCalledTimes(1);
        expect(screen.getByText('1,200')).toBeVisible();
    });
});
