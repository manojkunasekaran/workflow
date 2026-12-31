import { describe, expect, it } from 'vitest';
import { acceptProposalReviewResponse, decodeProposalPreview } from '../proposalPreview';

const wait = (duration: unknown = 1000) => ({ taskId: 'step_1', nextTaskId: null, type: 'WAIT', parameters: { duration } });
const fixture = (tasks: unknown[] = [wait()]) => ({ schemaVersion: 1, trigger: 'MANUAL', tasks });
describe('AI review projection', () => {
    it('accepts only the sequential native skeleton and produces a detached immutable preview', () => {
        const value = fixture([{ ...wait(), nextTaskId: 'step_2' }, { taskId: 'step_2', nextTaskId: null, type: 'DATA_TRANSFORM', parameters: { operation: 'JSON_STRINGIFY' } }]);
        const preview = decodeProposalPreview(value);
        expect(preview).toEqual({ steps: [{ type: 'WAIT', durationMs: 1000 }, { type: 'DATA_TRANSFORM', operation: 'JSON_STRINGIFY' }], totalWaitMs: 1000 });
        expect(Object.isFrozen(preview?.steps)).toBe(true);
        expect(Object.isFrozen(preview?.steps[0])).toBe(true);
    });
    it.each([null, undefined, '1000', 999, 60001, 1000.5, Infinity, NaN])('rejects invalid wait %s', duration => {
        expect(decodeProposalPreview(fixture([{ ...wait(), parameters: { duration } }]))).toBeNull();
    });
    it('rejects unknown fields, dangerous trigger, unsupported task, arbitrary IDs, invalid chain and empty or overlong list', () => {
        for (const value of [null, { ...fixture(), prompt: 'secret' }, { ...fixture(), trigger: 'WEBHOOK' }, fixture([{ ...wait(), type: 'HTTP' }]), fixture([{ ...wait(), taskId: 'secret' }]), fixture([{ ...wait(), nextTaskId: 'step_1' }]), fixture([{ ...wait(), parameters: { duration: 1000, secret: 'not rendered' } }]), fixture([]), fixture(Array(17).fill(wait()))]) {
            expect(decodeProposalPreview(value)).toBeNull();
        }
    });
    it('rejects excessive aggregate wait and transform source or arbitrary operation', () => {
        expect(decodeProposalPreview(fixture(Array.from({ length: 4 }, (_, i) => ({ ...wait(60000), taskId: `step_${i + 1}`, nextTaskId: i === 3 ? null : `step_${i + 2}` })) ))).toBeNull();
        for (const parameters of [{ operation: 'ARRAY_FLATTEN', source: 'secret' }, { operation: 'RUN_CODE' }]) {
            expect(decodeProposalPreview(fixture([{ ...wait(), type: 'DATA_TRANSFORM', parameters }]))).toBeNull();
        }
    });
});

describe('Scoped proposal review completion', () => {
    const generation = Symbol('current');
    it('ignores stale completion and never retains raw proposal objects', () => {
        const projection = fixture([wait()]);
        const response = { status: 'available', projection };
        expect(acceptProposalReviewResponse(response, Symbol('previous'), generation)).toBeNull();
        const state = acceptProposalReviewResponse(response, generation, generation);
        expect(state).toEqual(response);
        expect(state?.status === 'available' && state.projection).not.toBe(projection);
        projection.tasks.push(wait(3000));
        expect(state?.status === 'available' && decodeProposalPreview(state.projection)?.steps).toHaveLength(1);
    });
    it('fails closed on payload-bearing denial, unknown and malformed wire responses', () => {
        for (const response of [
            { status: 'denied', projection: fixture() },
            { status: 'empty', prompt: 'private' },
            { status: 'available', projection: { ...fixture(), workflowId: 'unrecognized' } },
            { status: 'loading' },
            { status: 'available', scope: 'untrusted', projection: fixture() },
        ]) {
            expect(acceptProposalReviewResponse(response, generation, generation)).toEqual({ status: 'unavailable' });
        }
        for (const status of ['denied', 'empty', 'unavailable']) {
            expect(acceptProposalReviewResponse({ status }, generation, generation)).toEqual({ status });
        }
    });
});
