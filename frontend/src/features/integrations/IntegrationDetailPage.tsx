import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import { useAuthStore } from '@/auth/authStore';
import { integrationApi } from '@/api/integrationApi';
import type { Integration, IntegrationInsights, UseCase } from '@/types/api';
import { Button } from '@/components/ui/button';
import { ErrorBanner } from '@/components/ui/error-banner';
import { StatusBadge } from '@/components/ui/status-badge';
import { PageHeader } from '@/layouts/PageHeader';
import { PageBreadcrumb } from '@/layouts/PageBreadcrumb';
import { ArrowRight, Puzzle, Loader2, Plus, Pencil, RefreshCw, Download, RotateCcw } from 'lucide-react';
import { downloadBlob } from '@/features/integrations/lib/downloadBlob';
import { ConnectorIconDisplay } from './components/ConnectorIconDisplay';
import { UseCaseCard } from './components/UseCaseCard';
import { AddUseCaseDialog } from './components/AddUseCaseDialog';
import { EditIntegrationDialog } from './components/EditIntegrationDialog';
import { ConfirmDialog } from '@/components/ui/confirm-dialog';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
    IntegrationInsightsTab,
    type IntegrationInsightsTabHandle,
} from './components/IntegrationInsightsTab';
import { UseCaseInsightsSheet } from './components/UseCaseInsightsSheet';
import { RetryFailedInsightsConfirmDescription } from './components/RetryFailedInsightsConfirmDescription';
import { cn } from '@/lib/utils';

export default function IntegrationDetailPage() {
    const { id } = useParams<{ id: string }>();
    const userId = useAuthStore((state) => state.me?.userId ?? null);
    const organizationId = useAuthStore((state) => state.me?.activeOrganizationId ?? null);
    const scope = JSON.stringify([userId, organizationId, id ?? null]);
    const currentScope = useRef<string | null>(null);
    const mutationLocks = useRef(new Set<string>());
    const [pendingScopes, setPendingScopes] = useState<ReadonlySet<string>>(() => new Set());
    const [refreshVersion, setRefreshVersion] = useState(0);

    useLayoutEffect(() => {
        currentScope.current = scope;
        return () => { currentScope.current = null; };
    }, [scope]);

    const acquireMutation = () => {
        if (currentScope.current !== scope || mutationLocks.current.has(scope)) return false;
        mutationLocks.current.add(scope);
        setPendingScopes(new Set(mutationLocks.current));
        return true;
    };
    const releaseMutation = (obsoleteSession: boolean) => {
        mutationLocks.current.delete(scope);
        if (currentScope.current === null) return;
        setPendingScopes(new Set(mutationLocks.current));
        if (obsoleteSession && currentScope.current === scope) {
            setRefreshVersion((previous) => previous + 1);
        }
    };

    return <ScopedIntegrationDetailPage key={JSON.stringify([scope, refreshVersion])}
        id={id} userId={userId} organizationId={organizationId} mutationPending={pendingScopes.has(scope)}
        acquireMutation={acquireMutation} releaseMutation={releaseMutation} />;
}

interface ScopedIntegrationDetailPageProps {
    id?: string;
    userId: string | null;
    organizationId: string | null;
    mutationPending: boolean;
    acquireMutation: () => boolean;
    releaseMutation: (obsoleteSession: boolean) => void;
}

function ScopedIntegrationDetailPage({ id, userId, organizationId, mutationPending,
    acquireMutation, releaseMutation }: ScopedIntegrationDetailPageProps) {
    const navigate = useNavigate();
    const [integration, setIntegration] = useState<Integration | null>(null);
    const [useCases, setUseCases] = useState<UseCase[]>([]);
    const [isLoading, setIsLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);
    const [addUseCaseOpen, setAddUseCaseOpen] = useState(false);
    const [editIntegrationOpen, setEditIntegrationOpen] = useState(false);
    const [useCaseToRemove, setUseCaseToRemove] = useState<UseCase | null>(null);
    const [isRemoving, setIsRemoving] = useState(false);
    const [activeTab, setActiveTab] = useState('use-cases');
    const [insightsLoading, setInsightsLoading] = useState(true);
    const insightsTabRef = useRef<IntegrationInsightsTabHandle>(null);
    const [useCaseInsightsOpen, setUseCaseInsightsOpen] = useState(false);
    const [useCaseInsightsWorkflowId, setUseCaseInsightsWorkflowId] = useState<string | null>(null);
    const [insightsSnapshot, setInsightsSnapshot] = useState<IntegrationInsights | null>(null);
    const [isExportingInsights, setIsExportingInsights] = useState(false);
    const [retryFailedOpen, setRetryFailedOpen] = useState(false);
    const [isRetryingFailed, setIsRetryingFailed] = useState(false);
    const [insightsActionMessage, setInsightsActionMessage] = useState<string | null>(null);
    const [insightsActionError, setInsightsActionError] = useState<string | null>(null);

    const [mutationError, setMutationError] = useState<string | null>(null);
    const active = useRef(false);
    const generation = useRef(0);
    const exporting = useRef(false);
    const isCurrentSession = useCallback(() => {
        const me = useAuthStore.getState().me;
        return active.current && (me?.userId ?? null) === userId
            && (me?.activeOrganizationId ?? null) === organizationId;
    }, [userId, organizationId]);

    useLayoutEffect(() => {
        active.current = true;
        return () => {
            active.current = false;
            generation.current += 1;
        };
    }, []);

    const openUseCaseInsights = (workflowDefinitionId: string) => {
        if (!isCurrentSession()) return;
        setUseCaseInsightsWorkflowId(workflowDefinitionId);
        setUseCaseInsightsOpen(true);
    };

    const requestData = useCallback(() => {
        if (!id || !isCurrentSession()) return Promise.resolve();
        const request = ++generation.current;
        const isCurrent = () => isCurrentSession() && generation.current === request;
        return Promise.all([integrationApi.getIntegration(id), integrationApi.listUseCases(id)]).then(
            ([intData, ucData]) => {
                if (!isCurrent()) return;
                if (!intData || intData.id !== id || (organizationId && intData.organizationId && intData.organizationId !== organizationId)) {
                    setError("We couldn't load integration details right now.");
                    setIntegration(null);
                    setUseCases([]);
                } else {
                    setIntegration(intData);
                    setUseCases(ucData);
                }
                setIsLoading(false);
            },
            () => {
                if (!isCurrent()) return;
                setError("We couldn't load integration details right now.");
                setIntegration(null);
                setUseCases([]);
                setIsLoading(false);
            },
        );
    }, [id, isCurrentSession, organizationId]);

    useEffect(() => {
        void requestData();
    }, [requestData]);

    const loadData = useCallback(async () => {
        if (!id || !isCurrentSession()) return;
        setIsLoading(true);
        setError(null);
        setInsightsSnapshot(null);
        setInsightsLoading(true);
        await requestData();
    }, [id, isCurrentSession, requestData]);

    const handleStatusChange = async (operation: 'publish' | 'deprecate') => {
        if (!id || !integration || !isCurrentSession()
                || (operation === 'publish' ? integration.status !== 'DRAFT' : integration.status !== 'PUBLISHED')
                || !acquireMutation()) return;
        setMutationError(null);
        try {
            if (operation === 'publish') await integrationApi.publishIntegration(id);
            else await integrationApi.deprecateIntegration(id);
            if (isCurrentSession()) await loadData();
        } catch {
            if (isCurrentSession()) setMutationError('Unable to confirm the integration status change. Refresh before trying again.');
        } finally {
            releaseMutation(!isCurrentSession());
        }
    };

    const handleViewUseCase = (useCase: UseCase) => {
        if (!isCurrentSession()) return;
        navigate(`/workflows/${useCase.id}`);
    };

    const handleRemoveUseCase = (useCase: UseCase) => {
        if (isCurrentSession() && !mutationPending) setUseCaseToRemove(useCase);
    };

    const confirmRemoveUseCase = async () => {
        if (!id || !useCaseToRemove || !isCurrentSession() || !acquireMutation()) return;
        setIsRemoving(true);
        setMutationError(null);
        try {
            await integrationApi.removeUseCase(id, useCaseToRemove.id);
            if (isCurrentSession()) {
                await loadData();
                if (isCurrentSession()) setUseCaseToRemove(null);
            }
        } catch {
            if (isCurrentSession()) {
                setMutationError('Unable to confirm use case removal. Refresh before trying again.');
                setUseCaseToRemove(null);
            }
        } finally {
            releaseMutation(!isCurrentSession());
            if (isCurrentSession()) setIsRemoving(false);
        }
    };

    const handleNavigateBack = (e?: React.MouseEvent) => {
        e?.preventDefault();
        navigate('/integrations');
    };

    const handleTabChange = (next: string) => {
        if (!isCurrentSession()) return;
        if (next === 'insights' && activeTab !== 'insights') {
            setInsightsSnapshot(null);
            setInsightsLoading(true);
        }
        setActiveTab(next);
    };

    const handleExportInsights = async () => {
        if (!id || !isCurrentSession() || !insightsSnapshot || insightsLoading || exporting.current) return;
        exporting.current = true;
        setIsExportingInsights(true);
        setInsightsActionError(null);
        setInsightsActionMessage(null);
        try {
            const { blob, filename } = await integrationApi.exportInsightsCsv(id);
            if (!isCurrentSession()) return;
            downloadBlob(blob, filename);
            setInsightsActionMessage('Insights exported as CSV.');
        } catch {
            if (isCurrentSession()) setInsightsActionError("We couldn't export insights right now.");
        } finally {
            exporting.current = false;
            if (isCurrentSession()) setIsExportingInsights(false);
        }
    };

    const confirmRetryFailedExecutions = async () => {
        if (!id || !isCurrentSession() || insightsLoading || !insightsSnapshot
                || insightsSnapshot.failedRuns === 0 || !acquireMutation()) return;
        setIsRetryingFailed(true);
        setInsightsActionError(null);
        setInsightsActionMessage(null);
        try {
            const result = await integrationApi.retryFailedExecutions(id);
            if (!isCurrentSession()) return;
            if (result.queuedCount === 0 && result.eligibleFailedExecutions === 0) {
                setInsightsActionMessage('No failed runs to retry.');
            } else if (result.queuedCount === 0) {
                setInsightsActionError('Failed runs could not be re-queued. Check server logs for details.');
            } else {
                setInsightsActionMessage(
                    `Re-queued ${result.queuedCount} failed run${result.queuedCount === 1 ? '' : 's'}.`,
                );
            }
            setInsightsSnapshot(null);
            setInsightsLoading(true);
            insightsTabRef.current?.refresh();
        } catch {
            if (isCurrentSession()) {
                setInsightsActionError("We couldn't confirm whether failed runs were re-queued. Refresh and check the runs before trying again.");
                setInsightsSnapshot(null);
            }
        } finally {
            releaseMutation(!isCurrentSession());
            if (isCurrentSession()) {
                setIsRetryingFailed(false);
                setRetryFailedOpen(false);
            }
        }
    };

    const handleInsightsLoadingChange = useCallback((loading: boolean) => {
        if (!isCurrentSession()) return;
        setInsightsLoading(loading);
        if (loading) setInsightsSnapshot(null);
    }, [isCurrentSession]);

    const handleInsightsLoaded = useCallback((data: IntegrationInsights) => {
        if (isCurrentSession() && data.integrationId === id) setInsightsSnapshot(data);
    }, [id, isCurrentSession]);

    if (isLoading && id) {
        return (
            <div className="flex h-full flex-col bg-background">
                <PageHeader
                    title={
                        <PageBreadcrumb
                            items={[
                                { label: 'Integrations', href: '/integrations', onNavigate: handleNavigateBack },
                                { label: 'Loading...' },
                            ]}
                        />
                    }
                />
                <div role="status" aria-label="Loading integration details" className="flex flex-1 items-center justify-center">
                    <Loader2 className="h-8 w-8 animate-spin text-muted-foreground" />
                </div>
            </div>
        );
    }

    if (error || !integration) {
        return (
            <div className="flex h-full flex-col bg-background">
                <PageHeader
                    title={
                        <PageBreadcrumb
                            items={[
                                { label: 'Integrations', href: '/integrations', onNavigate: handleNavigateBack },
                                { label: 'Error' },
                            ]}
                        />
                    }
                />
                <div className="flex-1 overflow-auto p-[var(--density-page-p)]">
                    {error ? <ErrorBanner message={error} /> : <ErrorBanner message="Integration not found." />}
                    <Button variant="outline" className="mt-4" onClick={handleNavigateBack}>
                        Back to Integrations
                    </Button>
                </div>
            </div>
        );
    }

    const getStatusColor = (status: string) => {
        switch (status) {
            case 'DRAFT': return 'bg-warning-muted text-warning hover:bg-warning-muted/80';
            case 'PUBLISHED': return 'bg-success-muted text-success hover:bg-success-muted/80';
            case 'DEPRECATED': return 'bg-destructive/10 text-destructive hover:bg-destructive/20';
            default: return 'bg-muted text-muted-foreground';
        }
    };

    const getScopeColor = (scope: string) => {
        if (scope === 'SYSTEM') return 'bg-info-muted text-info hover:bg-info-muted/80';
        return 'bg-secondary text-secondary-foreground';
    };

    return (
        <div className="flex h-full flex-col bg-background">
            <PageHeader
                title={
                    <PageBreadcrumb
                        items={[
                            { label: 'Integrations', href: '/integrations', onNavigate: handleNavigateBack },
                            { label: integration.name },
                        ]}
                    />
                }
                actions={
                    <>
                        {integration.status === 'DRAFT' && (
                            <Button size="sm" disabled={mutationPending} onClick={() => void handleStatusChange('publish')}>Publish</Button>
                        )}
                        {integration.status === 'PUBLISHED' && (
                            <Button size="sm" variant="outline" disabled={mutationPending} onClick={() => void handleStatusChange('deprecate')}>Deprecate</Button>
                        )}
                    </>
                }
            />
            
            <div className="flex-1 overflow-auto p-[var(--density-page-p)] space-y-[var(--density-section-gap)]">
                {mutationError ? <ErrorBanner message={mutationError} /> : null}
                {mutationPending && !isRemoving && !isRetryingFailed ? <p role="status" className="text-sm text-muted-foreground">An integration change is processing.</p> : null}
                <div className="rounded-xl border bg-card text-card-foreground shadow-sm p-[var(--density-card-p)]">
                    <div className="flex items-start justify-between gap-4">
                        <div className="flex items-center gap-6">
                            <div className="flex items-center gap-3">
                                <ConnectorIconDisplay icon={integration.sourceConnectorIcon} name={integration.sourceConnectorName || ''} size="md" />
                                <ArrowRight className="text-muted-foreground" />
                                <ConnectorIconDisplay icon={integration.destinationConnectorIcon} name={integration.destinationConnectorName || ''} size="md" />
                            </div>
                            <div>
                                <h1 className="text-xl font-bold">{integration.name}</h1>
                                {integration.description && <p className="text-muted-foreground text-sm mt-1">{integration.description}</p>}
                                <div className="flex flex-wrap gap-2 mt-3">
                                    <StatusBadge className={cn("border-none", getScopeColor(integration.scope))}>
                                        {integration.scope}
                                    </StatusBadge>
                                    <StatusBadge className={cn("border-none", getStatusColor(integration.status))}>
                                        {integration.status}
                                    </StatusBadge>
                                    {integration.tags.map(tag => (
                                        <StatusBadge key={tag} className="border-none bg-secondary text-secondary-foreground">{tag}</StatusBadge>
                                    ))}
                                </div>
                            </div>
                        </div>
                        <Button size="sm" variant="outline" className="shrink-0" disabled={mutationPending} onClick={() => setEditIntegrationOpen(true)}>
                            <Pencil className="mr-2 h-4 w-4" />
                            Edit
                        </Button>
                    </div>
                </div>
                
                <Tabs value={activeTab} onValueChange={handleTabChange} className="w-full">
                    <div className="flex flex-wrap items-center justify-between gap-3 mb-4">
                        <TabsList>
                            <TabsTrigger value="use-cases" data-testid="integration-tab-use-cases">
                                Use Cases ({useCases.length})
                            </TabsTrigger>
                            <TabsTrigger value="insights" data-testid="integration-tab-insights">
                                Insights
                            </TabsTrigger>
                        </TabsList>
                        {activeTab === 'use-cases' ? (
                            <Button
                                size="sm"
                                variant="outline"
                                data-testid="integration-add-use-case-btn"
                                disabled={mutationPending}
                                onClick={() => setAddUseCaseOpen(true)}
                            >
                                <Plus className="mr-2 h-4 w-4" />
                                Add Use Case
                            </Button>
                        ) : (
                            <div className="flex flex-wrap items-center gap-2">
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="integration-insights-export"
                                    onClick={() => void handleExportInsights()}
                                    disabled={isExportingInsights || insightsLoading || !insightsSnapshot}
                                >
                                    {isExportingInsights ? (
                                        <Loader2 className="mr-2 h-4 w-4 animate-spin" />
                                    ) : (
                                        <Download className="mr-2 h-4 w-4" />
                                    )}
                                    Export
                                </Button>
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="integration-insights-retry-failed"
                                    onClick={() => setRetryFailedOpen(true)}
                                    disabled={
                                        insightsLoading
                                        || isRetryingFailed
                                        || mutationPending
                                        || insightsSnapshot == null
                                        || insightsSnapshot.failedRuns === 0
                                    }
                                >
                                    <RotateCcw className="mr-2 h-4 w-4" />
                                    Retry failed
                                </Button>
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    data-testid="integration-insights-refresh"
                                    onClick={() => insightsTabRef.current?.refresh()}
                                    disabled={insightsLoading}
                                >
                                    {insightsLoading ? (
                                        <Loader2 className="mr-2 h-4 w-4 animate-spin" />
                                    ) : (
                                        <RefreshCw className="mr-2 h-4 w-4" />
                                    )}
                                    Refresh
                                </Button>
                            </div>
                        )}
                    </div>

                    <TabsContent value="use-cases">
                        <div>
                            <div className="grid gap-2">
                                {useCases.map(uc => (
                                    <UseCaseCard
                                        key={uc.id}
                                        useCase={uc}
                                        onView={handleViewUseCase}
                                        onViewInsights={() => openUseCaseInsights(uc.id)}
                                        onRemove={mutationPending ? undefined : handleRemoveUseCase}
                                    />
                                ))}
                            </div>
                            {useCases.length === 0 && !isLoading && (
                                <div className="flex flex-col items-center justify-center py-12 px-4 border border-dashed rounded-lg text-center bg-muted/20 text-muted-foreground">
                                    <Puzzle className="h-10 w-10 opacity-20 mb-3" />
                                    <p className="text-sm">No use cases yet. Assign a workflow from the Workflow Studio.</p>
                                </div>
                            )}
                        </div>
                    </TabsContent>

                    <TabsContent value="insights">
                        {insightsActionError ? (
                            <div className="mb-4">
                                <ErrorBanner message={insightsActionError} />
                            </div>
                        ) : null}
                        {insightsActionMessage ? (
                            <p
                                role="status" className="mb-4 text-sm text-muted-foreground"
                                data-testid="integration-insights-action-message"
                            >
                                {insightsActionMessage}
                            </p>
                        ) : null}
                        {id ? (
                            <IntegrationInsightsTab
                                ref={insightsTabRef}
                                integrationId={id}
                                onLoadingChange={handleInsightsLoadingChange}
                                onInsightsLoaded={handleInsightsLoaded}
                                onViewUseCaseInsights={openUseCaseInsights}
                            />
                        ) : null}
                    </TabsContent>
                </Tabs>
            </div>

            {id && useCaseInsightsWorkflowId ? (
                <UseCaseInsightsSheet
                    integrationId={id}
                    workflowDefinitionId={useCaseInsightsWorkflowId}
                    open={useCaseInsightsOpen}
                    onOpenChange={setUseCaseInsightsOpen}
                    onIntegrationInsightsRefresh={() => { if (isCurrentSession()) insightsTabRef.current?.refresh(); }}
                />
            ) : null}

            <AddUseCaseDialog
                open={addUseCaseOpen}
                onClose={() => setAddUseCaseOpen(false)}
                integrationId={id ?? ''}
                onAdded={() => { void loadData(); }}
            />

            <ConfirmDialog
                open={retryFailedOpen}
                onOpenChange={(open) => !open && !isRetryingFailed && setRetryFailedOpen(open)}
                title="Retry failed runs?"
                description={
                    <RetryFailedInsightsConfirmDescription
                        scope="integration"
                        failedCount={insightsSnapshot?.failedRuns ?? 0}
                    />
                }
                confirmLabel="Yes, retry failed runs"
                cancelLabel="Cancel"
                isConfirming={isRetryingFailed}
                onConfirm={confirmRetryFailedExecutions}
            />

            <ConfirmDialog
                open={!!useCaseToRemove}
                onOpenChange={(open) => !open && setUseCaseToRemove(null)}
                title="Remove Use Case"
                description={`Are you sure you want to remove "${useCaseToRemove?.useCaseTitle || useCaseToRemove?.name}" from this integration?`}
                confirmLabel="Remove"
                destructive={true}
                isConfirming={isRemoving}
                onConfirm={confirmRemoveUseCase}
            />

            {integration && (
                <EditIntegrationDialog
                    open={editIntegrationOpen}
                    onClose={() => setEditIntegrationOpen(false)}
                    integration={integration}
                    onUpdated={() => { void loadData(); }}
                />
            )}
        </div>
    );
}
