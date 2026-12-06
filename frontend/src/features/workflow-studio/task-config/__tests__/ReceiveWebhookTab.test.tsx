import { describe, it, expect, vi, beforeEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ReceiveWebhookTab, createDefaultWebhookConfig } from '../ReceiveWebhookTab';
import { orgWebhookSettingsApi } from '@/api/orgWebhookSettingsApi';
import type { WebhookConfig } from '@/types/api';

vi.mock('@/api/webhookTriggerApi', () => ({
    webhookTriggerApi: {
        getWebhookState: vi.fn(),
        getLogs: vi.fn().mockResolvedValue({
            content: [],
            totalElements: 0,
            totalPages: 0,
            number: 0,
            size: 10,
        }),
    },
}));

vi.mock('@/api/orgWebhookSettingsApi', () => ({
    orgWebhookSettingsApi: {
        get: vi.fn(),
        update: vi.fn(),
    },
}));

const openWebhook = (): WebhookConfig => ({
    ...createDefaultWebhookConfig(),
    inbound: { verificationMode: 'NONE', ignoreDuplicates: false },
});

const openSecurity = () => {
    fireEvent.click(screen.getByRole('button', { name: /Security/ }));
};

describe('ReceiveWebhookTab', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({ allowOpenWebhooks: true });
    });

    it('renders accept incoming events toggle for new workflow', () => {
        render(
            <ReceiveWebhookTab
                workflowId="NEW_WORKFLOW"
                webhook={createDefaultWebhookConfig()}
                onChange={() => {}}
            />,
        );
        expect(screen.getByText('Accept incoming events')).toBeInTheDocument();
        expect(screen.getByText(/Save the workflow to generate your URL/)).toBeInTheDocument();
    });

    it('does not show old webhooks URL pattern', () => {
        render(
            <ReceiveWebhookTab
                workflowId="wf-1"
                webhook={createDefaultWebhookConfig()}
                onChange={() => {}}
            />,
        );
        expect(screen.queryByDisplayValue(/\/webhooks\//)).not.toBeInTheDocument();
    });

    it('defaults new webhooks to a verified HMAC mode', () => {
        expect(createDefaultWebhookConfig().inbound?.verificationMode).toBe('HMAC_SHA256');
    });

    it('shows the open-webhook banner when the mode is NONE', async () => {
        render(<ReceiveWebhookTab workflowId="wf-1" webhook={openWebhook()} onChange={() => {}} />);

        expect(
            screen.getByText(
                'This webhook is open: anyone who has the URL can trigger it. Keep the URL confidential.',
            ),
        ).toBeInTheDocument();
        await waitFor(() => expect(orgWebhookSettingsApi.get).toHaveBeenCalled());
    });

    it('does not show the banner for a verified mode', () => {
        render(
            <ReceiveWebhookTab
                workflowId="wf-1"
                webhook={createDefaultWebhookConfig()}
                onChange={() => {}}
            />,
        );

        expect(screen.queryByText(/This webhook is open/)).not.toBeInTheDocument();
    });

    it('enables the NONE option when the organization allows open webhooks', async () => {
        render(<ReceiveWebhookTab workflowId="wf-1" webhook={createDefaultWebhookConfig()} onChange={() => {}} />);
        openSecurity();

        await waitFor(() => expect(orgWebhookSettingsApi.get).toHaveBeenCalled());
        expect(screen.getByRole('radio', { name: /^None/ })).toBeEnabled();
        expect(screen.queryByText(/Turned off for your organization/)).not.toBeInTheDocument();
    });

    it('disables the NONE option with an explanation when the organization disallows it', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockResolvedValue({ allowOpenWebhooks: false });
        render(<ReceiveWebhookTab workflowId="wf-1" webhook={createDefaultWebhookConfig()} onChange={() => {}} />);
        openSecurity();

        expect(await screen.findByText(/Turned off for your organization/)).toBeInTheDocument();
        expect(screen.getByRole('radio', { name: /^None/ })).toBeDisabled();
        expect(screen.getByRole('radio', { name: /Signature/ })).toBeEnabled();
    });

    it('fails closed when the organization setting cannot be read', async () => {
        vi.mocked(orgWebhookSettingsApi.get).mockRejectedValue(new Error('network'));
        render(<ReceiveWebhookTab workflowId="wf-1" webhook={createDefaultWebhookConfig()} onChange={() => {}} />);
        openSecurity();

        expect(await screen.findByText(/Turned off for your organization/)).toBeInTheDocument();
        expect(screen.getByRole('radio', { name: /^None/ })).toBeDisabled();
    });
});
