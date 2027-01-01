// Should read the rules before creating/updating the test files
import { useState } from 'react';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SubscribeTriggerTab, createDefaultSubscribeWebhookConfig } from '../SubscribeTriggerTab';
import type { WebhookConfig } from '@/types/api';

vi.mock('@/api/subscribeTriggerApi', () => ({
    subscribeTriggerApi: {
        getState: vi.fn(),
        getLogs: vi.fn().mockResolvedValue({
            content: [],
            totalElements: 0,
            totalPages: 0,
            number: 0,
            size: 10,
        }),
        testSubscribe: vi.fn(),
    },
}));

vi.mock('@/api/connectorApi', () => ({
    connectorApi: {
        list: vi.fn().mockResolvedValue([]),
    },
}));

vi.mock('@/features/workflow-studio/task-config/TaskFieldRenderer', () => ({
    TaskFieldRenderer: ({ field }: { field: { label: string } }) => (
        <div data-testid={`field-${field.label}`}>{field.label}</div>
    ),
}));

describe('SubscribeTriggerTab', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('renders wizard steps for new workflow', () => {
        render(
            <SubscribeTriggerTab
                workflowId="NEW_WORKFLOW"
                webhook={createDefaultSubscribeWebhookConfig()}
                onChange={() => {}}
            />,
        );
        expect(screen.getByText('1. What to watch')).toBeInTheDocument();
        expect(screen.getByText(/We'll register automatically/)).toBeInTheDocument();
        expect(screen.getByText('Test registration')).toBeInTheDocument();
    });

    it('[Happy] shows configured-secret placeholder and hint in Advanced verification when hasInboundSecret is true', () => {
        const webhook: WebhookConfig = {
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HMAC_SHA256',
                hasInboundSecret: true,
                secret: '••••••••',
            },
        };
        render(<SubscribeTriggerTab workflowId="wf-1" webhook={webhook} onChange={() => {}} />);

        fireEvent.click(screen.getByRole('button', { name: /Advanced/ }));

        const input = screen.getByTestId('subscribe-inbound-secret-input') as HTMLInputElement;
        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Secret configured (enter new value to replace)');
        expect(screen.getByTestId('inbound-secret-configured-hint')).toHaveTextContent(
            'Leave blank to keep it',
        );
    });

    it('[Happy] preserves leading asterisk when typing a real secret character by character', async () => {
        const user = userEvent.setup();
        let latestSecret: string | undefined;
        function ControlledHarness() {
            const [webhook, setWebhook] = useState<WebhookConfig>({
                ...createDefaultSubscribeWebhookConfig(),
                inbound: {
                    verificationMode: 'HEADER_SECRET',
                    hasInboundSecret: true,
                    secret: '••••••••',
                },
            });
            return (
                <SubscribeTriggerTab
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
        fireEvent.click(screen.getByRole('button', { name: /Advanced/ }));

        const input = screen.getByTestId('subscribe-inbound-secret-input') as HTMLInputElement;
        await user.type(input, '*subSecret99');

        expect(input.value).toBe('*subSecret99');
        expect(latestSecret).toBe('*subSecret99');
    });

    it('[Edge] hides whitespace-padded masked placeholder while keeping configured-secret hint', () => {
        const webhook: WebhookConfig = {
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: true,
                secret: '  ••••••••  ',
            },
        };
        render(<SubscribeTriggerTab workflowId="wf-1" webhook={webhook} onChange={() => {}} />);

        fireEvent.click(screen.getByRole('button', { name: /Advanced/ }));

        const input = screen.getByTestId('subscribe-inbound-secret-input') as HTMLInputElement;
        expect(input.value).toBe('');
        expect(screen.getByTestId('inbound-secret-configured-hint')).toBeInTheDocument();
    });

    it('[Negative] ignores whitespace-only secret input and preserves configured-secret hint', async () => {
        const user = userEvent.setup();
        const onChange = vi.fn();
        const webhook: WebhookConfig = {
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: true,
                secret: '••••••••',
            },
        };
        render(<SubscribeTriggerTab workflowId="wf-1" webhook={webhook} onChange={onChange} />);

        fireEvent.click(screen.getByRole('button', { name: /Advanced/ }));

        const input = screen.getByTestId('subscribe-inbound-secret-input') as HTMLInputElement;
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
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: false,
                secret: '',
            },
        };
        const { rerender } = render(
            <SubscribeTriggerTab workflowId="wf-1" webhook={emptyWebhook} onChange={() => {}} />,
        );
        fireEvent.click(screen.getByRole('button', { name: /Advanced/ }));

        const input = screen.getByTestId('subscribe-inbound-secret-input') as HTMLInputElement;
        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Secret');
        expect(screen.queryByTestId('inbound-secret-configured-hint')).not.toBeInTheDocument();

        const whitespaceWebhook: WebhookConfig = {
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: false,
                secret: '   ',
            },
        };
        rerender(
            <SubscribeTriggerTab workflowId="wf-1" webhook={whitespaceWebhook} onChange={() => {}} />,
        );

        expect(input.value).toBe('');
        expect(input.placeholder).toBe('Secret');
        expect(screen.queryByTestId('inbound-secret-configured-hint')).not.toBeInTheDocument();
    });

    it('[Edge] resets secretEditState across wf-1 -> wf-2 -> wf-1 round-trip so server-masked asterisks remain hidden', async () => {
        const user = userEvent.setup();
        const wf1Persisted: WebhookConfig = {
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: true,
                secret: '****',
            },
        };
        const wf2Persisted: WebhookConfig = {
            ...createDefaultSubscribeWebhookConfig(),
            inbound: {
                verificationMode: 'HEADER_SECRET',
                hasInboundSecret: true,
                secret: '••••••••',
            },
        };

        const { rerender } = render(
            <SubscribeTriggerTab workflowId="wf-1" webhook={wf1Persisted} onChange={() => {}} />,
        );
        fireEvent.click(screen.getByRole('button', { name: /Advanced/ }));

        const input = screen.getByTestId('subscribe-inbound-secret-input') as HTMLInputElement;
        await user.type(input, '****');

        rerender(<SubscribeTriggerTab workflowId="wf-2" webhook={wf2Persisted} onChange={() => {}} />);
        expect(input.value).toBe('');

        rerender(<SubscribeTriggerTab workflowId="wf-1" webhook={wf1Persisted} onChange={() => {}} />);
        expect(input.value).toBe('');
        expect(screen.getByTestId('inbound-secret-configured-hint')).toBeInTheDocument();
    });
});
