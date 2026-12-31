import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import { AiProposalReview } from '../AiProposalReview';

afterEach(cleanup);
const projection = { schemaVersion: 1, trigger: 'MANUAL', tasks: [
    { taskId: 'step_1', nextTaskId: 'step_2', type: 'WAIT', parameters: { duration: 1500 } },
    { taskId: 'step_2', nextTaskId: null, type: 'DATA_TRANSFORM', parameters: { operation: 'ARRAY_FLATTEN' } },
] };
describe('AI proposal review', () => {
    it('renders ordered steps, missing configuration and no save or apply action', async () => {
        render(<AiProposalReview state={{ status: 'available', projection }} />);
        expect(screen.getAllByRole('listitem')).toHaveLength(2);
        expect(screen.getByText('Human input required')).toBeVisible();
        expect(screen.getByText('1.5 s')).toBeVisible();
        expect(screen.queryByRole('button')).not.toBeInTheDocument();
        const user = userEvent.setup();
        await user.tab();
        expect(screen.getByText('Review notes for step 1')).toHaveFocus();
    });
    it('removes all stale steps on invalid, denied or empty state', () => {
        const { rerender } = render(<AiProposalReview state={{ status: 'available', projection }} />);
        rerender(<AiProposalReview state={{ status: 'available', projection: { ...projection, secret: 'never render me' } }} />);
        expect(screen.getByRole('alert')).toHaveTextContent('Proposal unavailable');
        expect(screen.queryByText('never render me')).not.toBeInTheDocument();
        expect(screen.queryByRole('list')).not.toBeInTheDocument();
        rerender(<AiProposalReview state={{ status: 'denied' }} />);
        expect(screen.getByRole('status')).toHaveTextContent('Permission required');
        rerender(<AiProposalReview state={{ status: 'empty' }} />);
        expect(screen.getByRole('status')).toHaveTextContent('No verified proposal');
    });
});
