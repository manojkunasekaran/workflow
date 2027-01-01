import { StrictMode } from 'react';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import ExternalTestLandingPage from '../ExternalTestLandingPage';
import { captureExternalTestShareEntry, claimExternalTestShareEntry } from '../lib/externalTestShareEntry';
import { fetchExternalTestLanding } from '@/api/externalTestLandingApi';

const bearer = 'A'.repeat(43);
const dto = {
    phase: 'LANDING', workflowName: 'Saved workflow',
    page: { title: 'External draft', layoutMode: 'STACK', fields: [{
        key: 'email', type: 'EMAIL', label: 'Email', required: true, pii: true, options: [],
    }] },
};
function response(body: unknown = dto) {
    return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
}
function open(slug = 'draft', fragment = '#share=' + bearer) {
    window.history.replaceState(null, '', '/f/test-share/' + slug + fragment);
    captureExternalTestShareEntry(window);
}
function Navigate() {
    const navigate = useNavigate();
    return <button onClick={() => navigate('/f/test-share/other')}>Other preview</button>;
}
function app() {
    return <MemoryRouter initialEntries={['/f/test-share/draft']}>
        <Navigate />
        <Routes><Route path="/f/test-share/:slug" element={<ExternalTestLandingPage />} /></Routes>
    </MemoryRouter>;
}
afterEach(() => {
    claimExternalTestShareEntry('draft');
    window.history.replaceState(null, '', '/');
    vi.unstubAllGlobals();
    vi.useRealTimers();
});
describe('External read-only TEST landing', () => {
    it('scrubs browser history before dispatch, sends only exact header, and disables form inputs', async () => {
        open();
        expect(window.location.hash).toBe('');
        expect(window.location.search).toBe('');
        const request = vi.fn().mockResolvedValue(response());
        vi.stubGlobal('fetch', request);
        const { container } = render(<StrictMode>{app()}</StrictMode>);
        expect(await screen.findByRole('heading', { name: 'External draft' })).toBeInTheDocument();
        expect(request).toHaveBeenCalledTimes(1);
        expect(request).toHaveBeenCalledWith('/rest/forms/public/test-share/landing/draft', expect.objectContaining({
            method: 'GET', mode: 'same-origin', credentials: 'omit', redirect: 'error', cache: 'no-store',
            referrerPolicy: 'no-referrer', headers: { Accept: 'application/json', Authorization: 'TestFormShare ' + bearer },
        }));
        expect(screen.getByRole('textbox')).toBeDisabled();
        expect(container.innerHTML).not.toContain(bearer);
        expect(screen.queryByRole('button', { name: /submit|continue/i })).not.toBeInTheDocument();
        const form = container.querySelector('form');
        if (form) fireEvent.submit(form);
        expect(request).toHaveBeenCalledTimes(1);
    });
    it('fails closed on missing/reloaded or malformed fragment without network', async () => {
        open('draft', '#share=bad');
        expect(window.location.hash).toBe('');
        const request = vi.fn();
        vi.stubGlobal('fetch', request);
        render(app());
        expect(await screen.findByRole('alert')).toHaveTextContent(/unavailable/);
        expect(request).not.toHaveBeenCalled();
    });
    it('does not capture or scrub ordinary production form hash', () => {
        window.history.replaceState(null, '', '/f/draft#share=' + bearer);
        captureExternalTestShareEntry(window);
        expect(window.location.hash).toBe('#share=' + bearer);
        expect(claimExternalTestShareEntry('draft')).toBeNull();
    });
    it('preserves the colliding ordinary form slug test-share with query and fragment', () => {
        window.history.replaceState(null, '', '/f/test-share?test=1#share=' + bearer);
        captureExternalTestShareEntry(window);
        expect(window.location.pathname).toBe('/f/test-share');
        expect(window.location.search).toBe('?test=1');
        expect(window.location.hash).toBe('#share=' + bearer);
        expect(claimExternalTestShareEntry('test-share')).toBeNull();
    });
    it('rejects query credentials even with a valid fragment', () => {
        window.history.replaceState(null, '', '/f/test-share/draft?x=1#share=' + bearer);
        captureExternalTestShareEntry(window);
        expect(window.location.hash).toBe('');
        expect(window.location.search).toBe('');
        expect(claimExternalTestShareEntry('draft')).toBeNull();
    });
    it('does not render delayed response after a new route and aborts old request', async () => {
        open();
        let resolve!: (value: Response) => void;
        const pending = new Promise<Response>(done => { resolve = done; });
        const request = vi.fn().mockReturnValue(pending);
        vi.stubGlobal('fetch', request);
        render(app());
        await waitFor(() => expect(request).toHaveBeenCalledTimes(1));
        fireEvent.click(screen.getByRole('button', { name: 'Other preview' }));
        expect(await screen.findByRole('alert')).toBeInTheDocument();
        await act(async () => resolve(response()));
        expect(screen.queryByRole('heading', { name: 'External draft' })).not.toBeInTheDocument();
        expect(request.mock.calls[0][1].signal.aborted).toBe(true);
    });
    it('rejects non-success and unexpected projection fields with fixed diagnostic', async () => {
        const request = vi.fn().mockResolvedValueOnce(new Response('secret diagnostic', { status: 503 }))
            .mockResolvedValueOnce(response({ ...dto, sessionToken: 'secret' }));
        vi.stubGlobal('fetch', request);
        const signal = new AbortController().signal;
        await expect(fetchExternalTestLanding('draft', bearer, signal)).rejects.toThrow('External test preview unavailable.');
        await expect(fetchExternalTestLanding('draft', bearer, signal)).rejects.toThrow('External test preview unavailable.');
    });
    it('aborts a stalled response body at the absolute deadline and clears its timer', async () => {
        vi.useFakeTimers();
        const request = vi.fn().mockImplementation((_url: string, init: RequestInit) => {
            const stream = new ReadableStream<Uint8Array>({
                start(controller) {
                    init.signal?.addEventListener('abort', () => controller.error(new Error('secret diagnostic')), { once: true });
                },
            });
            return Promise.resolve(new Response(stream, { headers: { 'Content-Type': 'application/json' } }));
        });
        vi.stubGlobal('fetch', request);
        const pending = fetchExternalTestLanding('draft', bearer, new AbortController().signal);
        const rejected = expect(pending).rejects.toThrow('External test preview unavailable.');
        await vi.advanceTimersByTimeAsync(14_999);
        expect(request.mock.calls[0][1].signal.aborted).toBe(false);
        await vi.advanceTimersByTimeAsync(1);
        await rejected;
        expect(request.mock.calls[0][1].signal.aborted).toBe(true);
        expect(vi.getTimerCount()).toBe(0);
    });
    it('clears the deadline on success', async () => {
        vi.useFakeTimers();
        vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response()));
        await expect(fetchExternalTestLanding('draft', bearer, new AbortController().signal)).resolves.toMatchObject({ phase: 'LANDING' });
        expect(vi.getTimerCount()).toBe(0);
    });
    it('rejects oversized response before parsing and non-static markup', async () => {
        const request = vi.fn().mockResolvedValueOnce(new Response('x'.repeat(1024 * 1024 + 1), { headers: { 'Content-Type': 'application/json' } }))
            .mockResolvedValueOnce(response({ ...dto, page: { ...dto.page, descriptionHtml: '<img src="https://example.invalid">' } }));
        vi.stubGlobal('fetch', request);
        const signal = new AbortController().signal;
        await expect(fetchExternalTestLanding('draft', bearer, signal)).rejects.toThrow('External test preview unavailable.');
        await expect(fetchExternalTestLanding('draft', bearer, signal)).rejects.toThrow('External test preview unavailable.');
    });
});
