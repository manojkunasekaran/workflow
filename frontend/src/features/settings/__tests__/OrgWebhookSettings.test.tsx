import { describe, it, expect, vi, beforeEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { OrgWebhookSettings } from '@/features/settings/components/OrgWebhookSettings';
import { orgWebhookSettingsApi } from '@/api/orgWebhookSettingsApi';

vi.mock('@/api/orgWebhookSettingsApi', () => ({
    orgWebhookSettingsApi: {
        get: vi.fn(),
        update: vi.fn(),
    },
}));

describe('OrgWebhookSettings', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('shows the current setting as off by default', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({ allowOpenWebhooks: false });
        render(<OrgWebhookSettings />);

        const toggle = await screen.findByRole('switch', { name: /Stored open-webhook preference/ });
        expect(toggle).toHaveAttribute('aria-checked', 'false');
        expect(toggle).toBeDisabled();
    });

    it('cannot enable unsigned delivery', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({ allowOpenWebhooks: false });
        render(<OrgWebhookSettings />);
        const toggle = await screen.findByRole('switch', { name: /Stored open-webhook preference/ });
        expect(toggle).toBeDisabled();
        fireEvent.click(toggle);
        expect(orgWebhookSettingsApi.update).not.toHaveBeenCalled();
    });

    it('allows explicit revocation of a historical stored preference only', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({
            allowOpenWebhooks: false, configuredAllowOpenWebhooks: true, openWebhooksAvailable: false,
        });
        vi.mocked(orgWebhookSettingsApi.update).mockResolvedValue({
            allowOpenWebhooks: false, configuredAllowOpenWebhooks: false, openWebhooksAvailable: false,
        });
        render(<OrgWebhookSettings />);
        const toggle = await screen.findByRole('switch', { name: /Stored open-webhook preference/ });
        await waitFor(() => expect(toggle).toHaveAttribute('aria-checked', 'true'));
        fireEvent.click(toggle);
        await waitFor(() => expect(orgWebhookSettingsApi.update).toHaveBeenCalledWith({ allowOpenWebhooks: false }));
        expect(await screen.findByText('Webhook security settings saved.')).toBeInTheDocument();
        expect(toggle).toBeDisabled();
    });

    it('explains the refusal when a non-administrator tries to change it', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({
            allowOpenWebhooks: false, configuredAllowOpenWebhooks: true,
        });
        const forbidden = Object.assign(new Error('Forbidden'), {
            isAxiosError: true,
            response: { status: 403 },
        });
        vi.mocked(orgWebhookSettingsApi.update).mockRejectedValue(forbidden);
        render(<OrgWebhookSettings />);

        const toggle = await screen.findByRole('switch', { name: /Stored open-webhook preference/ });
        await waitFor(() => expect(toggle).toHaveAttribute('aria-checked', 'true'));
        fireEvent.click(toggle);

        expect(
            await screen.findByText('Only organization administrators can change webhook security settings.'),
        ).toBeInTheDocument();
        expect(toggle).toHaveAttribute('aria-checked', 'true');
    });
});
