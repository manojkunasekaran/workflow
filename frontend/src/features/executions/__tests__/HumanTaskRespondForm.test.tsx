import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { HumanTaskRespondForm } from '../HumanTaskRespondForm';
import { executionApi, type WorkflowTaskExecution } from '@/api/executionApi';
import { useAuthStore } from '@/auth/authStore';
import type { WorkflowTask } from '@/types/api';

vi.mock('@/api/executionApi', () => ({ executionApi: { respondToHumanTask: vi.fn() } }));

const actor = '0123456789abcdef01234567';
const task = {
    taskId: 'approval', type: 'HUMAN_TASK', parameters: { title: 'Review request' },
} as WorkflowTask;
const base: WorkflowTaskExecution = {
    id: 'attempt', workflowExecutionId: 'run', workflowDefinitionId: 'workflow',
    taskDefinitionId: 'approval', taskType: 'HUMAN_TASK', status: 'PAUSED', startTime: '2027-01-01T00:00:00Z',
    executionData: {
        responsePolicyVersion: 1, assignee: actor,
        availableActions: [{ id: 'approve', label: 'Approve', outcome: 'APPROVED' }],
    },
};

describe('HumanTaskRespondForm', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        useAuthStore.setState({
            me: { userId: actor, activeOrganizationId: 'org', platformAdmin: false, signInRequired: true,
                organizations: [{ id: 'org', name: 'Org', role: 'MEMBER' }] }, hydrated: true,
        });
    });

    it('uses the signed-in account, sends only the selected action, and never accepts a responder string', async () => {
        const onSuccess = vi.fn();
        vi.mocked(executionApi.respondToHumanTask).mockResolvedValue({
            ...base, actionId: 'approve', outcome: 'APPROVED', respondedBy: actor, respondedAt: '2027-01-01T00:00:01Z',
        });
        render(<HumanTaskRespondForm executionId="run" task={task} taskExecution={base} onSuccess={onSuccess} />);
        expect(screen.queryByTestId('human-task-responder-input')).not.toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Approve' }));
        await waitFor(() => expect(onSuccess).toHaveBeenCalledOnce());
        expect(executionApi.respondToHumanTask).toHaveBeenCalledWith('run', 'attempt', { actionId: 'approve' });
    });

    it('does not offer actions for an unclassified historical pause or another assignee', () => {
        const { rerender } = render(<HumanTaskRespondForm executionId="run" task={task}
            taskExecution={{ ...base, executionData: { ...base.executionData, responsePolicyVersion: null } }}
            onSuccess={vi.fn()} />);
        expect(screen.queryByRole('button', { name: 'Approve' })).not.toBeInTheDocument();
        rerender(<HumanTaskRespondForm executionId="run" task={task}
            taskExecution={{ ...base, executionData: { ...base.executionData, assignee: 'ffffffffffffffffffffffff' } }}
            onSuccess={vi.fn()} />);
        expect(screen.queryByRole('button', { name: 'Approve' })).not.toBeInTheDocument();
        expect(executionApi.respondToHumanTask).not.toHaveBeenCalled();
    });
});
