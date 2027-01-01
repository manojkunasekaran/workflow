// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import { MemoryRouter, useNavigate } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import { WorkflowCard } from '../components/WorkflowCard';
import type { WorkflowDefinition } from '@/types/api';

vi.mock('react-router-dom', async () => {
    const actual = await vi.importActual('react-router-dom');
    return {
        ...actual,
        useNavigate: vi.fn(),
    };
});

function renderCard(workflow: WorkflowDefinition, onClick = vi.fn()) {
    return render(
        <TooltipProvider>
            <MemoryRouter>
                <WorkflowCard workflow={workflow} onClick={onClick} />
            </MemoryRouter>
        </TooltipProvider>,
    );
}

describe('WorkflowCard', () => {
    const mockNavigate = vi.fn();

    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(useNavigate).mockReturnValue(mockNavigate);
    });

    it('[Happy] renders workflow-card, status/version badges, task count, and navigates via Open button', () => {
        const onClick = vi.fn();
        renderCard(
            {
                id: 'wf-card-1',
                name: 'Order Sync',
                status: 'PUBLISHED',
                publishedVersion: 4,
                hasUnpublishedChanges: true,
                tasks: [
                    { taskId: 't1', type: 'HTTP_TASK', parameters: {} },
                    { taskId: 't2', type: 'WAIT', parameters: {} },
                ],
                updatedAt: '2026-12-24T10:00:00Z',
            },
            onClick,
        );

        expect(screen.getByTestId('workflow-card-wf-card-1')).toBeInTheDocument();
        expect(screen.getByTestId('workflow-status-badge-wf-card-1')).toHaveTextContent('Published');
        expect(screen.getByTestId('workflow-version-badge-wf-card-1')).toHaveTextContent('v4');
        expect(screen.getByTestId('workflow-unpublished-indicator-wf-card-1')).toHaveTextContent(
            'Unpublished changes',
        );
        expect(screen.getByText('2 tasks configured')).toBeInTheDocument();

        fireEvent.click(screen.getByTestId('open-workflow-btn-wf-card-1'));
        expect(mockNavigate).toHaveBeenCalledWith('/workflows/wf-card-1');
        expect(onClick).not.toHaveBeenCalled();
    });

    it('[Happy] activates card on Enter and Space keys when card itself is focused', () => {
        const onClick = vi.fn();
        renderCard(
            {
                id: 'wf-key',
                name: 'Keyboard Flow',
                status: 'DRAFT',
                tasks: [],
            },
            onClick,
        );

        const card = screen.getByTestId('workflow-card-wf-key');
        fireEvent.keyDown(card, { key: 'Enter' });
        fireEvent.keyDown(card, { key: ' ' });
        expect(onClick).toHaveBeenCalledTimes(2);
    });

    it('[Negative] does not fire card onClick when Enter is pressed on nested Open button', () => {
        const onClick = vi.fn();
        renderCard(
            {
                id: 'wf-nested',
                name: 'Nested Button Flow',
                status: 'DRAFT',
                tasks: [],
            },
            onClick,
        );

        const openBtn = screen.getByTestId('open-workflow-btn-wf-nested');
        fireEvent.keyDown(openBtn, { key: 'Enter' });
        expect(onClick).not.toHaveBeenCalled();
    });

    it('[Edge] handles undefined tasks array and missing updatedAt gracefully', () => {
        renderCard({
            id: 'wf-edge',
            name: 'Minimal Legacy Flow',
            tasks: undefined as unknown as WorkflowDefinition['tasks'],
        });

        expect(screen.getByTestId('workflow-status-badge-wf-edge')).toHaveTextContent('Draft');
        expect(screen.getByText('0 tasks configured')).toBeInTheDocument();
        expect(screen.getByText('Updated: —')).toBeInTheDocument();
    });
});
