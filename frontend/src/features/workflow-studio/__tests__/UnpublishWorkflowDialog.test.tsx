// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, afterEach } from 'vitest';
import { render, screen, cleanup, fireEvent, waitFor } from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { UnpublishWorkflowDialog } from '@/features/workflow-studio/UnpublishWorkflowDialog';

describe('UnpublishWorkflowDialog', () => {
    afterEach(cleanup);

    it('[Happy] submits trimmed optional note when Unpublish is confirmed', async () => {
        const onConfirm = vi.fn().mockResolvedValue(undefined);
        render(
            <UnpublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="Sync Customers"
                publishedVersion={4}
                isUnpublishing={false}
                onConfirm={onConfirm}
            />,
        );

        expect(screen.getByTestId('unpublish-workflow-dialog')).toHaveTextContent('currently v4');

        fireEvent.change(screen.getByTestId('unpublish-note-input'), {
            target: { value: '  Pausing webhook ingestion  ' },
        });
        fireEvent.click(screen.getByTestId('unpublish-confirm-btn'));

        await waitFor(() => {
            expect(onConfirm).toHaveBeenCalledWith('Pausing webhook ingestion');
        });
    });

    it('[Happy] submits undefined when note is whitespace or omitted', async () => {
        const onConfirm = vi.fn().mockResolvedValue(undefined);
        render(
            <UnpublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="Sync Customers"
                publishedVersion={2}
                isUnpublishing={false}
                onConfirm={onConfirm}
            />,
        );

        fireEvent.change(screen.getByTestId('unpublish-note-input'), {
            target: { value: '   ' },
        });
        fireEvent.click(screen.getByTestId('unpublish-confirm-btn'));

        await waitFor(() => {
            expect(onConfirm).toHaveBeenCalledWith(undefined);
        });
    });

    it('[Edge] renders fallback workflow name and disables submit while unpublishing', () => {
        const onConfirm = vi.fn();
        render(
            <UnpublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="   "
                publishedVersion={null}
                isUnpublishing={true}
                onConfirm={onConfirm}
            />,
        );

        expect(screen.getByTestId('unpublish-workflow-dialog')).toHaveTextContent(
            'Untitled Workflow',
        );
        expect(screen.getByTestId('unpublish-note-input')).toBeDisabled();
        expect(screen.getByTestId('unpublish-confirm-btn')).toBeDisabled();
        expect(screen.getByTestId('unpublish-confirm-btn')).toHaveTextContent('Unpublishing...');
    });

    it('[Negative] blocks submission when note exceeds 500 characters and shows server error banner on failure', async () => {
        const onConfirm = vi.fn().mockRejectedValue(new Error('Cannot unpublish active workflow'));
        render(
            <UnpublishWorkflowDialog
                open={true}
                onOpenChange={vi.fn()}
                workflowName="Sync Customers"
                publishedVersion={1}
                isUnpublishing={false}
                onConfirm={onConfirm}
            />,
        );

        const noteInput = screen.getByTestId('unpublish-note-input');
        fireEvent.change(noteInput, { target: { value: 'a'.repeat(501) } });

        expect(screen.getByTestId('unpublish-note-error')).toBeVisible();
        expect(screen.getByTestId('unpublish-confirm-btn')).toBeDisabled();
        expect(onConfirm).not.toHaveBeenCalled();

        fireEvent.change(noteInput, { target: { value: 'Valid reason' } });
        fireEvent.click(screen.getByTestId('unpublish-confirm-btn'));

        await waitFor(() => {
            expect(screen.getByTestId('unpublish-dialog-error')).toHaveTextContent(
                'Cannot unpublish active workflow',
            );
        });
    });
});
