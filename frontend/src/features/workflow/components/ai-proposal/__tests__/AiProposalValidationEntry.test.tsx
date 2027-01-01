import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/auth/authStore';
import type { AuthMeResponse } from '@/api/authApi';
import { AiProposalValidationEntry } from '../AiProposalValidationEntry';
import { validateSuppliedProposal } from '../proposalValidationApi';
import type { ProposalPreviewState } from '../proposalPreview';

vi.mock('../proposalValidationApi', async importOriginal => ({
    ...await importOriginal<typeof import('../proposalValidationApi')>(),
    validateSuppliedProposal: vi.fn(),
}));

const projection = {
    schemaVersion: 1, trigger: 'MANUAL',
    tasks: [{ taskId: 'step_1', nextTaskId: null, type: 'WAIT', parameters: { duration: 1000 } }],
};

function actor(org = 'org-a', role = 'ORGANIZATION_ADMIN'): AuthMeResponse {
    return {
        userId: 'actor', platformAdmin: false, signInRequired: false, authMode: 'OAUTH',
        activeOrganizationId: org, organizations: [{ id: org, name: org, role }],
    };
}

function defer() {
    let resolve!: (value: ProposalPreviewState) => void;
    const promise = new Promise<ProposalPreviewState>(done => { resolve = done; });
    return { promise, resolve };
}

describe('supplied proposal validation entry', () => {
    beforeEach(() => {
        vi.resetAllMocks();
        useAuthStore.setState({ me: actor(), hydrated: true });
    });
    afterEach(() => {
        cleanup();
        useAuthStore.setState({ me: null, hydrated: false });
    });

    it('opens a truthful review-only entry, validates a local example and shows only the closed preview', async () => {
        vi.mocked(validateSuppliedProposal).mockResolvedValue({ status: 'available', projection });
        render(<AiProposalValidationEntry workflowId="wf-1" draftVersion={7} />);
        fireEvent.click(screen.getByRole('button', { name: 'Review supplied proposal' }));
        expect(screen.getByText(/does not generate a proposal/i)).toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Use local example' }));
        const supplied = (screen.getByLabelText('Paste proposal JSON') as HTMLTextAreaElement).value;
        expect(JSON.parse(supplied)).toEqual(projection);
        fireEvent.click(screen.getByRole('button', { name: 'Validate supplied proposal' }));
        expect(await screen.findByText('Ordered workflow steps')).toBeInTheDocument();
        expect(screen.getByText(/Duration: 1,000 ms/)).toBeInTheDocument();
        expect(screen.getByText('Supplied workflow proposal')).toBeInTheDocument();
        expect(validateSuppliedProposal).toHaveBeenCalledWith('wf-1', 7, supplied, expect.any(AbortSignal));
        expect(screen.queryByRole('button', { name: /publish|apply|run workflow/i })).not.toBeInTheDocument();
    });

    it('aborts old validation and discards preview and pasted data when organization changes', async () => {
        const old = defer();
        vi.mocked(validateSuppliedProposal).mockReturnValue(old.promise);
        render(<AiProposalValidationEntry workflowId="wf-1" draftVersion={7} />);
        fireEvent.click(screen.getByRole('button', { name: 'Review supplied proposal' }));
        fireEvent.change(screen.getByLabelText('Paste proposal JSON'), { target: { value: JSON.stringify(projection) } });
        fireEvent.click(screen.getByRole('button', { name: 'Validate supplied proposal' }));
        const signal = vi.mocked(validateSuppliedProposal).mock.calls[0][3];
        act(() => useAuthStore.setState({ me: actor('org-b') }));
        expect(signal.aborted).toBe(true);
        await act(async () => old.resolve({ status: 'available', projection }));
        expect(screen.queryByText('Ordered workflow steps')).not.toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Review supplied proposal' }));
        expect(screen.getByLabelText('Paste proposal JSON')).toHaveValue('');
        expect(screen.queryByText('Ordered workflow steps')).not.toBeInTheDocument();
    });

    it('hides the review entry for members, DEMO and platform operators', () => {
        useAuthStore.setState({ me: actor('org-a', 'MEMBER') });
        render(<AiProposalValidationEntry workflowId="wf-1" draftVersion={7} />);
        expect(screen.queryByRole('button', { name: 'Review supplied proposal' })).not.toBeInTheDocument();
        act(() => useAuthStore.setState({ me: { ...actor(), authMode: 'DEMO' } }));
        expect(screen.queryByRole('button', { name: 'Review supplied proposal' })).not.toBeInTheDocument();
        act(() => useAuthStore.setState({ me: { ...actor(), platformAdmin: true } }));
        expect(screen.queryByRole('button', { name: 'Review supplied proposal' })).not.toBeInTheDocument();
        expect(validateSuppliedProposal).not.toHaveBeenCalled();
    });

    it('does not preserve a successful preview after editing input and blocks oversized UTF-8', async () => {
        vi.mocked(validateSuppliedProposal).mockResolvedValue({ status: 'available', projection });
        render(<AiProposalValidationEntry workflowId="wf-1" draftVersion={7} />);
        fireEvent.click(screen.getByRole('button', { name: 'Review supplied proposal' }));
        fireEvent.click(screen.getByRole('button', { name: 'Use local example' }));
        fireEvent.click(screen.getByRole('button', { name: 'Validate supplied proposal' }));
        expect(await screen.findByText('Ordered workflow steps')).toBeInTheDocument();
        fireEvent.change(screen.getByLabelText('Paste proposal JSON'), { target: { value: 'é'.repeat(4097) } });
        expect(screen.queryByText('Ordered workflow steps')).not.toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Validate supplied proposal' })).toBeDisabled();
        expect(screen.getByRole('alert')).toHaveTextContent('Proposal exceeds the byte limit.');
        await waitFor(() => expect(validateSuppliedProposal).toHaveBeenCalledTimes(1));
    });
});
