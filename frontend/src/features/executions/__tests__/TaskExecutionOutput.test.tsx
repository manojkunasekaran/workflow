// Should read the rules before creating/updating the test files
import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { TaskExecutionOutput } from '../TaskExecutionOutput';

const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
function replaceClipboard(value: unknown) {
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value });
}

afterEach(() => {
    if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard);
    else Reflect.deleteProperty(navigator, 'clipboard');
});

describe('TaskExecutionOutput', () => {
    it('[Happy] keyboard disclosure and scroll region are reachable; copy announces success', async () => {
        const user = userEvent.setup();
        const writeText = vi.fn().mockResolvedValue(undefined);
        replaceClipboard({ writeText });
        render(<TaskExecutionOutput executionData={{ result: 'synthetic' }} />);
        const toggle = screen.getByRole('button', { name: 'Output data' });
        const region = screen.getByRole('region', { name: 'Task output data' });
        expect(toggle).toHaveAttribute('aria-expanded', 'true');
        expect(document.getElementById(toggle.getAttribute('aria-controls')!)).toContainElement(region);
        await user.tab();
        expect(toggle).toHaveFocus();
        await user.keyboard('{Enter}');
        expect(toggle).toHaveAttribute('aria-expanded', 'false');
        expect(region).not.toBeVisible();
        await user.keyboard(' ');
        expect(toggle).toHaveAttribute('aria-expanded', 'true');
        await user.tab();
        const copy = screen.getByRole('button', { name: 'Copy output' });
        expect(copy).toHaveFocus();
        await user.keyboard('{Enter}');
        expect(writeText).toHaveBeenCalledWith(JSON.stringify({ result: 'synthetic' }, null, 2));
        await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Output copied.'));
        await user.tab();
        expect(region).toHaveFocus();
    });

    it('[Negative] denied clipboard access displays a generic manual-copy message', async () => {
        const user = userEvent.setup();
        replaceClipboard({ writeText: vi.fn().mockRejectedValue(new Error('private browser detail')) });
        render(<TaskExecutionOutput executionData={['synthetic']} />);
        await user.click(screen.getByRole('button', { name: 'Copy output' }));
        await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Could not copy.'));
        expect(screen.queryByText('private browser detail')).not.toBeInTheDocument();
        expect(screen.getByRole('region')).toHaveTextContent('synthetic');
    });

    it('[Edge] missing clipboard is recoverable; zero is still displayed', async () => {
        const user = userEvent.setup();
        replaceClipboard(undefined);
        render(<TaskExecutionOutput executionData={0} />);
        expect(screen.getByRole('region')).toHaveTextContent('0');
        await user.click(screen.getByRole('button', { name: 'Copy output' }));
        await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Could not copy.'));
    });

    it('[Edge] a pending request cannot be repeated and a refreshed value does not show stale success', async () => {
        const user = userEvent.setup();
        let complete!: () => void;
        const writeText = vi.fn().mockReturnValue(new Promise<void>((resolve) => { complete = resolve; }));
        replaceClipboard({ writeText });
        const { rerender } = render(<TaskExecutionOutput executionData="first" />);
        const copy = screen.getByRole('button', { name: 'Copy output' });
        await user.click(copy);
        expect(copy).toHaveAttribute('aria-disabled', 'true');
        await user.click(copy);
        expect(writeText).toHaveBeenCalledTimes(1);
        rerender(<TaskExecutionOutput executionData="updated" />);
        complete();
        await waitFor(() => expect(copy).toHaveAttribute('aria-disabled', 'false'));
        expect(screen.getByRole('status')).not.toHaveTextContent('Output copied.');
        expect(screen.getByRole('region')).toHaveTextContent('updated');
    });

    it('[Edge] absent execution output does not render an empty disclosure', () => {
        render(<TaskExecutionOutput executionData={null} />);
        expect(screen.queryByRole('button')).not.toBeInTheDocument();
    });
});
