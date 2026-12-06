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

        const toggle = await screen.findByRole('switch', { name: /Allow open webhooks/ });
        expect(toggle).toHaveAttribute('aria-checked', 'false');
    });

    it('turns open webhooks on through the API', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({ allowOpenWebhooks: false });
        vi.mocked(orgWebhookSettingsApi.update).mockResolvedValue({ allowOpenWebhooks: true });
        render(<OrgWebhookSettings />);

        fireEvent.click(await screen.findByRole('switch', { name: /Allow open webhooks/ }));

        await waitFor(() =>
            expect(orgWebhookSettingsApi.update).toHaveBeenCalledWith({ allowOpenWebhooks: true }),
        );
        expect(await screen.findByText('Webhook security settings saved.')).toBeInTheDocument();
    });

    it('explains the refusal when a non-administrator tries to change it', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({ allowOpenWebhooks: false });
        const forbidden = Object.assign(new Error('Forbidden'), {
            isAxiosError: true,
            response: { status: 403 },
        });
        vi.mocked(orgWebhookSettingsApi.update).mockRejectedValue(forbidden);
        render(<OrgWebhookSettings />);

        fireEvent.click(await screen.findByRole('switch', { name: /Allow open webhooks/ }));

        expect(
            await screen.findByText('Only organization administrators can change webhook security settings.'),
        ).toBeInTheDocument();
        expect(screen.getByRole('switch', { name: /Allow open webhooks/ })).toHaveAttribute('aria-checked', 'false');
    });
});
