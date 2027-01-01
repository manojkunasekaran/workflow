import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState, type ComponentProps } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { connectorApi, type ConnectorManifest } from '@/api/connectorApi';
import { TooltipProvider } from '@/components/ui/tooltip';
import { STUDIO_TASK_DRAG_MIME } from '@/features/workflow-studio/constants/studioDrag';
import { StudioTaskCatalog } from '../StudioTaskCatalog';
import { TASK_PALETTE } from '../constants/taskPalette';

vi.mock('@/api/connectorApi', async importOriginal => {
    const actual = await importOriginal<typeof import('@/api/connectorApi')>();
    return { ...actual, connectorApi: { ...actual.connectorApi, list: vi.fn() } };
});

const httpTaskName = TASK_PALETTE.find(task => task.type === 'HTTP_TASK')!.label;
const joinTaskName = TASK_PALETTE.find(task => task.type === 'JOIN')!.label;

const app: ConnectorManifest = {
    connectorId: 'test-app', displayName: 'Test App', icon: '', category: 'Test',
    baseUrl: 'https://example.test', authType: 'NONE', actions: [], taskType: 'CONNECTOR_TASK',
};
const renderCatalog = (props: Partial<ComponentProps<typeof StudioTaskCatalog>> = {}) => render(
    <TooltipProvider><StudioTaskCatalog open onOpenChange={vi.fn()} {...props} /></TooltipProvider>,
);
beforeEach(() => {
    vi.resetAllMocks();
    vi.mocked(connectorApi.list).mockResolvedValue([app]);
});
afterEach(cleanup);

describe('StudioTaskCatalog', () => {
    it('K-027: filters task list based on search input', async () => {
        vi.mocked(connectorApi.list).mockResolvedValueOnce([]);
        renderCatalog();
        const listItems = screen.getAllByRole('listitem');
        expect(listItems.length).toBeGreaterThan(0);
        const waitTaskName = TASK_PALETTE.find(task => task.type === 'WAIT')?.label || 'Wait';
        fireEvent.change(screen.getByTestId('task-catalog-search'), { target: { value: waitTaskName } });
        const filteredItems = screen.getAllByRole('listitem');
        expect(filteredItems.length).toBeLessThan(listItems.length);
        expect(filteredItems[0]).toHaveTextContent(waitTaskName);
    });

    it('opens from the catalog tab, focuses labelled search, and restores keyboard focus on Escape', async () => {
        function Harness() {
            const [open, setOpen] = useState(false);
            return <TooltipProvider><StudioTaskCatalog open={open} onOpenChange={setOpen} /></TooltipProvider>;
        }
        render(<Harness />);
        const user = userEvent.setup();
        const opener = screen.getByRole('button', { name: 'Open task catalog' });
        await user.click(opener);
        const panel = screen.getByRole('complementary', { name: 'Task catalog' });
        expect(panel).toHaveClass('bg-card', 'text-card-foreground');
        const search = within(panel).getByRole('searchbox', { name: 'Search tasks' });
        expect(search).toHaveFocus();
        await user.keyboard('{Escape}');
        expect(screen.queryByRole('complementary', { name: 'Task catalog' })).not.toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Open task catalog' })).toHaveFocus();
    });

    it('offers genuine native keyboard add buttons for wired selection and preserves connector payload', async () => {
        const select = vi.fn();
        renderCatalog({ onSelectType: select });
        const user = userEvent.setup();
        const builtIn = screen.getByRole('button', { name: httpTaskName });
        builtIn.focus();
        await user.keyboard('{Enter}');
        expect(select).toHaveBeenCalledExactlyOnceWith('HTTP_TASK', true);
        const connector = await screen.findByRole('button', { name: 'Test App' });
        connector.focus();
        await user.keyboard(' ');
        expect(select).toHaveBeenCalledTimes(2);
        expect(JSON.parse(select.mock.calls[1][0])).toEqual({
            type: 'CONNECTOR_TASK', connectorId: 'test-app', connectorName: 'Test App', connectorIcon: '',
        });
        expect(select.mock.calls[1][1]).toBe(true);
        await user.click(builtIn);
        expect(select).toHaveBeenLastCalledWith('HTTP_TASK', false);
    });

    it('browse rows preserve the canvas drag payload without advertising a fake button action', async () => {
        renderCatalog();
        expect(screen.queryByRole('button', { name: httpTaskName })).not.toBeInTheDocument();
        expect(screen.getByText(/use an Add task control/)).toBeVisible();
        const builtIn = screen.getByTestId('catalog-item-HTTP_TASK');
        const drag = { setData: vi.fn(), effectAllowed: '' };
        fireEvent.dragStart(builtIn, { dataTransfer: drag });
        expect(drag.setData).toHaveBeenCalledExactlyOnceWith(STUDIO_TASK_DRAG_MIME, 'HTTP_TASK');
        const connector = await screen.findByTestId('catalog-item-connector-test-app');
        expect(connector).toHaveAttribute('draggable', 'true');
        fireEvent.dragStart(connector, { dataTransfer: drag });
        expect(JSON.parse(drag.setData.mock.calls[1][1])).toMatchObject({ type: 'CONNECTOR_TASK', connectorId: 'test-app' });
    });

    it('filters by allowed task types and reports no results even when hidden apps match', async () => {
        renderCatalog({ allowedTypes: ['JOIN'], onSelectType: vi.fn() });
        expect(screen.getByRole('button', { name: joinTaskName })).toBeVisible();
        expect(screen.queryByRole('button', { name: httpTaskName })).not.toBeInTheDocument();
        await userEvent.type(screen.getByRole('searchbox', { name: 'Search tasks' }), 'Test App');
        expect(screen.getByRole('status')).toHaveTextContent('No matching task types for this connection');
        expect(screen.queryByRole('region', { name: 'App tasks' })).not.toBeInTheDocument();
    });

    it('reports loading and fixed errors, retries app reads and keeps built-in tasks available', async () => {
        let reject!: (reason?: unknown) => void;
        vi.mocked(connectorApi.list).mockReturnValueOnce(new Promise((_resolve, fail) => { reject = fail; }))
            .mockResolvedValueOnce([app]);
        renderCatalog({ onSelectType: vi.fn() });
        expect(screen.getByRole('status')).toHaveTextContent('Loading apps');
        expect(screen.getByRole('button', { name: httpTaskName })).toBeEnabled();
        await act(async () => reject(new Error('private diagnostics')));
        const error = await screen.findByRole('alert');
        expect(error).toHaveTextContent('Apps unavailable');
        expect(screen.queryByText('private diagnostics')).not.toBeInTheDocument();
        const retry = within(error).getByRole('button', { name: 'Retry' });
        const close = screen.getByRole('button', { name: 'Close task catalog' });
        const user = userEvent.setup();
        retry.focus();
        await user.keyboard('{Enter}');
        expect(close).toHaveFocus();
        await user.tab();
        expect(screen.getByRole('searchbox', { name: 'Search tasks' })).toHaveFocus();
        expect(await screen.findByRole('button', { name: 'Test App' })).toBeVisible();
        expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    });

    it('does not allow disabled rows to add or drag', async () => {
        const select = vi.fn();
        renderCatalog({ disabled: true, onSelectType: select });
        const task = screen.getByRole('button', { name: httpTaskName });
        expect(task).toBeDisabled();
        expect(task).toHaveAttribute('draggable', 'false');
        expect(screen.getByRole('searchbox', { name: 'Search tasks' })).toBeDisabled();
        await userEvent.click(task);
        expect(select).not.toHaveBeenCalled();
    });
});
