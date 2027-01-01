import { API_BASE_URL } from '@/api/config';
import { acceptProposalReviewResponse, type ProposalPreviewState } from './proposalPreview';

export const MAX_PROPOSAL_BYTES = 8192;
const REQUEST_DEADLINE_MS = 15_000;

/** User-supplied raw JSON, not a provider prompt or authoring request. */
export async function validateSuppliedProposal(
    workflowId: string, draftVersion: number, supplied: string, signal: AbortSignal,
): Promise<ProposalPreviewState> {
    if (!/^[A-Za-z0-9_-]{1,128}$/.test(workflowId)
        || !Number.isSafeInteger(draftVersion) || draftVersion < 1 || draftVersion > 2147483647
        || supplied.length > MAX_PROPOSAL_BYTES || new TextEncoder().encode(supplied).byteLength > MAX_PROPOSAL_BYTES
        || signal.aborted) return { status: 'unavailable' };

    const local = new AbortController();
    const abort = () => local.abort();
    signal.addEventListener('abort', abort, { once: true });
    const deadline = setTimeout(abort, REQUEST_DEADLINE_MS);
    try {
        const base = new URL(API_BASE_URL, window.location.href);
        // Do not send the supplied proposal or session to a cross-origin service.
        if (base.origin !== window.location.origin || base.username || base.password
            || base.search || base.hash) return { status: 'unavailable' };
        const url = new URL(base.origin);
        url.pathname = base.pathname.replace(/\/$/, '') + '/workflows/'
            + encodeURIComponent(workflowId) + '/ai-proposal-validation';
        url.searchParams.set('draftVersion', String(draftVersion));
        const response = await fetch(url, {
            method: 'POST', mode: 'same-origin', credentials: 'same-origin', redirect: 'error',
            cache: 'no-store', referrerPolicy: 'no-referrer', signal: local.signal,
            headers: { 'Content-Type': 'application/json; charset=UTF-8', Accept: 'application/json' },
            // Preserve duplicate keys and numeric spelling for the strict server parser.
            body: supplied,
        });
        if (!response.ok) {
            void response.body?.cancel().catch(() => undefined);
            return response.status === 401 || response.status === 403 || response.status === 404
                ? { status: 'denied' } : { status: 'unavailable' };
        }
        if (response.status !== 200
            || !/^application\/json(?:\s*;|$)/i.test(response.headers.get('content-type') ?? '')) {
            void response.body?.cancel().catch(() => undefined);
            return { status: 'unavailable' };
        }
        const reader = response.body?.getReader();
        if (!reader) return { status: 'unavailable' };
        const decoder = new TextDecoder('utf-8', { fatal: true });
        let bytes = 0;
        let text = '';
        try {
            for (;;) {
                const chunk = await reader.read();
                if (chunk.done) break;
                bytes += chunk.value.byteLength;
                if (bytes > MAX_PROPOSAL_BYTES) return { status: 'unavailable' };
                text += decoder.decode(chunk.value, { stream: true });
            }
            text += decoder.decode();
            if (local.signal.aborted) return { status: 'unavailable' };
            const generation = Symbol('validation response');
            return acceptProposalReviewResponse(
                { status: 'available', projection: JSON.parse(text) as unknown },
                generation, generation,
            ) ?? { status: 'unavailable' };
        } finally {
            void reader.cancel().catch(() => undefined);
            reader.releaseLock();
        }
    } catch {
        return { status: 'unavailable' };
    } finally {
        clearTimeout(deadline);
        signal.removeEventListener('abort', abort);
    }
}
