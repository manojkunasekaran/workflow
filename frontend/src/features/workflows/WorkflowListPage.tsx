import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { workflowApi } from '@/api/workflowApi';
import type { WorkflowDefinition } from '@/types/api';
import { cn } from '@/lib/utils';
import { PageHeader } from '@/layouts/PageHeader';
import { Button } from '@/components/ui/button';
import { ErrorBanner } from '@/components/ui/error-banner';
import { Hint } from '@/components/ui/hint';
import { ArrowRight, LayoutTemplate, Loader2, Plus, RefreshCw, Workflow } from 'lucide-react';
import { SearchInput } from '@/components/ui/search-input';
import { ViewToggle } from '@/components/ui/view-toggle';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogHeader,
    DialogTitle,
} from '@/components/ui/dialog';
import { WorkflowCard } from './components/WorkflowCard';
import { WorkflowStatusBadges } from './components/WorkflowStatusBadges';
import { STARTER_TEMPLATES, type StarterTemplate } from './starterTemplates';

export default function WorkflowListPage() {
    const [workflows, setWorkflows] = useState<WorkflowDefinition[]>([]);
    const [isLoading, setIsLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);
    const [searchQuery, setSearchQuery] = useState('');
    const [viewMode, setViewMode] = useState<'list' | 'grid'>('list');
    const [templatesDialogOpen, setTemplatesDialogOpen] = useState(false);
    const navigate = useNavigate();

    const handleUseTemplate = (template: StarterTemplate) => {
        setTemplatesDialogOpen(false);
        navigate('/workflows/new', {
            state: { templateDefinition: template.definition },
        });
    };

    const filteredWorkflows = workflows.filter(w => 
        !searchQuery || 
        w.name.toLowerCase().includes(searchQuery.toLowerCase())
    );

    const loadWorkflows = async () => {
        try {
            setIsLoading(true);
            setError(null);
            const data = await workflowApi.getAll();
            setWorkflows([...data].reverse());
        } catch (err) {
            console.error('Failed to load workflows', err);
            setWorkflows([]);
            setError("We couldn't load workflows right now.");
        } finally {
            setIsLoading(false);
        }
    };

    useEffect(() => {
        let active = true;
        void workflowApi
            .getAll()
            .then((data) => {
                if (!active) return;
                setError(null);
                setWorkflows([...data].reverse());
            })
            .catch((err) => {
                if (!active) return;
                console.error('Failed to load workflows', err);
                setWorkflows([]);
                setError("We couldn't load workflows right now.");
            })
            .finally(() => {
                if (active) {
                    setIsLoading(false);
                }
            });
        return () => {
            active = false;
        };
    }, []);

    const formatDate = (dateString?: string) => {
        if (!dateString) return '—';
        return new Date(dateString).toLocaleString();
    };



    if (isLoading) {
        return (
            <div className="flex h-full flex-col bg-background">
                <PageHeader title={<h1 className="text-sm font-semibold">Workflows</h1>} />
                <div className="flex flex-1 items-center justify-center">
                    <Loader2 className="h-8 w-8 animate-spin text-muted-foreground" />
                </div>
            </div>
        );
    }

    return (
        <div className="flex h-full flex-col bg-background">
            <PageHeader
                title={<h1 data-testid="workflow-list-heading" className="text-sm font-semibold">Workflows</h1>}
                actions={
                    <>
                        <Button data-testid="refresh-workflows-btn" variant="outline" size="sm" onClick={loadWorkflows}>
                            <RefreshCw className="h-4 w-4" />
                            Refresh
                        </Button>
                        <Button
                            data-testid="templates-dialog-btn"
                            variant="outline"
                            size="sm"
                            onClick={() => setTemplatesDialogOpen(true)}
                        >
                            <LayoutTemplate className="h-4 w-4" />
                            Templates
                        </Button>
                        <Button data-testid="new-workflow-btn-header" size="sm" onClick={() => navigate('/workflows/new')}>
                            <Plus className="h-4 w-4" />
                            New Workflow
                        </Button>
                    </>
                }
            />

            <div className="flex-1 overflow-auto p-[var(--density-page-p)]">
                {error ? (
                    <ErrorBanner data-testid="workflow-list-error" message={error} />
                ) : null}

                {workflows.length > 0 && !error && (
                    <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
                        <SearchInput
                            className="w-full sm:w-72"
                            placeholder="Search workflows..."
                            value={searchQuery}
                            onChange={(e) => setSearchQuery(e.target.value)}
                        />
                        <ViewToggle value={viewMode} onChange={setViewMode} />
                    </div>
                )}

                {workflows.length === 0 && !error ? (
                    <div data-testid="empty-state-container" className="mx-auto flex max-w-4xl flex-col items-center py-12 text-center">
                        <Workflow className="mb-4 h-12 w-12 text-muted-foreground/40" />
                        <p className="mb-1 font-medium text-foreground">No workflows yet</p>
                        <p className="mb-6 text-sm text-muted-foreground">
                            Create a blank workflow or start from a ready-to-run template.
                        </p>
                        <Button data-testid="new-workflow-btn-empty" onClick={() => navigate('/workflows/new')}>
                            <Plus className="h-4 w-4" />
                            Create blank workflow
                        </Button>

                        <div data-testid="starter-templates-section" className="mt-10 w-full text-left">
                            <div className="mb-4 flex items-center justify-between">
                                <h2 className="text-sm font-semibold text-foreground">
                                    Start from a template
                                </h2>
                                <span className="text-xs text-muted-foreground">
                                    1-click launch into Studio
                                </span>
                            </div>
                            <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                                {STARTER_TEMPLATES.map((template) => (
                                    <div
                                        key={template.id}
                                        data-testid={`starter-template-card-${template.id}`}
                                        className="flex flex-col justify-between rounded-lg border border-border bg-card p-4 shadow-sm transition-colors hover:border-primary/40"
                                    >
                                        <div>
                                            <div className="mb-2 flex items-center justify-between gap-2">
                                                <span className="inline-flex items-center rounded-md bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
                                                    {template.category}
                                                </span>
                                                <span className="text-xs text-muted-foreground">
                                                    {template.taskCount} {template.taskCount === 1 ? 'task' : 'tasks'}
                                                </span>
                                            </div>
                                            <h3 className="text-sm font-semibold text-foreground">
                                                {template.name}
                                            </h3>
                                            <p className="mt-1 text-xs leading-relaxed text-muted-foreground">
                                                {template.description}
                                            </p>
                                        </div>

                                        <div className="mt-4 flex items-center justify-between gap-2 border-t border-border pt-3">
                                            <div className="flex flex-wrap gap-1">
                                                {template.tags.map((tag) => (
                                                    <span
                                                        key={tag}
                                                        className="rounded bg-secondary px-1.5 py-0.5 text-[10px] font-medium text-secondary-foreground"
                                                    >
                                                        {tag}
                                                    </span>
                                                ))}
                                            </div>
                                            <Button
                                                data-testid={`use-template-${template.id}`}
                                                size="sm"
                                                variant="outline"
                                                onClick={() => handleUseTemplate(template)}
                                            >
                                                Use Template
                                            </Button>
                                        </div>
                                    </div>
                                ))}
                            </div>
                        </div>
                    </div>
                ) : workflows.length > 0 ? (
                    filteredWorkflows.length === 0 ? (
                        <div
                            data-testid="workflow-filter-empty"
                            className="flex flex-col items-center justify-center rounded-lg border border-border bg-card px-6 py-12 text-center"
                        >
                            <p className="text-sm font-medium text-foreground">
                                No workflows match &ldquo;{searchQuery}&rdquo;
                            </p>
                            <p className="mt-1 text-xs text-muted-foreground">
                                Try adjusting or clearing your search query.
                            </p>
                            <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                className="mt-4"
                                onClick={() => setSearchQuery('')}
                            >
                                Clear search
                            </Button>
                        </div>
                    ) : viewMode === 'grid' ? (
                        <div className="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3">
                            {filteredWorkflows.map(workflow => (
                                <WorkflowCard 
                                    key={workflow.id} 
                                    workflow={workflow} 
                                    onClick={() => navigate(`/workflows/${workflow.id}`)} 
                                />
                            ))}
                        </div>
                    ) : (
                    <div data-testid="workflow-table-container" className="overflow-x-auto rounded-lg border border-border bg-card">
                        <Table>
                            <TableHeader className="bg-muted/50">
                                <TableRow>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Name
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Status
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Tasks
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        Updated
                                    </TableHead>
                                    <TableHead className="px-4 text-xs font-medium uppercase text-muted-foreground">
                                        ID
                                    </TableHead>
                                    <TableHead className="px-4" />
                                </TableRow>
                            </TableHeader>
                            <TableBody>
                                {filteredWorkflows.map((workflow) => (
                                    <TableRow
                                        key={workflow.id}
                                        data-testid={`workflow-row-${workflow.id}`}
                                        className="cursor-pointer transition-colors hover:bg-muted/30"
                                        onClick={() => navigate(`/workflows/${workflow.id}`)}
                                    >
                                        <TableCell
                                            data-testid={`workflow-name-${workflow.id}`}
                                            className="min-w-0 max-w-md break-words px-4 font-medium text-foreground"
                                        >
                                            {workflow.name}
                                        </TableCell>
                                        <TableCell className="px-4">
                                            <WorkflowStatusBadges workflow={workflow} />
                                        </TableCell>
                                        <TableCell data-testid={`task-count-${workflow.id}`} className="px-4 text-muted-foreground tabular-nums">
                                            {workflow.tasks?.length ?? 0}
                                        </TableCell>
                                        <TableCell data-testid={`updated-at-${workflow.id}`} className="px-4 text-muted-foreground whitespace-nowrap">
                                            {formatDate(workflow.updatedAt ?? workflow.createdAt)}
                                        </TableCell>
                                        <TableCell data-testid={`workflow-id-${workflow.id}`} className="px-4 font-mono text-xs text-muted-foreground whitespace-nowrap">
                                            {workflow.id ? `${workflow.id.substring(0, 8)}…` : '—'}
                                        </TableCell>
                                        <TableCell className="px-4">
                                            <div className="flex items-center justify-end gap-1">
                                                <Hint content={`Open ${workflow.name}`}>
                                                    <Button
                                                        data-testid={`open-workflow-btn-${workflow.id}`}
                                                        variant="ghost"
                                                        size="sm"
                                                        className={cn(
                                                            'text-muted-foreground',
                                                            'hover:bg-muted hover:text-foreground',
                                                        )}
                                                        onClick={(event) => {
                                                            event.stopPropagation();
                                                            if (workflow.id) {
                                                                navigate(`/workflows/${workflow.id}`);
                                                            }
                                                        }}
                                                        aria-label={`Open ${workflow.name}`}
                                                    >
                                                        <ArrowRight className="h-4 w-4" />
                                                    </Button>
                                                </Hint>
                                            </div>
                                        </TableCell>
                                    </TableRow>
                                ))}
                            </TableBody>
                        </Table>
                    </div>
                    )
                ) : null}
            </div>


            <Dialog open={templatesDialogOpen} onOpenChange={setTemplatesDialogOpen}>
                <DialogContent data-testid="templates-dialog" className="max-w-2xl">
                    <DialogHeader>
                        <DialogTitle>Starter Templates</DialogTitle>
                        <DialogDescription>
                            Pick a pre-built workflow to open directly in Studio and customize.
                        </DialogDescription>
                    </DialogHeader>
                    <div className="grid max-h-[65vh] grid-cols-1 gap-3 overflow-y-auto pr-1 sm:grid-cols-2">
                        {STARTER_TEMPLATES.map((template) => (
                            <div
                                key={template.id}
                                data-testid={`dialog-template-card-${template.id}`}
                                className="flex flex-col justify-between rounded-lg border border-border bg-card p-4"
                            >
                                <div>
                                    <div className="mb-2 flex items-center justify-between gap-2">
                                        <span className="inline-flex items-center rounded-md bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
                                            {template.category}
                                        </span>
                                        <span className="text-xs text-muted-foreground">
                                            {template.taskCount} {template.taskCount === 1 ? 'task' : 'tasks'}
                                        </span>
                                    </div>
                                    <h3 className="text-sm font-semibold text-foreground">
                                        {template.name}
                                    </h3>
                                    <p className="mt-1 text-xs leading-relaxed text-muted-foreground">
                                        {template.description}
                                    </p>
                                </div>
                                <div className="mt-4 flex items-center justify-end border-t border-border pt-3">
                                    <Button
                                        data-testid={`dialog-use-template-${template.id}`}
                                        size="sm"
                                        onClick={() => handleUseTemplate(template)}
                                    >
                                        Use Template
                                    </Button>
                                </div>
                            </div>
                        ))}
                    </div>
                </DialogContent>
            </Dialog>
        </div>
    );
}
