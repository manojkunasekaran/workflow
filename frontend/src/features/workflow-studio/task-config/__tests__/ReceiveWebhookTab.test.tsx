// Should read the rules before creating/updating the test files
import { useState } from 'react';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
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

    it('[Happy] displays configured-secret placeholder and helper note when hasInboundSecret is true and secret is unset', () => {
        const webhook: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: true,
            },
        };
        const onChange = vi.fn();
        render(<ReceiveWebhookTab workflowId="wf-1" webhook={webhook} onChange={onChange} />);
        openSecurity();

        const input = screen.getByTestId('webhook-inbound-secret-input') as HTMLInputElement;
        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Secret configured (enter new value to replace)');
        expect(screen.getByTestId('inbound-secret-configured-hint')).toHaveTextContent(
            'Leave blank to keep it',
        );

        fireEvent.change(input, { target: { value: 'new-signing-secret' } });
        expect(onChange).toHaveBeenCalledWith(
            expect.objectContaining({
                inbound: expect.objectContaining({ secret: 'new-signing-secret' }),
            }),
        );
    });

    it('[Edge] treats masked bullet secret placeholder (including whitespace-padded) as unset in the input display', () => {
        const webhook: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: true,
                secret: '  ••••••••  ',
            },
        };
        render(<ReceiveWebhookTab workflowId="wf-1" webhook={webhook} onChange={() => {}} />);
        openSecurity();

        const input = screen.getByTestId('webhook-inbound-secret-input') as HTMLInputElement;
        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Secret configured (enter new value to replace)');
        expect(screen.getByTestId('inbound-secret-configured-hint')).toBeInTheDocument();
    });

    it('[Happy] preserves leading asterisk when typing a real secret character by character', async () => {
        const user = userEvent.setup();
        let latestSecret: string | undefined;
        function ControlledHarness() {
            const [webhook, setWebhook] = useState<WebhookConfig>({
                ...createDefaultWebhookConfig(),
                inbound: {
                    verificationMode: 'HMAC_SHA256',
                    hasInboundSecret: true,
                    secret: '••••••••',
                },
            });
            return (
                <ReceiveWebhookTab
                    workflowId="wf-1"
                    webhook={webhook}
                    onChange={(next) => {
                        latestSecret = next.inbound?.secret;
                        setWebhook(next);
                    }}
                />
            );
        }

        render(<ControlledHarness />);
        openSecurity();

        const input = screen.getByTestId('webhook-inbound-secret-input') as HTMLInputElement;
        await user.type(input, '*mySecret123');

        expect(input.value).toBe('*mySecret123');
        expect(latestSecret).toBe('*mySecret123');
    });

    it('[Negative] ignores whitespace-only secret input and preserves configured-secret hint', async () => {
        const user = userEvent.setup();
        const onChange = vi.fn();
        const webhook: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: true,
                secret: '••••••••',
            },
        };

        render(<ReceiveWebhookTab workflowId="wf-1" webhook={webhook} onChange={onChange} />);
        openSecurity();

        const input = screen.getByTestId('webhook-inbound-secret-input') as HTMLInputElement;
        await user.type(input, '   ');

        expect(onChange).toHaveBeenLastCalledWith(
            expect.objectContaining({
                inbound: expect.objectContaining({ secret: undefined }),
            }),
        );
        expect(screen.getByTestId('inbound-secret-configured-hint')).toBeInTheDocument();
    });

    it('[Negative] does not render configured-secret hint when hasInboundSecret is false and secret is empty or whitespace', () => {
        const emptyWebhook: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: false,
                secret: '',
            },
        };
        const { rerender } = render(
            <ReceiveWebhookTab workflowId="wf-1" webhook={emptyWebhook} onChange={() => {}} />,
        );
        openSecurity();

        const input = screen.getByTestId('webhook-inbound-secret-input') as HTMLInputElement;
        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Your signing secret');
        expect(screen.queryByTestId('inbound-secret-configured-hint')).not.toBeInTheDocument();

        const whitespaceWebhook: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: false,
                secret: '   ',
            },
        };
        rerender(
            <ReceiveWebhookTab workflowId="wf-1" webhook={whitespaceWebhook} onChange={() => {}} />,
        );

        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Your signing secret');
        expect(screen.queryByTestId('inbound-secret-configured-hint')).not.toBeInTheDocument();
    });

    it('[Edge] resets secretEditState across wf-1 -> wf-2 -> wf-1 round-trip so server-masked asterisks remain hidden', async () => {
        const user = userEvent.setup();
        const wf1Persisted: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: true,
                secret: '****',
            },
        };
        const wf2Persisted: WebhookConfig = {
            ...createDefaultWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: true,
                secret: '••••••••',
            },
        };

        const { rerender } = render(
            <ReceiveWebhookTab workflowId="wf-1" webhook={wf1Persisted} onChange={() => {}} />,
        );
        openSecurity();

        const input = screen.getByTestId('webhook-inbound-secret-input') as HTMLInputElement;
        await user.type(input, '****');

        rerender(<ReceiveWebhookTab workflowId="wf-2" webhook={wf2Persisted} onChange={() => {}} />);
        expect(input.value).toBe('');

        rerender(<ReceiveWebhookTab workflowId="wf-1" webhook={wf1Persisted} onChange={() => {}} />);
        expect(input.value).toBe('');
        expect(screen.getByTestId('inbound-secret-configured-hint')).toBeInTheDocument();
    });
});
