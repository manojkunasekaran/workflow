import { forwardRef, useCallback, useEffect, useImperativeHandle, useLayoutEffect, useRef, useState } from 'react';
import { useAuthStore } from '@/auth/authStore';
import { credentialApi } from '@/api/credentialApi';
import { connectorApi, type ConnectorManifest } from '@/api/connectorApi';
import type { IntegrationCredential } from '@/types/api';
import { Button } from '@/components/ui/button';
import { ErrorBanner } from '@/components/ui/error-banner';
import { KeyRound, Plus, Trash2, Edit2 } from 'lucide-react';
import { ConnectorConnectionPanel } from './ConnectorConnectionPanel';
import { renderCredentialTypeIcon } from './credentialTypeIcon';
import { EmptyState } from '@/components/ui/empty-state';
import { LoaderState } from '@/components/ui/loader-state';
import { SearchInput } from '@/components/ui/search-input';
import { ViewToggle } from '@/components/ui/view-toggle';
import { CredentialCard } from './CredentialCard';
import { ConnectorIconDisplay } from '@/features/integrations/components/ConnectorIconDisplay';
import {
    Table,
    TableBody,
    TableCell,
    TableHead,
    TableHeader,
    TableRow,
} from '@/components/ui/table';

export interface CredentialsListHandle {
    refresh: () => Promise<void>;
    openCreate: () => void;
}

export interface CredentialsListProps {
    connectorId?: string;
    hideFilters?: boolean;
}

export const CredentialsList = forwardRef<CredentialsListHandle, CredentialsListProps>(function CredentialsList(props, ref) {
    const userId = useAuthStore((state) => state.me?.userId ?? null);
    const organizationId = useAuthStore((state) => state.me?.activeOrganizationId ?? null);
    // Scope changes synchronously discard rows, dialog state, and sensitive draft inputs.
    return <ScopedCredentialsList key={JSON.stringify([userId, organizationId, props.connectorId ?? null])}
        {...props} userId={userId} organizationId={organizationId} ref={ref} />;
});

type ScopedCredentialsListProps = CredentialsListProps & {
    userId: string | null;
    organizationId: string | null;
};

const ScopedCredentialsList = forwardRef<CredentialsListHandle, ScopedCredentialsListProps>(function ScopedCredentialsList(props, ref) {
    const { connectorId, userId, organizationId } = props;
    const [credentials, setCredentials] = useState<IntegrationCredential[]>([]);
    const [connectors, setConnectors] = useState<Record<string, ConnectorManifest>>({});
    const [isLoading, setIsLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);
    const [isDialogOpen, setIsDialogOpen] = useState(false);
    const [selectedCred, setSelectedCred] = useState<IntegrationCredential | undefined>();
    const [searchQuery, setSearchQuery] = useState('');
    const [viewMode, setViewMode] = useState<'list' | 'grid'>('list');

    const active = useRef(false);
    const generation = useRef(0);
    const isCurrentSession = useCallback(() => {
        const me = useAuthStore.getState().me;
        return active.current && (me?.userId ?? null) === userId
            && (me?.activeOrganizationId ?? null) === organizationId;
    }, [organizationId, userId]);

    useLayoutEffect(() => {
        active.current = true;
        return () => {
            active.current = false;
            generation.current += 1;
        };
    }, []);

    const requestCredentials = useCallback(async () => {
        if (!isCurrentSession()) return;
        const request = ++generation.current;
        const isCurrent = () => isCurrentSession() && generation.current === request;
        try {
            const [credData, connData] = await Promise.all([
                credentialApi.getAll(connectorId),
                connectorApi.list()
            ]);
            if (!isCurrent()) return;
            const connMap = connData.reduce<Record<string, ConnectorManifest>>((acc, curr) => {
                acc[curr.connectorId] = curr;
                return acc;
            }, {});
            setConnectors(connMap);
            setCredentials(credData);
        } catch {
            if (!isCurrent()) return;
            setCredentials([]);
            setConnectors({});
            setError('Unable to load credentials right now. Please try again.');
        } finally {
            if (isCurrent()) setIsLoading(false);
        }
    }, [connectorId, isCurrentSession]);

    useEffect(() => {
        void requestCredentials();
    }, [requestCredentials]);

    const loadCredentials = useCallback(async () => {
        if (!isCurrentSession()) return;
        setIsLoading(true);
        setError(null);
        await requestCredentials();
    }, [isCurrentSession, requestCredentials]);

    const handleSave = async (cred: IntegrationCredential) => {
        if (!isCurrentSession()) throw new Error('Credential context changed.');
        if (cred.id) {
            await credentialApi.update(cred.id, cred);
        } else {
            await credentialApi.create(cred);
        }
        if (isCurrentSession()) await loadCredentials();
    };

    const handleDelete = async (id?: string) => {
        if (!id || !isCurrentSession()) return;
        if (!confirm('Are you sure you want to delete this credential?') || !isCurrentSession()) return;
        try {
            await credentialApi.delete(id);
            if (isCurrentSession()) await loadCredentials();
        } catch {
            if (isCurrentSession()) setError('Unable to confirm credential deletion. Refresh before trying again.');
        }
    };

    const openEdit = (cred: IntegrationCredential) => {
        if (!isCurrentSession()) return;
        setSelectedCred(cred);
        setIsDialogOpen(true);
    };

    const openCreate = useCallback(() => {
        if (!isCurrentSession()) return;
        setSelectedCred(undefined);
        setIsDialogOpen(true);
    }, [isCurrentSession]);

    useImperativeHandle(ref, () => ({
        refresh: loadCredentials,
        openCreate,
    }), [loadCredentials, openCreate]);

    const filteredCredentials = credentials.filter(c => c.name.toLowerCase().includes(searchQuery.toLowerCase()) || c.type.toLowerCase().includes(searchQuery.toLowerCase()));
    const isAppScoped = Boolean(props.connectorId);

    return (
        <div className="space-y-4">
            {error ? (
                <ErrorBanner data-testid="credentials-list-error" message={error} onRetry={loadCredentials} />
            ) : null}

            {!error ? (
            <>
                {isAppScoped ? (
                    <div className="flex items-center justify-between gap-3 mb-2">
                        <div>
                            <h3 className="text-sm font-medium">Credentials for this app</h3>
                            <p className="text-xs text-muted-foreground">Add and manage connection secrets used with this app.</p>
                        </div>
                        <div className="flex flex-wrap items-center gap-2">
                            <Button
                                size="sm"
                                variant="outline"
                                data-testid="add-credential-app-btn"
                                onClick={openCreate}
                            >
                                <Plus className="mr-2 h-4 w-4" />
                                Add credential
                            </Button>
                            <ViewToggle value={viewMode} onChange={setViewMode} />
                        </div>
                    </div>
                ) : null}
                {!props.hideFilters && (
                    <div className="mb-6 flex w-full items-center justify-between">
                        <SearchInput
                            placeholder="Search credentials..."
                            value={searchQuery}
                            onChange={(e) => setSearchQuery(e.target.value)}
                            className="w-72"
                        />
                        <ViewToggle value={viewMode} onChange={setViewMode} />
                    </div>
                )}
                    {isLoading ? (
                        <div role="status" aria-label="Loading credentials"><LoaderState className="py-24" /></div>
                    ) : filteredCredentials.length === 0 ? (
                        <EmptyState
                            icon={KeyRound}
                            description={
                                isAppScoped
                                    ? 'No credentials for this app yet. Use Add credential above.'
                                    : 'No credentials found.'
                            }
                        />
                    ) : viewMode === 'grid' ? (
                        <div className="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3">
                            {filteredCredentials.map((cred) => (
                                <CredentialCard
                                    key={cred.id}
                                    credential={cred}
                                    connector={cred.connectorId ? connectors[cred.connectorId] : undefined}
                                    onEdit={openEdit}
                                    onDelete={handleDelete}
                                />
                            ))}
                        </div>
                    ) : (
                        <div className="border rounded-lg bg-card overflow-hidden">
                            <Table>
                                <TableHeader>
                                    <TableRow>
                                        <TableHead>Name</TableHead>
                                        <TableHead>App</TableHead>
                                        <TableHead>Type</TableHead>
                                        <TableHead>Updated At</TableHead>
                                        <TableHead className="text-right">Actions</TableHead>
                                    </TableRow>
                                </TableHeader>
                                <TableBody>
                                    {filteredCredentials.map((cred) => {
                                        const conn = cred.connectorId ? connectors[cred.connectorId] : undefined;
                                        return (
                                        <TableRow key={cred.id}>
                                            <TableCell className="font-medium">{cred.name}</TableCell>
                                            <TableCell>
                                                {conn ? (
                                                    <div className="flex items-center gap-2">
                                                        <ConnectorIconDisplay icon={conn.icon} name={conn.displayName} size="sm" />
                                                        <span className="text-sm text-muted-foreground">{conn.displayName}</span>
                                                    </div>
                                                ) : (
                                                    <span className="text-muted-foreground text-xs">—</span>
                                                )}
                                            </TableCell>
                                            <TableCell>
                                                <div className="flex items-center gap-2">
                                                    {renderCredentialTypeIcon(cred.type)}
                                                    <span className="text-sm">{cred.type}</span>
                                                </div>
                                            </TableCell>
                                            <TableCell className="text-muted-foreground">
                                                {cred.updatedAt ? new Date(cred.updatedAt).toLocaleString() : 'N/A'}
                                            </TableCell>
                                            <TableCell className="text-right">
                                                <Button variant="ghost" size="icon" aria-label={`Edit ${cred.name}`} onClick={() => openEdit(cred)}>
                                                    <Edit2 className="h-4 w-4" />
                                                </Button>
                                                <Button variant="ghost" size="icon" aria-label={`Delete ${cred.name}`} onClick={() => handleDelete(cred.id)}>
                                                    <Trash2 className="h-4 w-4 text-destructive" />
                                                </Button>
                                            </TableCell>
                                        </TableRow>
                                    )})}
                                </TableBody>
                            </Table>
                        </div>
                    )}
            </>
            ) : null}

            <ConnectorConnectionPanel
                open={isDialogOpen}
                onOpenChange={setIsDialogOpen}
                credential={selectedCred}
                onSave={handleSave}
                onOAuthSuccess={async () => {
                    await loadCredentials();
                }}
                preselectedConnectorId={props.connectorId}
            />
        </div>
    );
});
