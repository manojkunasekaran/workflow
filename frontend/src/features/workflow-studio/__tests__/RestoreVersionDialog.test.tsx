// Should read the rules before creating/updating the test files
import { useState } from 'react';
import { describe, it, expect, vi, afterEach } from 'vitest';
import { render, screen, cleanup, fireEvent, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import type { RestoreWorkflowVersionResponse, WorkflowVersionSummary } from '@/types/api';
import { RestoreVersionDialog } from '@/features/workflow-studio/RestoreVersionDialog';

const SAMPLE_VERSION: WorkflowVersionSummary = {
    id: 'ver-2',
    workflowDefinitionId: 'wf-1',
    version: 2,
    snapshotType: 'PUBLISHED',
    name: 'Order Flow',
    taskCount: 3,
    triggerType: 'WEBHOOK',
    publishedAt: '2026-12-24T10:00:00Z',
    publishedByEmail: 'admin@example.com',
};

describe('RestoreVersionDialog', () => {
    afterEach(cleanup);

    it('[Happy] defaults to Restore to Draft (publish: false) and submits trimmed note', async () => {
        const onConfirmRestore = vi.fn().mockResolvedValue({
            workflow: { id: 'wf-1', name: 'Order Flow', tasks: [] },
            restoredFromVersion: 2,
            published: false,
        });

        render(
            <RestoreVersionDialog
                open={true}
                onOpenChange={vi.fn()}
                version={SAMPLE_VERSION}
                currentPublishedVersion={3}
                isDirty={false}
                onConfirmRestore={onConfirmRestore}
            />,
        );

        expect(screen.getByTestId('restore-mode-draft')).toHaveAttribute('aria-checked', 'true');
        expect(screen.getByTestId('restore-mode-publish')).toHaveAttribute('aria-checked', 'false');
        expect(screen.queryByTestId('restore-dirty-warning')).not.toBeInTheDocument();

        fireEvent.change(screen.getByTestId('restore-change-note-input'), {
            target: { value: '  Testing draft restore  ' },
        });
        fireEvent.click(screen.getByTestId('restore-confirm-btn'));

        await waitFor(() => {
            expect(onConfirmRestore).toHaveBeenCalledWith(2, {
                publish: false,
                changeNote: 'Testing draft restore',
            });
        });
    });

    it('[Happy] submits publish: true when Restore & Publish immediately is selected', async () => {
        const onConfirmRestore = vi.fn().mockResolvedValue({
            workflow: { id: 'wf-1', name: 'Order Flow', tasks: [] },
            restoredFromVersion: 2,
            published: true,
        });

        render(
            <RestoreVersionDialog
                open={true}
                onOpenChange={vi.fn()}
                version={SAMPLE_VERSION}
                currentPublishedVersion={3}
                isDirty={false}
                onConfirmRestore={onConfirmRestore}
            />,
        );

        fireEvent.click(screen.getByTestId('restore-mode-publish'));
        expect(screen.getByTestId('restore-mode-publish')).toHaveAttribute('aria-checked', 'true');
        expect(screen.getByTestId('restore-confirm-btn')).toHaveTextContent('Restore & Publish');

        fireEvent.click(screen.getByTestId('restore-confirm-btn'));

        await waitFor(() => {
            expect(onConfirmRestore).toHaveBeenCalledWith(2, {
                publish: true,
            });
        });
    });

    it('[Edge] displays dirty canvas warning when isDirty is true', () => {
        render(
            <RestoreVersionDialog
                open={true}
                onOpenChange={vi.fn()}
                version={SAMPLE_VERSION}
                currentPublishedVersion={3}
                isDirty={true}
                onConfirmRestore={vi.fn()}
            />,
        );

        expect(screen.getByTestId('restore-dirty-warning')).toHaveTextContent(
            'Unsaved local edits in the studio will be replaced',
        );
    });

    it('[Negative] rejects >500 character note and displays server error banner on failure', async () => {
        const onConfirmRestore = vi.fn().mockRejectedValue(new Error('Restore rejected'));
        render(
            <RestoreVersionDialog
                open={true}
                onOpenChange={vi.fn()}
                version={SAMPLE_VERSION}
                currentPublishedVersion={3}
                isDirty={false}
                onConfirmRestore={onConfirmRestore}
            />,
        );

        const input = screen.getByTestId('restore-change-note-input');
        fireEvent.change(input, { target: { value: 'x'.repeat(501) } });
        expect(screen.getByTestId('restore-change-note-error')).toBeVisible();
        expect(screen.getByTestId('restore-confirm-btn')).toBeDisabled();

        fireEvent.change(input, { target: { value: 'Valid note' } });
        fireEvent.click(screen.getByTestId('restore-confirm-btn'));

        await waitFor(() => {
            expect(screen.getByTestId('restore-dialog-error')).toHaveTextContent(
                'Restore rejected',
            );
        });
    });

    it('[Negative] prevents Escape dismissal while restore is in-flight so server errors are not swallowed', async () => {
        const user = userEvent.setup();
        let rejectRestore!: (err: Error) => void;
        const onConfirmRestore = vi.fn(
            () =>
                new Promise<RestoreWorkflowVersionResponse>((_resolve, reject) => {
                    rejectRestore = reject;
                }),
        );

        function ControlledRestoreHarness() {
            const [open, setOpen] = useState(true);
            return (
                <RestoreVersionDialog
                    open={open}
                    onOpenChange={setOpen}
                    version={SAMPLE_VERSION}
                    currentPublishedVersion={3}
                    isDirty={false}
                    onConfirmRestore={onConfirmRestore}
                />
            );
        }

        render(<ControlledRestoreHarness />);

        await user.click(screen.getByTestId('restore-confirm-btn'));
        expect(screen.getByTestId('restore-confirm-btn')).toBeDisabled();
        expect(screen.getByTestId('restore-mode-draft')).toBeDisabled();
        expect(screen.getByTestId('restore-mode-publish')).toBeDisabled();

        await user.keyboard('{Escape}');
        expect(screen.getByTestId('restore-version-dialog')).toBeVisible();

        rejectRestore(new Error('Restore 500 error that must not be swallowed'));

        await waitFor(() => {
            expect(screen.getByTestId('restore-dialog-error')).toHaveTextContent(
                'Restore 500 error that must not be swallowed',
            );
        });
        expect(screen.getByTestId('restore-version-dialog')).toBeVisible();
    });
});
