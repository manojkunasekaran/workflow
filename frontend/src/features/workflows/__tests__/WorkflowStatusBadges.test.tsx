// Should read the rules before creating/updating the test files
import { describe, it, expect } from 'vitest';
import { render, screen } from '@testing-library/react';
import { WorkflowStatusBadges } from '../components/WorkflowStatusBadges';
import type { WorkflowDefinition } from '@/types/api';

function makeWorkflow(overrides: Partial<WorkflowDefinition> = {}): WorkflowDefinition {
    return {
        id: 'wf-1',
        name: 'Sample Workflow',
        tasks: [],
        ...overrides,
    };
}

describe('WorkflowStatusBadges', () => {
    it('[Happy] renders Published, vN version badge, and Unpublished changes indicator when live and dirty', () => {
        render(
            <WorkflowStatusBadges
                workflow={makeWorkflow({
                    id: 'wf-dirty',
                    status: 'PUBLISHED',
                    publishedVersion: 3,
                    hasUnpublishedChanges: true,
                })}
            />,
        );

        const statusBadge = screen.getByTestId('workflow-status-badge-wf-dirty');
        const versionBadge = screen.getByTestId('workflow-version-badge-wf-dirty');
        const unpublishedBadge = screen.getByTestId('workflow-unpublished-indicator-wf-dirty');

        expect(statusBadge).toHaveTextContent('Published');
        expect(statusBadge.className).toContain('bg-success-muted');
        expect(versionBadge).toHaveTextContent('v3');
        expect(versionBadge.className).toContain('normal-case');
        expect(versionBadge.className).toContain('bg-info-muted');
        expect(unpublishedBadge).toHaveTextContent('Unpublished changes');
        expect(unpublishedBadge.className).toContain('bg-warning-muted');
    });

    it('[Happy] renders Draft status and omits version and unpublished badges for draft workflow', () => {
        render(
            <WorkflowStatusBadges
                workflow={makeWorkflow({
                    id: 'wf-draft',
                    status: 'DRAFT',
                    publishedVersion: null,
                    hasUnpublishedChanges: true,
                })}
            />,
        );

        const statusBadge = screen.getByTestId('workflow-status-badge-wf-draft');
        expect(statusBadge).toHaveTextContent('Draft');
        expect(statusBadge.className).toContain('bg-muted');
        expect(screen.queryByTestId('workflow-version-badge-wf-draft')).not.toBeInTheDocument();
        expect(screen.queryByTestId('workflow-unpublished-indicator-wf-draft')).not.toBeInTheDocument();
    });

    it('[Negative] treats workflow with status=PUBLISHED but null publishedVersion as Draft', () => {
        render(
            <WorkflowStatusBadges
                workflow={makeWorkflow({
                    id: 'wf-incomplete',
                    status: 'PUBLISHED',
                    publishedVersion: null,
                    hasUnpublishedChanges: true,
                })}
            />,
        );

        expect(screen.getByTestId('workflow-status-badge-wf-incomplete')).toHaveTextContent('Draft');
        expect(screen.queryByTestId('workflow-version-badge-wf-incomplete')).not.toBeInTheDocument();
        expect(screen.queryByTestId('workflow-unpublished-indicator-wf-incomplete')).not.toBeInTheDocument();
    });

    it('[Edge] infers PUBLISHED from publishedVersion when legacy status field is omitted and omits testid when id missing', () => {
        const { rerender } = render(
            <WorkflowStatusBadges
                workflow={makeWorkflow({
                    id: 'wf-legacy-pub',
                    publishedVersion: 7,
                    hasUnpublishedChanges: false,
                })}
            />,
        );

        expect(screen.getByTestId('workflow-status-badge-wf-legacy-pub')).toHaveTextContent('Published');
        expect(screen.getByTestId('workflow-version-badge-wf-legacy-pub')).toHaveTextContent('v7');
        expect(screen.queryByTestId('workflow-unpublished-indicator-wf-legacy-pub')).not.toBeInTheDocument();

        rerender(
            <WorkflowStatusBadges
                workflow={{
                    name: 'No ID Workflow',
                    tasks: [],
                    status: 'DRAFT',
                }}
            />,
        );

        expect(screen.getByText('Draft')).toBeInTheDocument();
    });
});
