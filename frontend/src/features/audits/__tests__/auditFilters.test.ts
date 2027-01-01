// Should read the rules before creating/updating the test files
import { describe, it, expect } from 'vitest';
import {
    AUDIT_ACTION_OPTIONS,
    AUDIT_PAGE_SIZE,
    INITIAL_AUDIT_FILTERS,
    applyAuditFilterPatch,
    buildWorkflowFilterOptions,
    toAuditFromInstant,
    toAuditQueryParams,
    toAuditToInstant,
} from '../lib/auditFilters';
import type { WorkflowAuditLog, WorkflowDefinition } from '@/types/api';

describe('auditFilters', () => {
    it('[Happy] includes all 8 audit actions and builds ISO bounds and query params', () => {
        expect(AUDIT_ACTION_OPTIONS).toHaveLength(8);
        expect(toAuditFromInstant('2026-12-24')).toBe('2026-12-24T00:00:00.000Z');
        expect(toAuditToInstant('2026-12-24')).toBe('2026-12-24T23:59:59.999Z');

        const params = toAuditQueryParams({
            action: 'PUBLISHED',
            workflowDefinitionId: ' wf-1 ',
            actor: ' alice@acme.io ',
            fromDate: '2026-12-01',
            toDate: '2026-12-24',
            page: 2,
        });

        expect(params).toEqual({
            page: 2,
            size: AUDIT_PAGE_SIZE,
            action: 'PUBLISHED',
            workflowDefinitionId: 'wf-1',
            actor: 'alice@acme.io',
            from: '2026-12-01T00:00:00.000Z',
            to: '2026-12-24T23:59:59.999Z',
        });
    });

    it('[Happy] resets page atomically to 0 when applying any filter patch', () => {
        const paged = { ...INITIAL_AUDIT_FILTERS, page: 4, action: 'CREATED' as const };
        const updated = applyAuditFilterPatch(paged, { actor: 'bob' });

        expect(updated.page).toBe(0);
        expect(updated.action).toBe('CREATED');
        expect(updated.actor).toBe('bob');
    });

    it('[Negative] rejects malformed date strings and omits empty filter values', () => {
        expect(toAuditFromInstant('')).toBeUndefined();
        expect(toAuditFromInstant('2026/12/24')).toBeUndefined();
        expect(toAuditToInstant('invalid-date')).toBeUndefined();

        expect(toAuditQueryParams(INITIAL_AUDIT_FILTERS)).toEqual({
            page: 0,
            size: AUDIT_PAGE_SIZE,
        });
    });

    it('[Edge] merges active workflows, deleted workflows from audits, and preserves selected removed workflow', () => {
        const workflows: WorkflowDefinition[] = [
            { id: 'wf-1', name: 'Order Flow', tasks: [] },
        ];
        const audits: WorkflowAuditLog[] = [
            {
                id: 'a1',
                organizationId: 'org-1',
                workflowDefinitionId: 'wf-deleted',
                workflowName: 'Retired Sync',
                action: 'DELETED',
                summary: 'Deleted',
                timestamp: '2026-12-24T10:00:00Z',
            },
        ];

        const options = buildWorkflowFilterOptions(workflows, audits, 'wf-selected-missing');
        expect(options).toEqual([
            { id: 'wf-1', label: 'Order Flow', removed: false },
            { id: 'wf-deleted', label: 'Retired Sync (removed)', removed: true },
            { id: 'wf-selected-missing', label: 'wf-selected-missing (removed)', removed: true },
        ]);
    });
});
