// Should read the rules before creating/updating the test files
import { describe, it, expect } from 'vitest';
import type { WorkflowDefinition, WorkflowVersionDetail } from '@/types/api';
import { computeWorkflowVersionDiff } from '@/features/workflow-studio/lib/workflowVersionDiff';

function makeSnapshot(overrides: Partial<WorkflowVersionDetail> = {}): WorkflowVersionDetail {
    return {
        id: 'ver-1',
        workflowDefinitionId: 'wf-1',
        version: 1,
        snapshotType: 'PUBLISHED',
        name: 'Order Flow',
        taskCount: 2,
        triggerType: 'MANUAL',
        publishedAt: '2026-12-24T10:00:00Z',
        tasks: [
            {
                taskId: 't1',
                type: 'HTTP_TASK',
                parameters: { url: 'https://api.example.com', method: 'GET', displayName: 'Fetch Order' },
                nextTaskId: 't2',
            },
            {
                taskId: 't2',
                type: 'WAIT',
                parameters: { duration: 1000, displayName: 'Pause' },
            },
        ],
        trigger: { type: 'MANUAL' },
        inputs: [{ name: 'orderId', type: 'string', required: true }],
        variables: { env: { name: 'env', type: 'string', value: 'prod' } },
        ...overrides,
    };
}

function makeDraft(overrides: Partial<WorkflowDefinition> = {}): WorkflowDefinition {
    return {
        id: 'wf-1',
        name: 'Order Flow',
        tasks: [
            {
                taskId: 't1',
                type: 'HTTP_TASK',
                parameters: { method: 'GET', displayName: 'Fetch Order', url: 'https://api.example.com' },
                nextTaskId: 't2',
            },
            {
                taskId: 't2',
                type: 'WAIT',
                parameters: { duration: 1000, displayName: 'Pause' },
            },
        ],
        trigger: { type: 'MANUAL' },
        inputs: [{ name: 'orderId', type: 'string', required: true }],
        variables: { env: { name: 'env', type: 'string', value: 'prod' } },
        ...overrides,
    };
}

describe('computeWorkflowVersionDiff', () => {
    it('[Happy] reports no changes when snapshot and draft match (ignoring parameter key order)', () => {
        const diff = computeWorkflowVersionDiff(makeSnapshot(), makeDraft());

        expect(diff.draftAvailable).toBe(true);
        expect(diff.hasChanges).toBe(false);
        expect(diff.metadataChanges).toHaveLength(0);
        expect(diff.tasksAdded).toHaveLength(0);
        expect(diff.tasksRemoved).toHaveLength(0);
        expect(diff.tasksModified).toHaveLength(0);
        expect(diff.tasksReordered).toBe(false);
    });

    it('[Happy] detects metadata, added, removed, modified, and reordered task diffs', () => {
        const snapshot = makeSnapshot();
        const draft = makeDraft({
            name: 'Order Flow v2',
            trigger: { type: 'WEBHOOK', webhook: { path: 'orders' } },
            tasks: [
                {
                    taskId: 't2',
                    type: 'WAIT',
                    parameters: { duration: 5000, displayName: 'Pause' },
                },
                {
                    taskId: 't1',
                    type: 'HTTP_TASK',
                    parameters: { url: 'https://api.example.com', method: 'GET', displayName: 'Fetch Order' },
                    nextTaskId: 't3',
                },
                {
                    taskId: 't3',
                    type: 'SMTP_TASK',
                    parameters: { displayName: 'Notify' },
                },
            ],
        });

        const diff = computeWorkflowVersionDiff(snapshot, draft);

        expect(diff.hasChanges).toBe(true);
        expect(diff.metadataChanges.map((c) => c.field)).toContain('name');
        expect(diff.metadataChanges.map((c) => c.field)).toContain('trigger');
        expect(diff.tasksAdded.map((t) => t.taskId)).toEqual(['t3']);
        expect(diff.tasksRemoved).toHaveLength(0);
        expect(diff.tasksModified.map((t) => t.taskId)).toEqual(['t1', 't2']);
        expect(diff.tasksReordered).toBe(true);
    });

    it('[Edge] detects removed tasks when draft deletes a snapshot task', () => {
        const snapshot = makeSnapshot();
        const draft = makeDraft({
            tasks: [snapshot.tasks[0]],
        });

        const diff = computeWorkflowVersionDiff(snapshot, draft);

        expect(diff.hasChanges).toBe(true);
        expect(diff.tasksRemoved).toHaveLength(1);
        expect(diff.tasksRemoved[0].taskId).toBe('t2');
    });

    it('[Negative] handles null/missing draft safely without throwing', () => {
        const diff = computeWorkflowVersionDiff(makeSnapshot(), null);

        expect(diff.draftAvailable).toBe(false);
        expect(diff.hasChanges).toBe(false);
    });

    it('[Happy] reports no trigger diff when unmodified webhook snapshot carries masked secret and draft omits it', () => {
        const snapshot = makeSnapshot({
            triggerType: 'WEBHOOK',
            trigger: {
                type: 'WEBHOOK',
                webhook: {
                    deliveryMode: 'PASSIVE',
                    active: true,
                    inbound: {
                        verificationMode: 'HMAC_SHA256',
                        headerName: 'X-Signature',
                        hasInboundSecret: true,
                        secret: '••••••••',
                    },
                },
            },
        });
        const draft = makeDraft({
            trigger: {
                type: 'WEBHOOK',
                webhook: {
                    deliveryMode: 'PASSIVE',
                    active: true,
                    inbound: {
                        verificationMode: 'HMAC_SHA256',
                        headerName: 'X-Signature',
                        hasInboundSecret: true,
                    },
                },
            },
        });

        const diff = computeWorkflowVersionDiff(snapshot, draft);

        expect(diff.hasChanges).toBe(false);
        expect(diff.metadataChanges).toHaveLength(0);
        expect(snapshot.trigger?.webhook?.inbound?.secret).toBe('••••••••');
    });

    it('[Edge] normalizes whitespace-padded masked secret placeholders without mutating snapshot', () => {
        const snapshot = makeSnapshot({
            triggerType: 'WEBHOOK',
            trigger: {
                type: 'WEBHOOK',
                webhook: {
                    deliveryMode: 'SUBSCRIBE',
                    inbound: {
                        verificationMode: 'HEADER_SECRET',
                        hasInboundSecret: true,
                        secret: '  ••••••••  ',
                    },
                },
            },
        });
        const draft = makeDraft({
            trigger: {
                type: 'WEBHOOK',
                webhook: {
                    deliveryMode: 'SUBSCRIBE',
                    inbound: {
                        verificationMode: 'HEADER_SECRET',
                        hasInboundSecret: true,
                    },
                },
            },
        });

        const diff = computeWorkflowVersionDiff(snapshot, draft);

        expect(diff.hasChanges).toBe(false);
        expect(snapshot.trigger?.webhook?.inbound?.secret).toBe('  ••••••••  ');
    });

    it('[Happy] reports trigger diff when draft replaces masked webhook secret with a new plaintext secret', () => {
        const snapshot = makeSnapshot({
            triggerType: 'WEBHOOK',
            trigger: {
                type: 'WEBHOOK',
                webhook: {
                    deliveryMode: 'PASSIVE',
                    active: true,
                    inbound: {
                        verificationMode: 'HMAC_SHA256',
                        headerName: 'X-Signature',
                        hasInboundSecret: true,
                        secret: '••••••••',
                    },
                },
            },
        });
        const draft = makeDraft({
            trigger: {
                type: 'WEBHOOK',
                webhook: {
                    deliveryMode: 'PASSIVE',
                    active: true,
                    inbound: {
                        verificationMode: 'HMAC_SHA256',
                        headerName: 'X-Signature',
                        hasInboundSecret: true,
                        secret: 'whsec_new_secret',
                    },
                },
            },
        });

        const diff = computeWorkflowVersionDiff(snapshot, draft);

        expect(diff.hasChanges).toBe(true);
        expect(diff.metadataChanges).toHaveLength(1);
        expect(diff.metadataChanges[0].field).toBe('trigger');
    });
});
