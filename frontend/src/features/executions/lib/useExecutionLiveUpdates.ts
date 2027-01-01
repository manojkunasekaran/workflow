import { useEffect, useState } from 'react';
import { executionStreamUrl } from '@/api/executionApi';
import type { ExecutionGraphData } from './loadExecutionGraph';

const ACTIVE_STATUSES = new Set(['PENDING', 'QUEUED', 'RUNNING', 'PAUSED']);
const RECORDED_STATUSES = new Set([...ACTIVE_STATUSES, 'COMPLETED', 'FAILED']);
const MAX_RECONNECTS = 5;
const CONNECT_TIMEOUT_MS = 10_000;
const CHANGE_COALESCE_MS = 750;
const MAX_EVENT_CHARS = 8_192;

export function isLiveExecutionStatus(status?: string): boolean {
    return typeof status === 'string' && ACTIVE_STATUSES.has(status.toUpperCase());
}

export type LiveConnectionState = 'connecting' | 'connected' | 'retrying' | 'stopped';

type LiveUpdatesOptions = {
    executionId: string;
    enabled: boolean;
    revision: number;
    isCurrent: () => boolean;
    refresh: () => Promise<ExecutionGraphData | null>;
};

/**
 * A transport event is only a bounded invalidation hint, never authoritative UI
 * data. The detail endpoint remains the source of recorded facts.
 */
export function useExecutionLiveUpdates({
    executionId, enabled, revision, isCurrent, refresh,
}: LiveUpdatesOptions): LiveConnectionState {
    const [connection, setConnection] = useState<{ revision: number; state: LiveConnectionState }>({
        revision, state: 'connecting',
    });

    useEffect(() => {
        if (!enabled) return;
        let closed = false;
        let source: EventSource | null = null;
        let handshakeTimer: number | null = null;
        let retryTimer: number | null = null;
        let eventTimer: number | null = null;
        let attempts = 0;
        let refreshRunning = false;
        let dirty = false;

        const valid = () => !closed && isCurrent();
        const report = (state: LiveConnectionState) => {
            if (valid()) setConnection({ revision, state });
        };
        const clearHandshake = () => {
            if (handshakeTimer !== null) window.clearTimeout(handshakeTimer);
            handshakeTimer = null;
        };
        const clearEventTimer = () => {
            if (eventTimer !== null) window.clearTimeout(eventTimer);
            eventTimer = null;
            dirty = false;
        };
        const closeSource = () => {
            clearHandshake();
            const previous = source;
            source = null;
            previous?.close();
        };

        const queueRefresh = () => {
            if (!valid() || !source) return;
            dirty = true;
            if (refreshRunning || eventTimer !== null) return;
            eventTimer = window.setTimeout(() => {
                eventTimer = null;
                if (!valid() || !source) return;
                dirty = false;
                refreshRunning = true;
                void refresh().finally(() => {
                    refreshRunning = false;
                    if (dirty) queueRefresh();
                });
            }, CHANGE_COALESCE_MS);
        };

        const scheduleReconnect = () => {
            closeSource();
            clearEventTimer();
            if (!valid() || retryTimer !== null) return;
            // Even an open/error loop must eventually stop. The operator can
            // start a new retry budget by explicitly refreshing the run.
            if (attempts >= MAX_RECONNECTS) {
                report('stopped');
                return;
            }
            const delay = 1_000 * 2 ** attempts;
            attempts += 1;
            report('retrying');
            retryTimer = window.setTimeout(() => {
                retryTimer = null;
                if (!valid()) return;
                // Revalidate against the server before opening another stream.
                void refresh().then((graph) => {
                    if (!valid() || !isLiveExecutionStatus(graph?.execution.status)) return;
                    report('connecting');
                    connect();
                });
            }, delay);
        };

        const connect = () => {
            if (!valid()) return;
            try {
                const next = new EventSource(executionStreamUrl(encodeURIComponent(executionId)), { withCredentials: true });
                source = next;
                const ownsConnection = () => valid() && source === next;
                next.addEventListener('execution', (event) => {
                    if (!ownsConnection()) return;
                    const raw = (event as MessageEvent<string>).data;
                    if (typeof raw !== 'string' || raw.length > MAX_EVENT_CHARS) return;
                    try {
                        const payload = JSON.parse(raw) as { executionId?: unknown; status?: unknown } | null;
                        if (payload?.executionId !== executionId || typeof payload.status !== 'string'
                            || !RECORDED_STATUSES.has(payload.status)) return;
                        queueRefresh();
                    } catch {
                        // Never expose untrusted stream content or diagnostic data.
                    }
                });
                next.onopen = () => {
                    if (!ownsConnection()) return;
                    clearHandshake();
                    report('connected');
                };
                next.onerror = () => {
                    if (ownsConnection()) scheduleReconnect();
                };
                handshakeTimer = window.setTimeout(() => {
                    if (ownsConnection()) scheduleReconnect();
                }, CONNECT_TIMEOUT_MS);
            } catch {
                scheduleReconnect();
            }
        };

        connect();

        return () => {
            closed = true;
            closeSource();
            clearEventTimer();
            if (retryTimer !== null) window.clearTimeout(retryTimer);
        };
    }, [enabled, executionId, isCurrent, refresh, revision]);

    return connection.revision === revision ? connection.state : 'connecting';
}
