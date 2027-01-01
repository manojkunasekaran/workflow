import { describe, expect, it } from 'vitest';
import { getApiErrorMessage } from '@/api/apiErrors';

describe('admission errors', () => {
    it('presents a fixed unavailable outcome rather than a raw admission diagnostic', () => {
        const error = {
            isAxiosError: true,
            response: {
                status: 503,
                data: { errorCode: 'ROOT_ADMISSION_UNAVAILABLE', message: 'untrusted internal diagnostic' },
            },
        };
        expect(getApiErrorMessage(error, 'Run failed')).toBe('New workflow executions are currently unavailable.');
    });

    it('does not misclassify an unrelated error or a different status', () => {
        const unrelated = { isAxiosError: true, response: { status: 503, data: { message: 'Other operation unavailable' } } };
        const conflict = { isAxiosError: true, response: { status: 409, data: { errorCode: 'ROOT_ADMISSION_UNAVAILABLE', message: 'Conflict' } } };
        expect(getApiErrorMessage(unrelated, 'Failed')).toBe('Other operation unavailable');
        expect(getApiErrorMessage(conflict, 'Failed')).toBe('Conflict');
    });
});
