import { createRef } from 'react';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/auth/authStore';
import { credentialApi } from '@/api/credentialApi';
import { connectorApi } from '@/api/connectorApi';
import type { IntegrationCredential } from '@/types/api';
import { CredentialsList, type CredentialsListHandle } from '../CredentialsList';

vi.mock('@/api/credentialApi', () => ({
    credentialApi: { getAll: vi.fn(), create: vi.fn(), update: vi.fn(), delete: vi.fn() },
}));
vi.mock('@/api/connectorApi', () => ({ connectorApi: { list: vi.fn() } }));
// Only isolate the credential editor itself; exercise the real list, controls,
// current auth store, imperative handle and scope-driven editor mounting.
vi.mock('../ConnectorConnectionPanel', () => ({
    ConnectorConnectionPanel: ({ open, credential }: { open: boolean; credential?: IntegrationCredential }) =>
        open ? <div role="dialog">{credential?.name ?? 'New credential'}</div> : null,
}));

function setScope(org: string, user = 'user-one') {
    useAuthStore.getState().applyMe({
        userId: user,
        activeOrganizationId: org,
        platformAdmin: false,
        signInRequired: true,
        organizations: [{ id: org, name: org, role: 'ORGANIZATION_ADMIN' }],
    });
}

function deferred<T>() {
    let resolve!: (value: T) => void;
    let reject!: (reason: unknown) => void;
    const promise = new Promise<T>((success, failure) => { resolve = success; reject = failure; });
    return { promise, resolve, reject };
}

function credential(name: string): IntegrationCredential {
    return { id: name, name, type: 'BEARER_TOKEN' };
}

describe('credential list scope lifecycle', () => {
    beforeEach(() => {
        vi.resetAllMocks();
        setScope('org-one');
        vi.mocked(connectorApi.list).mockResolvedValue([]);
    });
    afterEach(() => {
        // Unsubscribe mounted lists before resetting their external auth store.
        cleanup();
        useAuthStore.setState({ me: null, hydrated: false });
    });

    it('immediately discards rows and the open editor on organization change', async () => {
        const next = deferred<IntegrationCredential[]>();
        vi.mocked(credentialApi.getAll).mockResolvedValueOnce([credential('Old account')]).mockReturnValueOnce(next.promise);
        render(<CredentialsList connectorId="slack" />);
        await screen.findByText('Old account');
        fireEvent.click(screen.getByRole('button', { name: 'Edit Old account' }));
        expect(screen.getByRole('dialog')).toHaveTextContent('Old account');
        act(() => setScope('org-two'));
        expect(screen.queryByText('Old account')).not.toBeInTheDocument();
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
        expect(screen.getByRole('status', { name: 'Loading credentials' })).toBeInTheDocument();
        await act(async () => next.resolve([credential('New account')]));
        expect(screen.getByText('New account')).toBeInTheDocument();
        expect(credentialApi.getAll).toHaveBeenCalledTimes(2);
    });

    it('ignores an old connector response even when it arrives after the new one', async () => {
        const old = deferred<IntegrationCredential[]>();
        const next = deferred<IntegrationCredential[]>();
        vi.mocked(credentialApi.getAll).mockReturnValueOnce(old.promise).mockReturnValueOnce(next.promise);
        const { rerender } = render(<CredentialsList connectorId="slack" />);
        rerender(<CredentialsList connectorId="github" />);
        await act(async () => next.resolve([credential('New connector account')]));
        await act(async () => old.resolve([credential('Old connector account')]));
        expect(screen.getByText('New connector account')).toBeInTheDocument();
        expect(screen.queryByText('Old connector account')).not.toBeInTheDocument();
        expect(credentialApi.getAll).toHaveBeenNthCalledWith(1, 'slack');
        expect(credentialApi.getAll).toHaveBeenNthCalledWith(2, 'github');
    });

    it('newer refresh wins and an obsolete error cannot replace its successful rows', async () => {
        const old = deferred<IntegrationCredential[]>();
        const next = deferred<IntegrationCredential[]>();
        vi.mocked(credentialApi.getAll)
            .mockResolvedValueOnce([credential('Initial')])
            .mockReturnValueOnce(old.promise)
            .mockReturnValueOnce(next.promise);
        const ref = createRef<CredentialsListHandle>();
        render(<CredentialsList ref={ref} />);
        await screen.findByText('Initial');
        act(() => { void ref.current?.refresh(); });
        act(() => { void ref.current?.refresh(); });
        await act(async () => next.resolve([credential('Latest')]));
        await act(async () => old.reject(new Error('private stale diagnostic')));
        expect(screen.getByText('Latest')).toBeInTheDocument();
        expect(screen.queryByRole('alert')).not.toBeInTheDocument();
        expect(screen.queryByText('private stale diagnostic')).not.toBeInTheDocument();
    });

    it('invalidates callbacks retained from the prior actor session', async () => {
        vi.mocked(credentialApi.getAll)
            .mockResolvedValueOnce([credential('Current')])
            .mockResolvedValueOnce([credential('New actor account')]);
        const ref = createRef<CredentialsListHandle>();
        render(<CredentialsList connectorId="slack" ref={ref} />);
        await screen.findByText('Current');
        const previousHandle = ref.current!;
        act(() => setScope('org-one', 'other-user'));
        await screen.findByText('New actor account');
        expect(screen.queryByText('Current')).not.toBeInTheDocument();
        expect(credentialApi.getAll).toHaveBeenCalledTimes(2);
        await act(async () => {
            previousHandle.openCreate();
            await previousHandle.refresh();
        });
        expect(credentialApi.getAll).toHaveBeenCalledTimes(2);
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    });
});
