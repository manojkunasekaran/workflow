// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { MemoryRouter, useNavigate } from 'react-router-dom';
import WorkflowListPage from '../WorkflowListPage';
import { workflowApi } from '@/api/workflowApi';
import { TooltipProvider } from '@/components/ui/tooltip';
import { STARTER_TEMPLATES } from '../starterTemplates';
import type { WorkflowDefinition } from '@/types/api';

vi.mock('react-router-dom', async () => {
    const actual = await vi.importActual('react-router-dom');
    return {
        ...actual,
        useNavigate: vi.fn(),
    };
});

vi.mock('@/api/workflowApi', () => ({
    workflowApi: {
        getAll: vi.fn(),
    },
}));

const EXISTING_WORKFLOWS: WorkflowDefinition[] = [
    {
        id: 'wf-1',
        name: 'Existing Workflow',
        tasks: [
            {
                taskId: 't1',
                type: 'HTTP_TASK',
                parameters: { type: 'HTTP_TASK', url: 'https://example.com', method: 'GET' },
            },
        ],
        createdAt: '2026-01-01T00:00:00Z',
    },
];

function renderPage() {
    return render(
        <TooltipProvider>
            <MemoryRouter>
                <WorkflowListPage />
            </MemoryRouter>
        </TooltipProvider>,
    );
}

describe('WorkflowListPage Starter Templates', () => {
    const mockNavigate = vi.fn();

    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(useNavigate).mockReturnValue(mockNavigate);
    });

    it('[Happy] renders Starter Templates in empty state and navigates with templateDefinition on click', async () => {
        vi.mocked(workflowApi.getAll).mockResolvedValue([]);

        renderPage();

        await waitFor(() => {
            expect(screen.getByTestId('empty-state-container')).toBeInTheDocument();
        });

        expect(screen.getByTestId('starter-templates-section')).toBeInTheDocument();

        const template = STARTER_TEMPLATES[0];
        const useTemplateBtn = screen.getByTestId(`use-template-${template.id}`);
        fireEvent.click(useTemplateBtn);

        expect(mockNavigate).toHaveBeenCalledWith('/workflows/new', {
            state: { templateDefinition: template.definition },
        });
    });

    it('[Happy] opens Templates dialog from header when workflows already exist and launches selected template', async () => {
        vi.mocked(workflowApi.getAll).mockResolvedValue(EXISTING_WORKFLOWS);

        renderPage();

        await waitFor(() => {
            expect(screen.getByTestId('workflow-table-container')).toBeInTheDocument();
        });

        expect(screen.queryByTestId('starter-templates-section')).not.toBeInTheDocument();

        fireEvent.click(screen.getByTestId('templates-dialog-btn'));
        expect(screen.getByTestId('templates-dialog')).toBeInTheDocument();

        const humanTemplate = STARTER_TEMPLATES.find((t) => t.id === 'human-approval');
        expect(humanTemplate).toBeDefined();

        fireEvent.click(screen.getByTestId(`dialog-use-template-${humanTemplate!.id}`));

        expect(mockNavigate).toHaveBeenCalledWith('/workflows/new', {
            state: { templateDefinition: humanTemplate!.definition },
        });
    });

    it('[Negative] hides empty-state starter templates when loading workflows fails', async () => {
        const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {});
        vi.mocked(workflowApi.getAll).mockRejectedValue(new Error('Network error'));

        renderPage();

        await waitFor(() => {
            expect(screen.getByTestId('workflow-list-error')).toBeInTheDocument();
        });

        expect(screen.queryByTestId('empty-state-container')).not.toBeInTheDocument();
        expect(screen.queryByTestId('starter-templates-section')).not.toBeInTheDocument();
        consoleError.mockRestore();
    });

    it('[Edge] clicking Create blank workflow in empty state navigates to /workflows/new without template state', async () => {
        vi.mocked(workflowApi.getAll).mockResolvedValue([]);

        renderPage();

        await waitFor(() => {
            expect(screen.getByTestId('new-workflow-btn-empty')).toBeInTheDocument();
        });

        fireEvent.click(screen.getByTestId('new-workflow-btn-empty'));
        expect(mockNavigate).toHaveBeenCalledWith('/workflows/new');
    });
});
