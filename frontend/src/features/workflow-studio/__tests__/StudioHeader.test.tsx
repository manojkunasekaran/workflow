// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, afterEach } from 'vitest';
import { render, screen, cleanup, fireEvent } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import { StudioHeader } from '@/features/workflow-studio/StudioHeader';

vi.mock('@/auth/authStore', () => ({
    isSignedIn: () => false,
    useAuthStore: (selector: (state: { me: null }) => unknown) => selector({ me: null }),
}));

vi.mock('@/features/workflow/components/ai-proposal/AiProposalValidationEntry', () => ({
    AiProposalValidationEntry: ({ workflowId, draftVersion }: { workflowId: string; draftVersion: number }) =>
        <span data-testid="proposal-validation-entry">{workflowId}:{draftVersion}</span>,
}));

function renderHeader(props: Partial<React.ComponentProps<typeof StudioHeader>> = {}) {
    return render(
        <MemoryRouter>
            <TooltipProvider>
                <StudioHeader
                    workflowId="wf-1"
                    workflowName="Invoice Sync"
                    onWorkflowNameChange={vi.fn()}
                    isDirty={false}
                    isSaving={false}
                    isRunning={false}
                    status="DRAFT"
                    publishedVersion={null}
                    hasUnpublishedChanges={false}
                    onSave={vi.fn()}
                    onPublish={vi.fn()}
                    onUnpublish={vi.fn()}
                    onOpenHistory={vi.fn()}
                    onRun={vi.fn()}
                    onBack={vi.fn()}
                    onAssignIntegration={vi.fn()}
                    {...props}
                />
            </TooltipProvider>
        </MemoryRouter>,
    );
}

describe('StudioHeader', () => {
    afterEach(cleanup);

    it('mounts proposal review only for an idle clean persisted never-published draft', () => {
        renderHeader({ proposalDraftVersion: 7 });
        expect(screen.getByTestId('proposal-validation-entry')).toHaveTextContent('wf-1:7');
        cleanup();
        for (const blocked of [
            { isDirty: true }, { isSaving: true }, { workflowId: null },
            { status: 'PUBLISHED' as const, publishedVersion: 2 },
        ]) {
            renderHeader({ proposalDraftVersion: 7, ...blocked });
            expect(screen.queryByTestId('proposal-validation-entry')).not.toBeInTheDocument();
            cleanup();
        }
    });

    it('[Happy] renders Draft status badge and enables History & Publish for saved draft', () => {
        const onPublish = vi.fn();
        const onOpenHistory = vi.fn();
        renderHeader({ onPublish, onOpenHistory });

        expect(screen.getByTestId('workflow-status-badge')).toHaveTextContent('Draft');
        expect(screen.queryByTestId('unpublished-changes-indicator')).not.toBeInTheDocument();

        const historyBtn = screen.getByTestId('version-history-btn');
        expect(historyBtn).not.toBeDisabled();
        fireEvent.click(historyBtn);
        expect(onOpenHistory).toHaveBeenCalledTimes(1);

        const publishBtn = screen.getByTestId('publish-workflow-btn');
        expect(publishBtn).not.toBeDisabled();
        fireEvent.click(publishBtn);
        expect(onPublish).toHaveBeenCalledTimes(1);
    });

    it('[Happy] renders Published v3 badge and disables Publish when clean with no unpublished changes', () => {
        renderHeader({
            status: 'PUBLISHED',
            publishedVersion: 3,
            hasUnpublishedChanges: false,
            isDirty: false,
        });

        expect(screen.getByTestId('workflow-status-badge')).toHaveTextContent('Published v3');
        expect(screen.queryByTestId('unpublished-changes-indicator')).not.toBeInTheDocument();
        expect(screen.getByTestId('publish-workflow-btn')).toBeDisabled();
    });

    it('[Happy] renders Unpublished changes indicator and Publish changes button when published draft differs', () => {
        renderHeader({
            status: 'PUBLISHED',
            publishedVersion: 3,
            hasUnpublishedChanges: true,
            isDirty: false,
        });

        expect(screen.getByTestId('workflow-status-badge')).toHaveTextContent('Published v3');
        expect(screen.getByTestId('unpublished-changes-indicator')).toHaveTextContent(
            'Unpublished changes',
        );
        expect(screen.getByTestId('publish-workflow-btn')).toHaveTextContent('Publish changes');
        expect(screen.getByTestId('publish-workflow-btn')).not.toBeDisabled();
    });

    it('[Edge] disables History button when workflow has not been saved yet', () => {
        renderHeader({
            workflowId: null,
            isDirty: true,
        });

        expect(screen.getByTestId('version-history-btn')).toBeDisabled();
        expect(screen.getByTestId('publish-workflow-btn')).not.toBeDisabled();
    });

    it('[Negative] disables Save, Publish, Run, and History while publishing is in progress', () => {
        renderHeader({
            isDirty: true,
            isPublishing: true,
        });

        expect(screen.getByTestId('save-workflow-btn')).toBeDisabled();
        expect(screen.getByTestId('publish-workflow-btn')).toBeDisabled();
        expect(screen.getByTestId('publish-workflow-btn')).toHaveTextContent('Publishing...');
        expect(screen.getByTestId('run-workflow-btn')).toBeDisabled();
        expect(screen.getByTestId('version-history-btn')).toBeDisabled();
    });

    it('[Edge] renders form submissions and execution link buttons when available and keeps all controls accessible on compact viewports', () => {
        const originalMatchMedia = window.matchMedia;
        window.matchMedia = vi.fn().mockImplementation((query: string) => ({
            matches: query === '(max-width: 639px)',
            media: query,
            onchange: null,
            addListener: vi.fn(),
            removeListener: vi.fn(),
            addEventListener: vi.fn(),
            removeEventListener: vi.fn(),
            dispatchEvent: vi.fn(),
        }));

        try {
            renderHeader({
                status: 'PUBLISHED',
                publishedVersion: 2,
                hasUnpublishedChanges: true,
                isDirty: true,
                showFormSubmissions: true,
                onOpenFormSubmissions: vi.fn(),
                lastExecutionId: 'exec-42',
            });

            expect(screen.getByTestId('workflow-name-input')).toBeInTheDocument();
            expect(screen.getByTestId('workflow-status-badge')).toHaveTextContent('Published v2');
            expect(screen.getByTestId('unpublished-changes-indicator')).toBeInTheDocument();
            expect(screen.getByTestId('unsaved-badge')).toBeInTheDocument();
            expect(screen.getByTestId('form-submissions-btn')).toBeInTheDocument();
            expect(screen.getByTestId('view-execution-link')).toHaveAttribute(
                'href',
                '/executions/exec-42',
            );
            expect(screen.getByTestId('studio-more-actions-btn')).toBeInTheDocument();
        } finally {
            window.matchMedia = originalMatchMedia;
        }
    });

    it('[Negative] disables Save, Publish, Run, History, and suppresses unpublish menu item clicks across all busy flags', async () => {
        const user = userEvent.setup();
        const busyFlags = [
            { isSaving: true },
            { isRunning: true },
            { isPublishing: true },
            { isUnpublishing: true },
            { isRestoring: true },
        ] as const;

        for (const flag of busyFlags) {
            const onUnpublish = vi.fn();
            renderHeader({
                status: 'PUBLISHED',
                publishedVersion: 2,
                hasUnpublishedChanges: true,
                isDirty: true,
                onUnpublish,
                ...flag,
            });

            expect(screen.getByTestId('save-workflow-btn')).toBeDisabled();
            expect(screen.getByTestId('publish-workflow-btn')).toBeDisabled();
            expect(screen.getByTestId('run-workflow-btn')).toBeDisabled();
            expect(screen.getByTestId('version-history-btn')).toBeDisabled();

            await user.click(screen.getByTestId('studio-more-actions-btn'));
            const unpublishItem = await screen.findByTestId('unpublish-workflow-menu-item');
            expect(unpublishItem).toHaveAttribute('aria-disabled', 'true');
            expect(unpublishItem).toHaveAttribute('data-disabled');

            await user.click(unpublishItem);
            expect(onUnpublish).not.toHaveBeenCalled();
            cleanup();
        }
    });

    it('[Happy] invokes onUnpublish when unpublish menu item is selected while idle', async () => {
        const user = userEvent.setup();
        const onUnpublish = vi.fn();
        renderHeader({
            status: 'PUBLISHED',
            publishedVersion: 2,
            hasUnpublishedChanges: false,
            isDirty: false,
            onUnpublish,
        });

        await user.click(screen.getByTestId('studio-more-actions-btn'));
        const unpublishItem = await screen.findByTestId('unpublish-workflow-menu-item');
        await user.click(unpublishItem);
        expect(onUnpublish).toHaveBeenCalledTimes(1);
    });
});
