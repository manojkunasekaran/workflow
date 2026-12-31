import { afterEach, describe, expect, it, vi } from 'vitest';
import { fetchPublicForm, publicFormErrorMessage, submitPublicForm } from '../formPublicApi';

afterEach(() => { vi.unstubAllGlobals(); });

describe('Public form HTTP errors', () => {
    it.each([
        [401, 'This form is unavailable. Check the link or contact the form owner.'],
        [404, 'This form is unavailable. Check the link or contact the form owner.'],
        [429, 'Too many requests. Please wait before trying again.'],
        [500, 'Unable to load this form right now. Please try again later.'],
    ] as const)('does not read or expose the failed GET body (%s)', async (status, expected) => {
        const body = new Response('{"message":"private token or tenant metadata"}', { status });
        const readText = vi.spyOn(body, 'text');
        const readJson = vi.spyOn(body, 'json');
        vi.stubGlobal('fetch', vi.fn().mockResolvedValue(body));
        const error: unknown = await fetchPublicForm('sample', false).catch((failure: unknown) => failure);
        expect(error).toBeInstanceOf(Error);
        expect(String(error)).not.toContain('private token');
        expect(publicFormErrorMessage(error, 'load')).toBe(expected);
        expect(readText).not.toHaveBeenCalled();
        expect(readJson).not.toHaveBeenCalled();
        expect(body.bodyUsed).toBe(false);
    });

    it.each([
        [400, 'We could not confirm your submission. Review your answers and check with the form owner before trying again.'],
        [413, 'Your response is too large. Shorten your answers and try again.'],
        [422, 'We could not confirm your submission. Review your answers and check with the form owner before trying again.'],
        [429, 'Too many requests. Please wait before trying again.'],
        [500, 'We could not confirm your submission. Check with the form owner before trying again.'],
    ] as const)('does not read or expose the failed POST body (%s)', async (status, expected) => {
        const response = new Response('<html>private diagnostic</html>', { status });
        const fetchMock = vi.fn().mockResolvedValue(response);
        vi.stubGlobal('fetch', fetchMock);
        const error: unknown = await submitPublicForm('sample', true, { answers: {} }).catch((failure: unknown) => failure);
        expect(error).toBeInstanceOf(Error);
        expect(String(error)).not.toContain('private diagnostic');
        expect(publicFormErrorMessage(error, 'submit')).toBe(expected);
        expect(response.bodyUsed).toBe(false);
        expect(fetchMock).toHaveBeenCalledTimes(1);
    });

    it('does not trust arbitrary error messages or status-shaped objects', () => {
        expect(publicFormErrorMessage(new Error('secret'), 'load')).toBe('Unable to load this form right now. Please try again later.');
        expect(publicFormErrorMessage({ status: 422, message: 'secret' }, 'submit')).toBe(
            'We could not confirm your submission. Check with the form owner before trying again.',
        );
    });
});
