import { describe, it, expect, vi, beforeEach } from 'vitest';
import axios from 'axios';
import { orgWebhookSettingsApi } from '@/api/orgWebhookSettingsApi';

vi.mock('axios', () => ({
    default: {
        get: vi.fn(),
        put: vi.fn(),
    },
}));

describe('orgWebhookSettingsApi', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('reads the organization webhook settings', async () => {
        vi.mocked(axios.get).mockResolvedValue({ data: { allowOpenWebhooks: true } });

        const result = await orgWebhookSettingsApi.get();

        expect(axios.get).toHaveBeenCalledWith(expect.stringMatching(/\/settings\/org-webhooks$/));
        expect(result).toEqual({ allowOpenWebhooks: true });
    });

    it('updates the organization webhook settings', async () => {
        vi.mocked(axios.put).mockResolvedValue({ data: { allowOpenWebhooks: false } });

        const result = await orgWebhookSettingsApi.update({ allowOpenWebhooks: false });

        expect(axios.put).toHaveBeenCalledWith(
            expect.stringMatching(/\/settings\/org-webhooks$/),
            { allowOpenWebhooks: false },
        );
        expect(result).toEqual({ allowOpenWebhooks: false });
    });
});
