import axios from 'axios';
import { API_BASE_URL } from '@/api/config';

export type OrgWebhookSettings = {
  allowOpenWebhooks: boolean;
  configuredAllowOpenWebhooks?: boolean;
  openWebhooksAvailable?: boolean;
  openWebhooksUnavailableReason?: string;
};

export const orgWebhookSettingsApi = {
  get: async (): Promise<OrgWebhookSettings> => {
    const { data } = await axios.get<OrgWebhookSettings>(`${API_BASE_URL}/settings/org-webhooks`);
    return data;
  },
  update: async (payload: OrgWebhookSettings): Promise<OrgWebhookSettings> => {
    const { data } = await axios.put<OrgWebhookSettings>(
      `${API_BASE_URL}/settings/org-webhooks`,
      payload,
    );
    return data;
  },
};
