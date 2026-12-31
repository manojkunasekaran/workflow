import {
    forwardRef,
    useCallback,
    useEffect,
    useImperativeHandle,
    useLayoutEffect,
    useRef,
    useState,
} from 'react';
import { BarChart3 } from 'lucide-react';
import { useAuthStore } from '@/auth/authStore';
import { integrationApi } from '@/api/integrationApi';
import type { IntegrationInsights } from '@/types/api';
import { Button } from '@/components/ui/button';
import { ViewUseCaseInsightsButton } from './ViewUseCaseInsightsButton';
import { ErrorBanner } from '@/components/ui/error-banner';
import {
    Table,
    TableBody,
    TableCell,
    TableHead,
    TableHeader,
    TableRow,
} from '@/components/ui/table';
import {
    formatInsightTimestamp,
    useCaseRowLabel as formatUseCaseRowLabel,
} from '@/features/integrations/lib/useCaseInsightsFormatters';
import { InsightsMetricsOverview } from './insights/InsightsMetricsOverview';
import { InsightsPanelSkeleton } from './insights/InsightsPanelSkeleton';
import { InsightsTableSuccessCell } from './insights/InsightsTableSuccessCell';

interface IntegrationInsightsTabProps {
    integrationId: string;
    onLoadingChange?: (loading: boolean) => void;
    onInsightsLoaded?: (insights: IntegrationInsights) => void;
    onViewUseCaseInsights: (workflowDefinitionId: string) => void;
}

export interface IntegrationInsightsTabHandle {
    refresh: () => void;
}

export const IntegrationInsightsTab = forwardRef<
    IntegrationInsightsTabHandle,
    IntegrationInsightsTabProps
>(function IntegrationInsightsTab(props, ref) {
    const userId = useAuthStore((state) => state.me?.userId ?? null);
    const organizationId = useAuthStore((state) => state.me?.activeOrganizationId ?? null);
    return <ScopedIntegrationInsightsTab key={JSON.stringify([userId, organizationId, props.integrationId])}
        {...props} userId={userId} organizationId={organizationId} ref={ref} />;
});

type ScopedIntegrationInsightsTabProps = IntegrationInsightsTabProps & {
    userId: string | null;
    organizationId: string | null;
};

const ScopedIntegrationInsightsTab = forwardRef<IntegrationInsightsTabHandle, ScopedIntegrationInsightsTabProps>(
function ScopedIntegrationInsightsTab(
    { integrationId, onLoadingChange, onInsightsLoaded, onViewUseCaseInsights, userId, organizationId },
    ref,
) {
    const [insights, setInsights] = useState<IntegrationInsights | null>(null);
    const [isLoading, setIsLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);

    const active = useRef(false);
    const generation = useRef(0);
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

    const requestInsights = useCallback(() => {
        if (!isCurrentSession()) return Promise.resolve();
        const request = ++generation.current;
        const isCurrent = () => isCurrentSession() && generation.current === request;
        onLoadingChange?.(true);
        return integrationApi.getInsights(integrationId).then(
            (data) => {
                if (!isCurrent()) return;
                if (!data || data.integrationId !== integrationId) {
                    setError("We couldn't load integration insights right now.");
                    setInsights(null);
                } else {
                    setInsights(data);
                    onInsightsLoaded?.(data);
                }
                setIsLoading(false);
                onLoadingChange?.(false);
            },
            () => {
                if (!isCurrent()) return;
                setError("We couldn't load integration insights right now.");
                setInsights(null);
                setIsLoading(false);
                onLoadingChange?.(false);
            },
        );
    }, [integrationId, isCurrentSession, onInsightsLoaded, onLoadingChange]);

    const loadInsights = useCallback(() => {
        if (!isCurrentSession()) return;
        setIsLoading(true);
        setError(null);
        void requestInsights();
    }, [isCurrentSession, requestInsights]);

    useImperativeHandle(ref, () => ({
        refresh: loadInsights,
    }), [loadInsights]);

    useEffect(() => {
        void requestInsights();
    }, [requestInsights]);

    if (isLoading && !insights) {
        return <div role="status" aria-label="Loading integration insights"><InsightsPanelSkeleton /></div>;
    }

    if (error) {
        return (
            <div className="space-y-4">
                <ErrorBanner message={error} />
                <Button variant="outline" size="sm" onClick={() => void loadInsights()}>
                    Try again
                </Button>
            </div>
        );
    }

    if (!insights) {
        return null;
    }

    const metrics = {
        totalRuns: insights.totalRuns,
        completedRuns: insights.completedRuns,
        failedRuns: insights.failedRuns,
        inProgressRuns: insights.inProgressRuns,
        lastRunAt: insights.lastRunAt,
    };

    return (
        <div className="space-y-6" data-testid="integration-insights-panel">
            <InsightsMetricsOverview
                metrics={metrics}
                useCaseCount={insights.useCaseCount}
                testIdPrefix="integration-insights"
            />

            {insights.useCases.length === 0 ? (
                <div
                    data-testid="integration-insights-empty"
                    className="flex flex-col items-center justify-center py-12 px-4 border border-dashed rounded-xl text-center bg-muted/20 text-muted-foreground"
                >
                    <BarChart3 className="h-10 w-10 opacity-20 mb-3" />
                    <p className="text-sm">No use cases assigned yet. Insights will appear once workflows are linked.</p>
                </div>
            ) : (
                <div className="space-y-3">
                    <h3 className="text-sm font-semibold text-foreground">By use case</h3>
                    <div className="rounded-xl border bg-card shadow-sm overflow-hidden">
                        <Table>
                            <TableHeader>
                                <TableRow className="hover:bg-transparent bg-muted/30">
                                    <TableHead>Use case</TableHead>
                                    <TableHead className="text-right">Total runs</TableHead>
                                    <TableHead>Success</TableHead>
                                    <TableHead className="text-right">Failed</TableHead>
                                    <TableHead className="text-right">In progress</TableHead>
                                    <TableHead>Last run</TableHead>
                                    <TableHead className="w-[140px]" />
                                </TableRow>
                            </TableHeader>
                            <TableBody>
                                {insights.useCases.map((row) => (
                                    <TableRow
                                        key={row.workflowDefinitionId}
                                        className="cursor-pointer hover:bg-muted/40 transition-colors"
                                        data-testid={`integration-insights-row-${row.workflowDefinitionId}`}
                                        onClick={() => { if (isCurrentSession()) onViewUseCaseInsights(row.workflowDefinitionId); }}
                                    >
                                        <TableCell className="font-medium">{formatUseCaseRowLabel(row)}</TableCell>
                                        <TableCell className="text-right tabular-nums">{row.totalRuns}</TableCell>
                                        <TableCell>
                                            <InsightsTableSuccessCell
                                                completedRuns={row.completedRuns}
                                                failedRuns={row.failedRuns}
                                            />
                                        </TableCell>
                                        <TableCell className="text-right tabular-nums text-danger">
                                            {row.failedRuns}
                                        </TableCell>
                                        <TableCell className="text-right tabular-nums text-warning">
                                            {row.inProgressRuns}
                                        </TableCell>
                                        <TableCell className="text-muted-foreground text-sm whitespace-nowrap">
                                            {formatInsightTimestamp(row.lastRunAt)}
                                        </TableCell>
                                        <TableCell className="text-right">
                                            <ViewUseCaseInsightsButton
                                                workflowDefinitionId={row.workflowDefinitionId}
                                                onClick={(e) => {
                                                    e.stopPropagation();
                                                    if (isCurrentSession()) onViewUseCaseInsights(row.workflowDefinitionId);
                                                }}
                                            />
                                        </TableCell>
                                    </TableRow>
                                ))}
                            </TableBody>
                        </Table>
                    </div>
                </div>
            )}
        </div>
    );
});
