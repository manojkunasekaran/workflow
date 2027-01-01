import { afterEach, describe, expect, it, vi } from 'vitest';
import { validateSuppliedProposal } from '../proposalValidationApi';

vi.mock('@/api/config', () => ({ API_BASE_URL: '/rest' }));

const projection = {
    schemaVersion: 1, trigger: 'MANUAL',
    tasks: [{ taskId: 'step_1', nextTaskId: null, type: 'WAIT', parameters: { duration: 1000 } }],
};

function json(body: unknown, status = 200) {
    return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

afterEach(() => { vi.unstubAllGlobals(); vi.useRealTimers(); });

describe('supplied proposal transport', () => {
    it('sends original raw JSON only to the scoped same-origin validation endpoint', async () => {
        const fetcher = vi.fn().mockResolvedValue(json(projection));
        vi.stubGlobal('fetch', fetcher);
        const raw = '{"schemaVersion":1,"schemaVersion":1}';
        const result = await validateSuppliedProposal('wf-1', 7, raw, new AbortController().signal);
        expect(result).toEqual({ status: 'available', projection });
        const [url, options] = fetcher.mock.calls[0] as [URL, RequestInit];
        expect(url.origin).toBe(window.location.origin);
        expect(url.pathname).toBe('/rest/workflows/wf-1/ai-proposal-validation');
        expect(url.search).toBe('?draftVersion=7');
        expect(options).toMatchObject({ method: 'POST', mode: 'same-origin', credentials: 'same-origin',
            redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer', body: raw });
    });

    it('rejects over-limit UTF-8 and noncanonical workflow identifiers before any dispatch', async () => {
        const fetcher = vi.fn();
        vi.stubGlobal('fetch', fetcher);
        const signal = new AbortController().signal;
        expect(await validateSuppliedProposal('wf-1', 7, 'é'.repeat(4097), signal)).toEqual({ status: 'unavailable' });
        expect(await validateSuppliedProposal('../other', 7, '{}', signal)).toEqual({ status: 'unavailable' });
        expect(fetcher).not.toHaveBeenCalled();
    });

    it('accepts only closed projected JSON and discards raw error bodies', async () => {
        const fetcher = vi.fn().mockResolvedValueOnce(json({ ...projection, private: 'secret' }))
            .mockResolvedValueOnce(json({ message: 'raw-private-error' }, 404))
            .mockResolvedValueOnce(new Response('x'.repeat(8193), { headers: { 'Content-Type': 'application/json' } }));
        vi.stubGlobal('fetch', fetcher);
        const signal = new AbortController().signal;
        expect(await validateSuppliedProposal('wf-1', 7, '{}', signal)).toEqual({ status: 'unavailable' });
        expect(await validateSuppliedProposal('wf-1', 7, '{}', signal)).toEqual({ status: 'denied' });
        expect(await validateSuppliedProposal('wf-1', 7, '{}', signal)).toEqual({ status: 'unavailable' });
    });

    it('cancels a stalled request within the independent deadline', async () => {
        vi.useFakeTimers();
        let observed: AbortSignal | undefined;
        const fetcher = vi.fn((_url: URL, options: RequestInit) => new Promise<Response>((_resolve, reject) => {
            observed = options.signal as AbortSignal;
            observed.addEventListener('abort', () => reject(new Error('private transport details')), { once: true });
        }));
        vi.stubGlobal('fetch', fetcher);
        const result = validateSuppliedProposal('wf-1', 7, '{}', new AbortController().signal);
        await vi.advanceTimersByTimeAsync(15_000);
        expect(await result).toEqual({ status: 'unavailable' });
        expect(observed?.aborted).toBe(true);
    });
});
