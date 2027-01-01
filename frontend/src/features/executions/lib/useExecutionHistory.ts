import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { executionApi } from '@/api/executionApi';
import { workflowApi } from '@/api/workflowApi';
import { useAuthStore } from '@/auth/authStore';
import { getExecutionScope } from './executionScope';
import {
    HISTORY_METADATA_CONCURRENCY, HISTORY_PAGE_SIZE, HISTORY_READ_TIMEOUT_MS, MAX_HISTORY_PAGE,
    metadataRequests, projectDraftMetadata, projectHistoryPage, projectPinnedMetadata,
    type DefinitionMetadata, type DefinitionMetadataMap, type HistoryPage, type HistoryRow, type HistorySort,
} from './executionHistoryModel';

type PageState =
    | { status: 'loading' }
    | { status: 'error' }
    | { status: 'ready'; page: HistoryPage; receivedAt: string };

async function hydrateMetadata(
    rows: readonly HistoryRow[],
    signal: AbortSignal,
    isCurrent: () => boolean,
    publish: (key: string, value: DefinitionMetadata | null) => void,
): Promise<void> {
    const requests = metadataRequests(rows);
    let cursor = 0;
    const options = { signal, timeout: HISTORY_READ_TIMEOUT_MS };
    const worker = async () => {
        while (isCurrent()) {
            const request = requests[cursor++];
            if (!request) return;
            let metadata: DefinitionMetadata | null;
            try {
                // The current draft is never substituted for an unavailable
                // published version. Only project the fields history displays.
                metadata = request.version === null
                    ? projectDraftMetadata(request, await workflowApi.getById(request.definitionId, options))
                    : projectPinnedMetadata(request, await workflowApi.getVersion(request.definitionId, request.version, options));
            } catch {
                metadata = null;
            }
            if (!isCurrent()) return;
            publish(request.key, metadata);
        }
    };
    await Promise.all(Array.from({ length: Math.min(HISTORY_METADATA_CONCURRENCY, requests.length) }, worker));
}

/**
 * One page and its small metadata projection per presentation scope. Server
 * authorization is authoritative; every asynchronous result also checks the
 * current browser account/tenant/role and request generation.
 */
export function useExecutionHistory(scope: string) {
    const [state, setState] = useState<PageState>({ status: 'loading' });
    const [pageIndex, setPageIndex] = useState(0);
    const [sort, setSort] = useState<HistorySort>('desc');
    const [metadata, setMetadata] = useState<DefinitionMetadataMap>(() => new Map());
    const active = useRef(false);
    const generation = useRef(0);
    const activeRequest = useRef<AbortController | null>(null);
    const pageBusy = useRef(false);

    const isCurrentScope = useCallback(() =>
        active.current && getExecutionScope(useAuthStore.getState().me) === scope, [scope]);

    useLayoutEffect(() => {
        active.current = true;
        return () => {
            active.current = false;
            // Aborting the exact request invalidates its signal even if Strict Mode
            // immediately remounts this scope; no old result can become current.
            activeRequest.current?.abort();
            activeRequest.current = null;
            pageBusy.current = false;
        };
    }, []);

    const fetchPage = useCallback(async (requestedPage: number, requestedSort: HistorySort) => {
        if (!isCurrentScope()) return;
        generation.current++;
        const requestGeneration = generation.current;
        activeRequest.current?.abort();
        const controller = new AbortController();
        activeRequest.current = controller;
        pageBusy.current = true;
        const current = () => isCurrentScope() && generation.current === requestGeneration && !controller.signal.aborted;
        try {
            const response = await executionApi.getPage(
                { page: requestedPage, size: HISTORY_PAGE_SIZE, sort: `startTime,${requestedSort}` },
                { signal: controller.signal, timeout: HISTORY_READ_TIMEOUT_MS },
            );
            if (!current()) return;
            const page = projectHistoryPage(response, requestedPage);
            setState({ status: 'ready', page, receivedAt: new Date().toISOString() });
            // At most four concurrent requests for the unique definitions in
            // this page; a new page/sort/tenant aborts previous reads and drops
            // their results. Never retain full definition/task payloads in UI state.
            void hydrateMetadata(page.rows, controller.signal, current, (key, value) => {
                if (!current()) return;
                setMetadata(previous => {
                    if (!current()) return previous;
                    const next = new Map(previous);
                    next.set(key, value);
                    return next;
                });
            });
        } catch {
            if (!current()) return;
            setState({ status: 'error' });
            setMetadata(new Map());
        } finally {
            if (current()) pageBusy.current = false;
        }
    }, [isCurrentScope]);

    useEffect(() => {
        let cancelled = false;
        // Start the external read after the effect, including when an adapter
        // can fail synchronously. Strict Mode cleanup cancels the first setup.
        queueMicrotask(() => {
            if (!cancelled) void fetchPage(0, 'desc');
        });
        return () => { cancelled = true; };
    }, [fetchPage]);

    const requestPage = useCallback((requestedPage: number, requestedSort: HistorySort, supersede = false) => {
        if (!isCurrentScope() || pageBusy.current && !supersede
            || !Number.isSafeInteger(requestedPage) || requestedPage < 0 || requestedPage > MAX_HISTORY_PAGE
            || (requestedSort !== 'asc' && requestedSort !== 'desc')) return;
        setPageIndex(requestedPage);
        setSort(requestedSort);
        setState({ status: 'loading' });
        setMetadata(new Map());
        void fetchPage(requestedPage, requestedSort);
    }, [fetchPage, isCurrentScope]);

    return { state, pageIndex, sort, metadata, requestPage };
}
