import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { connectionApi } from '@/api/connectionApi';
import type { IntegrationCredential } from '@/types/api';
import { Button } from '@/components/ui/button';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { ConnectorConnectionPanel } from '@/features/settings/components/ConnectorConnectionPanel';
import { PlusCircle, AlertCircle } from 'lucide-react';
import { useAuthStore } from '@/auth/authStore';
import { useOrganizationStore } from '@/organization/organizationStore';

function matchesCredentialTypes(credential: IntegrationCredential, types?: readonly string[]) {
    return !types?.length || types.some(type => type.startsWith('CONNECTOR:')
        ? credential.connectorId === type.slice('CONNECTOR:'.length)
        : credential.type === type);
}

interface ConnectionSelectFieldProps {
    value?: string;
    onChange: (value: string) => void;
    connectorId?: string; // Optional: restrict to specific connector
    authType?: string;
    label?: ReactNode;
    description?: string;
    id?: string;
    error?: string;
    filterType?: string;
    filterTypes?: readonly string[];
    credentialPolicy?: 'AI_BYOK';
    required?: boolean;
}

export function ConnectionSelectField({
    value,
    onChange,
    connectorId,
    authType,
    label = 'Credential',
    description,
    id,
    error,
    filterType,
    filterTypes,
    credentialPolicy,
    required
}: ConnectionSelectFieldProps) {
    const [credentials, setCredentials] = useState<IntegrationCredential[]>([]);
    const [isLoading, setIsLoading] = useState(true);
    const [isDialogOpen, setIsDialogOpen] = useState(false);
    const loadGenerationRef = useRef(0);

    const [loadError, setLoadError] = useState(false);
    const [selectionError, setSelectionError] = useState(false);
    const userId = useAuthStore(s => s.me?.userId);
    const organizationId = useOrganizationStore(s => s.currentOrganizationId);
    const aiByok = credentialPolicy === 'AI_BYOK';

    const matchesTypes = useCallback((cred: IntegrationCredential) =>
        (!connectorId || cred.connectorId === connectorId) &&
        (!authType || cred.type === authType) &&
        (!filterType || matchesCredentialTypes(cred, [filterType])) &&
        matchesCredentialTypes(cred, filterTypes) && (!aiByok || !!filterTypes?.length),
    [connectorId, authType, filterType, filterTypes, aiByok]);

    const isEligible = useCallback((cred: IntegrationCredential) =>
        matchesTypes(cred) && (!aiByok || (
            !!organizationId && cred.organizationId === organizationId &&
            (cred.credentialScope === 'ORG_SHARED' ||
                (cred.credentialScope === 'PERSONAL' && !!userId && cred.userId === userId))
        )), [matchesTypes, aiByok, organizationId, userId]);

    const reloadCredentials = useCallback(async () => {
        const loadId = ++loadGenerationRef.current;
        setIsLoading(true);
        setLoadError(false);
        try {
            const data = await connectionApi.getAll(connectorId);
            if (loadId !== loadGenerationRef.current) return [];
            const filtered = data.filter(isEligible);
            setCredentials(filtered);
            return filtered;
        } catch {
            if (loadId === loadGenerationRef.current) {
                setCredentials([]);
                setLoadError(true);
            }
            return [];
        } finally {
            if (loadId === loadGenerationRef.current) setIsLoading(false);
        }
    }, [connectorId, isEligible]);

    const activeLoader = useRef<typeof reloadCredentials | null>(null);
    useEffect(() => {
        activeLoader.current = reloadCredentials;
        void reloadCredentials();
        return () => {
            activeLoader.current = null;
            ++loadGenerationRef.current;
        };
    }, [reloadCredentials]);

    const selectSaved = async (id?: string) => {
        if (activeLoader.current !== reloadCredentials) return;
        const available = await reloadCredentials();
        if (activeLoader.current !== reloadCredentials) return;
        if (id && available.some(cred => cred.id === id)) {
            onChange(id);
            setSelectionError(false);
        } else {
            setSelectionError(true);
        }
    };

    const handleSave = async (cred: IntegrationCredential) => {
        if (activeLoader.current !== reloadCredentials) return;
        if (aiByok && (!matchesTypes(cred) ||
            (cred.credentialScope !== 'PERSONAL' && cred.credentialScope !== 'ORG_SHARED'))) {
            setSelectionError(true);
            setIsDialogOpen(false);
            return;
        }
        const generation = loadGenerationRef.current;
        const saved = cred.id ? await connectionApi.update(cred.id, cred) : await connectionApi.create(cred);
        if (generation !== loadGenerationRef.current) return;
        await selectSaved(saved.id);
        setIsDialogOpen(false);
    };

    const availableCredentials = credentials.filter(isEligible);
    const allowedConnectorIds = aiByok
        ? (filterTypes ?? []).filter(type => type.startsWith('CONNECTOR:')).map(type => type.slice('CONNECTOR:'.length))
        : undefined;
    const selectedCred = availableCredentials.find(c => c.id === value);
    const hasError = selectedCred?.connectionStatus === 'EXPIRED' || selectedCred?.connectionStatus === 'REVOKED';

    const unavailable = aiByok && !!value && !selectedCred && !isLoading && !loadError;
    const invalid = !!error || hasError || unavailable || selectionError || loadError;

    return (
        <div className="space-y-2">
            <div className="flex justify-between items-center">
                <label htmlFor={id} className="text-sm font-medium leading-none peer-disabled:cursor-not-allowed peer-disabled:opacity-70">
                    {label}
                </label>
                <Button type="button" variant="ghost" size="sm" className="h-6 px-2 text-xs" onClick={() => setIsDialogOpen(true)}>
                    <PlusCircle className="mr-1 h-3 w-3" />
                    New
                </Button>
            </div>
            
            {description && <p id={id ? `${id}-connection-description` : undefined} className="text-xs text-muted-foreground">{description}</p>}

            <div className="space-y-1">
                <Select 
                    value={aiByok && !selectedCred ? '' : (value || '')}
                    onValueChange={(next) => {
                        if (!aiByok || availableCredentials.some(cred => cred.id === next)) {
                            setSelectionError(false);
                            onChange(next);
                        }
                    }}
                    required={required}
                    disabled={isLoading || availableCredentials.length === 0}
                >
                    <SelectTrigger id={id} aria-invalid={invalid} aria-describedby={id ? `${id}-connection-message${description ? ` ${id}-connection-description` : ''}` : undefined} className={invalid ? 'border-destructive' : ''}>
                        <SelectValue placeholder={
                            isLoading ? "Loading credentials..." : 
                            availableCredentials.length === 0 ? "No credentials available" :
                            "Select a credential..."
                        } />
                    </SelectTrigger>
                    <SelectContent>
                        {availableCredentials.map((cred) => (
                            <SelectItem key={cred.id} value={cred.id!}>
                                <div className="flex items-center">
                                    <span>{cred.name}</span>
                                    {aiByok && <span className="ml-2 text-xs text-muted-foreground">({cred.credentialScope === 'ORG_SHARED' ? 'Organization shared' : 'Personal'})</span>}
                                    {cred.connectedAs && <span className="ml-2 text-xs text-muted-foreground">({cred.connectedAs})</span>}
                                    {cred.connectionStatus === 'EXPIRED' && <AlertCircle className="ml-2 h-3 w-3 text-destructive" />}
                                </div>
                            </SelectItem>
                        ))}
                    </SelectContent>
                </Select>
                <div id={id ? `${id}-connection-message` : undefined} aria-live="polite">
                {loadError && <div className="flex items-center gap-2"><p className="text-xs text-destructive">Unable to load connections.</p><Button type="button" variant="ghost" size="sm" onClick={() => void reloadCredentials()}>Retry</Button></div>}
                {unavailable && <p className="text-xs text-destructive">Saved connection is unavailable or incompatible. Replace it with an eligible AI provider connection before running this task; the saved draft value has not been removed.</p>}
                {selectionError && <p className="text-xs text-destructive">The new connection is not eligible for this field. Select an available connection instead.</p>}
                {hasError && (
                    <p className="text-xs text-destructive flex items-center">
                        <AlertCircle className="h-3 w-3 mr-1" />
                        This credential has {selectedCred?.connectionStatus?.toLowerCase()}. Please re-authenticate it in Settings.
                    </p>
                )}
                {error && !hasError && (
                    <p className="text-[0.8rem] font-medium text-destructive">
                        {error}
                    </p>
                )}
                </div>
            </div>

            <ConnectorConnectionPanel
                open={isDialogOpen}
                onOpenChange={setIsDialogOpen}
                preselectedConnectorId={connectorId}
                allowedConnectorIds={allowedConnectorIds}
                onSave={handleSave}
                onOAuthSuccess={async (result) => {
                    await selectSaved(result.credentialId);
                }}
            />
        </div>
    );
}
