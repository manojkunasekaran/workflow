import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuthMeResponse } from '@/api/authApi';
import { orgAppearanceApi, type OrgAppearance } from '@/api/orgAppearanceApi';
import { useAuthStore } from '@/auth/authStore';
import { TooltipProvider } from '@/components/ui/tooltip';
import SettingsPage from '../SettingsPage';

const mocks = vi.hoisted(() => ({
    setOrgPolicy: vi.fn(),
    membersRendered: vi.fn(),
    webhookRendered: vi.fn(),
}));

vi.mock('@/layouts/PageHeader', () => ({
    PageHeader: () => <header>Settings header</header>,
}));
vi.mock('@/features/settings/components/AppearanceSettings', () => ({
    AppearanceSettings: () => <div>Appearance preferences</div>,
}));
vi.mock('@/features/settings/components/OrgMembersSettings', () => ({
    OrgMembersSettings: () => {
        mocks.membersRendered();
        return <input aria-label="New member" defaultValue="" />;
    },
}));
vi.mock('@/features/settings/components/OrgWebhookSettings', () => ({
    OrgWebhookSettings: () => {
        mocks.webhookRendered();
        return <div>Webhook settings</div>;
    },
}));
vi.mock('@/api/orgAppearanceApi', () => ({
    orgAppearanceApi: { get: vi.fn(), update: vi.fn() },
}));
vi.mock('@/design-system', async importOriginal => ({
    ...await importOriginal<typeof import('@/design-system')>(),
    useAppearanceStore: (select: (state: { setOrgPolicy: typeof mocks.setOrgPolicy }) => unknown) =>
        select({ setOrgPolicy: mocks.setOrgPolicy }),
}));

const actor = (org: string, role = 'ORGANIZATION_ADMIN', userId = 'user-1'): AuthMeResponse => ({
    userId, displayName: userId, platformAdmin: false, signInRequired: false, authMode: 'OAUTH',
    activeOrganizationId: org, organizations: [{ id: org, name: org, role }],
});
const appearance = (logoUrl: string): OrgAppearance => ({ logoUrl, accentPresetId: 'default', lockAccent: false });

function openSettings(path: string) {
    return render(
        <TooltipProvider>
            <MemoryRouter initialEntries={[path]}>
                <Routes>
                    <Route path="/settings/:tab" element={<SettingsPage />} />
                </Routes>
            </MemoryRouter>
        </TooltipProvider>,
    );
}

function switchActor(me: AuthMeResponse | null) {
    act(() => useAuthStore.setState({ me, hydrated: true }));
}

function deferred<T>() {
    let resolve!: (value: T) => void;
    const promise = new Promise<T>(done => { resolve = done; });
    return { promise, resolve };
}

beforeEach(() => {
    vi.clearAllMocks();
    localStorage.removeItem('settings_sub_sidebar_collapsed');
    useAuthStore.setState({ me: actor('org-1'), hydrated: true });
    vi.mocked(orgAppearanceApi.get).mockResolvedValue(appearance('https://example.test/first'));
});
afterEach(() => {
    cleanup();
    useAuthStore.setState({ me: null, hydrated: false });
    localStorage.removeItem('settings_sub_sidebar_collapsed');
});

describe('Settings organization scope', () => {
    it.each(['branding', 'organization', 'members'])('never mounts restricted children from a member deep link: %s', async tab => {
        useAuthStore.setState({ me: actor('org-1', 'MEMBER') });
        openSettings('/settings/' + tab);
        expect(await screen.findByRole('heading', { name: 'Profile' })).toBeVisible();
        expect(screen.queryByRole('button', { name: 'Branding' })).not.toBeInTheDocument();
        expect(orgAppearanceApi.get).not.toHaveBeenCalled();
        expect(mocks.webhookRendered).not.toHaveBeenCalled();
        expect(mocks.membersRendered).not.toHaveBeenCalled();
    });

    it('does not trust a role hint or platform flag without a signed-in actor', async () => {
        useAuthStore.setState({ me: { ...actor('org-1'), userId: null, platformAdmin: true } });
        openSettings('/settings/members');
        expect(await screen.findByRole('heading', { name: 'Profile' })).toBeVisible();
        expect(mocks.membersRendered).not.toHaveBeenCalled();
    });

    it('remounts member settings when organization or account changes and removes them on permission loss', async () => {
        openSettings('/settings/members');
        fireEvent.change(screen.getByRole('textbox', { name: 'New member' }), { target: { value: 'private draft' } });
        switchActor(actor('org-2'));
        expect(screen.getByRole('textbox', { name: 'New member' })).toHaveValue('');
        fireEvent.change(screen.getByRole('textbox', { name: 'New member' }), { target: { value: 'second draft' } });
        switchActor(actor('org-2', 'ORGANIZATION_ADMIN', 'user-2'));
        expect(screen.getByRole('textbox', { name: 'New member' })).toHaveValue('');
        switchActor(actor('org-2', 'MEMBER', 'user-2'));
        expect(screen.queryByRole('textbox', { name: 'New member' })).not.toBeInTheDocument();
        expect(await screen.findByRole('heading', { name: 'Profile' })).toBeVisible();
    });

    it('drops a pending branding response after an organization switch without updating global appearance', async () => {
        const pending = deferred<OrgAppearance>();
        vi.mocked(orgAppearanceApi.update).mockReturnValueOnce(pending.promise);
        openSettings('/settings/branding');
        expect(await screen.findByLabelText('Logo URL')).toHaveValue('https://example.test/first');
        fireEvent.click(screen.getByRole('button', { name: 'Save organization branding' }));
        expect(screen.getByRole('button', { name: 'Saving organization branding…' })).toBeDisabled();
        vi.mocked(orgAppearanceApi.get).mockResolvedValueOnce(appearance('https://example.test/second'));
        switchActor(actor('org-2'));
        expect(await screen.findByLabelText('Logo URL')).toHaveValue('https://example.test/second');
        await act(async () => pending.resolve(appearance('https://example.test/late')));
        expect(screen.getByLabelText('Logo URL')).toHaveValue('https://example.test/second');
        expect(mocks.setOrgPolicy).not.toHaveBeenCalled();
        expect(screen.queryByText(/Saved\. Reload/)).not.toBeInTheDocument();
        vi.mocked(orgAppearanceApi.update).mockResolvedValueOnce(appearance('https://example.test/second'));
        fireEvent.click(screen.getByRole('button', { name: 'Save organization branding' }));
        await waitFor(() => expect(mocks.setOrgPolicy).toHaveBeenCalledExactlyOnceWith({ accentPresetId: 'default', lockAccent: false }));
    });

    it('keeps collapsed navigation accessible and identifies the active page', async () => {
        openSettings('/settings/profile');
        const user = userEvent.setup();
        const toggle = screen.getByRole('button', { name: 'Collapse sidebar' });
        expect(toggle).toHaveAttribute('aria-expanded', 'true');
        await user.click(toggle);
        expect(screen.getByRole('button', { name: 'Expand sidebar' })).toHaveAttribute('aria-expanded', 'false');
        expect(screen.getByRole('navigation', { name: 'Settings navigation' })).toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Profile' })).toHaveAttribute('aria-current', 'page');
        await user.click(screen.getByRole('button', { name: 'Members' }));
        expect(screen.getByRole('button', { name: 'Members' })).toHaveAttribute('aria-current', 'page');
        expect(screen.getByRole('button', { name: 'Profile' })).not.toHaveAttribute('aria-current');
        expect(screen.getByRole('textbox', { name: 'New member' })).toBeVisible();
    });
});
