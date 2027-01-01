// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, afterEach } from 'vitest';
import { render, screen, cleanup, fireEvent, waitFor } from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { PublishWorkflowDialog } from '@/features/workflow-studio/PublishWorkflowDialog';

describe('PublishWorkflowDialog', () => {
    afterEach(cleanup);

    it('[Happy] submits trimmed changeNote when Publish is confirmed', async () => {
        const onConfirm = vi.fn().mockResolvedValue(undefined);
        render(
            <PublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="Sync Customers"
                currentPublishedVersion={2}
                isDirty={false}
                hasWorkflowId={true}
                isPublishing={false}
                onConfirm={onConfirm}
            />,
        );

        expect(screen.queryByTestId('publish-save-first-notice')).not.toBeInTheDocument();

        const noteInput = screen.getByTestId('publish-change-note-input');
        fireEvent.change(noteInput, { target: { value: '  Added retry step  ' } });

        fireEvent.click(screen.getByTestId('publish-confirm-btn'));

        await waitFor(() => {
            expect(onConfirm).toHaveBeenCalledWith('Added retry step');
        });
    });

    it('[Edge] displays save-first notice when workflow has unsaved edits or no ID', () => {
        render(
            <PublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="New Flow"
                currentPublishedVersion={null}
                isDirty={true}
                hasWorkflowId={false}
                isPublishing={false}
                onConfirm={vi.fn()}
            />,
        );

        expect(screen.getByTestId('publish-save-first-notice')).toHaveTextContent(
            'Unsaved edits will be saved to Draft before publishing.',
        );
    });

    it('[Negative] blocks submission and shows validation error when changeNote exceeds 500 characters', () => {
        const onConfirm = vi.fn();
        render(
            <PublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="Sync Customers"
                currentPublishedVersion={1}
                isDirty={false}
                hasWorkflowId={true}
                isPublishing={false}
                onConfirm={onConfirm}
            />,
        );

        const noteInput = screen.getByTestId('publish-change-note-input');
        fireEvent.change(noteInput, { target: { value: 'a'.repeat(501) } });

        expect(screen.getByTestId('publish-change-note-error')).toBeVisible();
        expect(screen.getByTestId('publish-confirm-btn')).toBeDisabled();
        expect(onConfirm).not.toHaveBeenCalled();
    });

    it('[Negative] displays ErrorBanner when publish request fails', async () => {
        const onConfirm = vi.fn().mockRejectedValue(new Error('Webhook path collision'));
        render(
            <PublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="Sync Customers"
                currentPublishedVersion={1}
                isDirty={false}
                hasWorkflowId={true}
                isPublishing={false}
                onConfirm={onConfirm}
            />,
        );

        fireEvent.click(screen.getByTestId('publish-confirm-btn'));

        await waitFor(() => {
            expect(screen.getByTestId('publish-dialog-error')).toHaveTextContent(
                'Webhook path collision',
            );
        });
    });
});
