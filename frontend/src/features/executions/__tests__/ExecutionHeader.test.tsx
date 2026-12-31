// Should read the rules before creating/updating the test files
import { describe, it, expect, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '@/components/ui/tooltip';
import { ExecutionHeader } from '../ExecutionHeader';
import type { WorkflowExecution } from '@/api/executionApi';
import type { WorkflowDefinition } from '@/types/api';

function renderHeader(
    executionOverrides: Partial<WorkflowExecution> = {},
    snapshotUnavailable = false,
) {
    const execution: WorkflowExecution = {
        id: 'exec-1',
        workflowId: 'wf-legacy',
        workflowDefinitionId: 'wf-def-1',
        workflowVersion: 3,
        status: 'COMPLETED',
        startTime: '2026-12-24T10:00:00Z',
        endTime: '2026-12-24T10:00:05Z',
        ...executionOverrides,
    };
    const definition: WorkflowDefinition | null = snapshotUnavailable ? null : {
        id: 'wf-def-1',
        name: 'Payment Pipeline',
        tasks: [],
    };

    return render(
        <TooltipProvider>
            <MemoryRouter>
                <ExecutionHeader
                    execution={execution}
                    definition={definition}
                    onRefresh={vi.fn()}
                />
            </MemoryRouter>
        </TooltipProvider>,
    );
}

describe('ExecutionHeader', () => {
    it('[Happy] renders execution-workflow-version-badge with info variant and workflowDefinitionId link', () => {
        renderHeader({ workflowVersion: 3 });

        const versionBadge = screen.getByTestId('execution-workflow-version-badge');
        expect(versionBadge).toHaveTextContent('v3');
        expect(versionBadge.className).toContain('bg-info-muted');
        expect(versionBadge.className).toContain('normal-case');
        expect(screen.queryByTestId('execution-draft-badge')).not.toBeInTheDocument();

        const link = screen.getByTestId('open-workflow-definition-link');
        expect(link).toHaveAttribute('href', '/workflows/wf-def-1');
    });

    it('[Negative] renders warning variant on version badge and retry action when pinned snapshot is unavailable', () => {
        renderHeader({ workflowVersion: 9 }, true);

        const versionBadge = screen.getByTestId('execution-workflow-version-badge');
        expect(versionBadge).toHaveTextContent('v9');
        expect(versionBadge.className).toContain('bg-warning-muted');
        expect(screen.getByRole('button', { name: 'Retry snapshot' })).toBeInTheDocument();
        expect(screen.queryByTestId('open-workflow-definition-link')).not.toBeInTheDocument();
    });

    it('[Edge] renders Draft badge and omits version badge when workflowVersion is null, falling back to workflowId link', () => {
        renderHeader({ workflowDefinitionId: undefined, workflowId: 'wf-fallback', workflowVersion: null });

        expect(screen.getByTestId('execution-draft-badge')).toHaveTextContent('Draft');
        expect(screen.queryByTestId('execution-workflow-version-badge')).not.toBeInTheDocument();
        expect(screen.getByTestId('open-workflow-definition-link')).toHaveAttribute(
            'href',
            '/workflows/wf-fallback',
        );
    });
});
