import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { IntegrationCredential } from '@/types/api';
import { connectionApi } from '@/api/connectionApi';
import { TaskFieldRenderer } from '../TaskFieldRenderer';
import { agentsTaskPlugin } from '../../task-type-schema/plugins/agentsTaskPlugin';
import { useAuthStore } from '@/auth/authStore';
import { useOrganizationStore } from '@/organization/organizationStore';

vi.mock('@/api/connectionApi', () => ({
    connectionApi: { getAll: vi.fn(), create: vi.fn(), update: vi.fn() },
}));
vi.mock('@/features/settings/components/ConnectorConnectionPanel', () => ({
    ConnectorConnectionPanel: ({ open, onSave, allowedConnectorIds }: {
        open: boolean; onSave: (credential: IntegrationCredential) => Promise<void>;
        allowedConnectorIds?: readonly string[];
    }) => open ? <div>
        <span>{allowedConnectorIds?.join(',')}</span>
        <button onClick={() => void onSave({ name: 'Wrong', type: 'BEARER_TOKEN', credentialScope: 'PERSONAL' })}>Create incompatible</button>
        <button onClick={() => void onSave({ name: 'New Gemini', type: 'API_KEY', connectorId: 'gemini', credentialScope: 'PERSONAL' })}>Create supported</button>
    </div> : null,
}));

const providers = ['openai', 'anthropic', 'gemini', 'azure_openai', 'groq', 'mistral'];
const connections: IntegrationCredential[] = providers.map(connectorId => ({
    id: connectorId, name: connectorId, connectorId, type: 'API_KEY',
    credentialScope: 'PERSONAL', organizationId: 'org', userId: 'user',
}));
const field = agentsTaskPlugin.fields.find(field => field.key === 'credentialId')!;
const renderField = (value?: string, onChange = vi.fn()) => render(
    <TaskFieldRenderer field={field} parameters={{credentialId: value}} onChange={onChange}/>,
);

beforeEach(() => {
    vi.clearAllMocks();
    useAuthStore.setState({ me: { userId: 'user', platformAdmin: true, signInRequired: false, organizations: [] } });
    useOrganizationStore.setState({ currentOrganizationId: 'org' });
    vi.mocked(connectionApi.getAll).mockResolvedValue(connections);
    HTMLElement.prototype.hasPointerCapture = vi.fn();
    HTMLElement.prototype.releasePointerCapture = vi.fn();
    HTMLElement.prototype.scrollIntoView = vi.fn();
});

describe('AI connection editor', () => {
    it.each(providers)('supports an owned %s provider connection', async (provider) => {
        renderField(provider);
        await waitFor(() => expect(screen.getByRole('combobox', {name: 'Connection'})).toHaveTextContent(provider));
        expect(screen.getByText(/background runs require an organization-shared/)).toBeInTheDocument();
    });

    it.each([
        {id:'legacy', name:'Generic', type:'API_KEY', credentialScope:'PERSONAL', organizationId:'org', userId:'user'},
        {...connections[0], id:'legacy', credentialScope:'PLATFORM'},
        {...connections[0], id:'legacy', organizationId:'other'},
        {...connections[0], id:'legacy', userId:'other'},
    ] as IntegrationCredential[])('retains but flags an incompatible selection (%j)', async (credential) => {
        vi.mocked(connectionApi.getAll).mockResolvedValue([...connections, credential]);
        const onChange = vi.fn();
        renderField('legacy', onChange);
        expect(await screen.findByText(/Saved connection is unavailable or incompatible/)).toBeInTheDocument();
        expect(screen.getByRole('combobox')).toHaveAttribute('aria-invalid', 'true');
        expect(onChange).not.toHaveBeenCalled();
    });

    it('accepts organization-shared connections without an individual owner', async () => {
        vi.mocked(connectionApi.getAll).mockResolvedValue([{...connections[0], credentialScope:'ORG_SHARED', userId:undefined}]);
        renderField('openai');
        await waitFor(() => expect(screen.getByRole('combobox')).toHaveTextContent('Organization shared'));
    });

    it('requires a selection and keeps stale ids visible as migration warnings', async () => {
        const onChange = vi.fn();
        renderField('missing', onChange);
        expect(await screen.findByText(/Saved connection is unavailable or incompatible/)).toBeInTheDocument();
        expect(onChange).not.toHaveBeenCalled();
        expect(field.required).toBe(true);
        const errors: Record<string,string> = {};
        agentsTaskPlugin.validate!({ credentialId: ' ' }, undefined, errors);
        expect(errors.credentialId).toBeTruthy();
    });

    it('restricts panel options and refuses to create incompatible credentials', async () => {
        renderField();
        fireEvent.click(screen.getByRole('button', {name:'New'}));
        expect(screen.getByText(providers.join(','))).toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', {name:'Create incompatible'}));
        expect(await screen.findByText(/new connection is not eligible/)).toBeInTheDocument();
        expect(connectionApi.create).not.toHaveBeenCalled();
    });

    it('selects a newly created connection only if scoped reload confirms eligibility', async () => {
        const onChange = vi.fn();
        const saved = {...connections[2], id:'new', name:'New Gemini'};
        vi.mocked(connectionApi.create).mockResolvedValue(saved);
        renderField('openai', onChange);
        await waitFor(() => expect(screen.getByRole('combobox')).toHaveTextContent('openai'));
        vi.mocked(connectionApi.getAll).mockResolvedValue([...connections, saved]);
        fireEvent.click(screen.getByRole('button', {name:'New'}));
        fireEvent.click(screen.getByRole('button', {name:'Create supported'}));
        await waitFor(() => expect(onChange).toHaveBeenCalledWith({credentialId:'new'}));
    });

    it('does not replace a saved value if the new id is absent from the scoped reload', async () => {
        const onChange = vi.fn();
        vi.mocked(connectionApi.create).mockResolvedValue({...connections[2], id: 'not-visible'});
        renderField('openai', onChange);
        await waitFor(() => expect(screen.getByRole('combobox')).toHaveTextContent('openai'));
        fireEvent.click(screen.getByRole('button', {name:'New'}));
        fireEvent.click(screen.getByRole('button', {name:'Create supported'}));
        expect(await screen.findByText(/new connection is not eligible/)).toBeInTheDocument();
        expect(onChange).not.toHaveBeenCalled();
    });

    it('maintains multiple ordinary credential type filters without AI ownership restrictions', async () => {
        vi.mocked(connectionApi.getAll).mockResolvedValue([{id:'smtp',name:'SMTP',type:'SMTP'},{id:'bearer',name:'Bearer',type:'BEARER_TOKEN'}]);
        render(<TaskFieldRenderer field={{key:'credentialId',label:'Legacy',type:'credential',filterTypes:['SMTP','BEARER_TOKEN']}} parameters={{credentialId:'bearer'}} onChange={vi.fn()}/>);
        await waitFor(() => expect(screen.getByRole('combobox')).toHaveTextContent('Bearer'));
    });
});
