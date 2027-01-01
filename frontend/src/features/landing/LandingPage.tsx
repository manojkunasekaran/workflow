import { Link } from 'react-router-dom';
import { Activity, ArrowRight, FileText, ScrollText, Settings } from 'lucide-react';
import { PageHeader } from '@/layouts/PageHeader';

const shortcuts = [
    { title: 'Workflows', description: 'Create, publish and manage automation workflows.', icon: FileText, path: '/workflows', testId: 'landing-card-workflows' },
    { title: 'Audits', description: 'Review workflow changes and version history.', icon: ScrollText, path: '/audits', testId: 'landing-card-audits' },
    { title: 'Settings', description: 'Manage account and organization preferences.', icon: Settings, path: '/settings', testId: 'landing-card-settings' },
];

export default function LandingPage() {
    return (
        <div className="flex h-full min-h-0 flex-col bg-background">
            <PageHeader title={<h1 data-testid="overview-heading" className="text-sm font-semibold">Overview</h1>} />
            <div className="min-h-0 flex-1 overflow-y-auto p-[var(--density-page-p)]">
                <div className="mx-auto flex w-full max-w-6xl flex-col gap-[var(--density-section-gap)]">
                    <header>
                        <h2 className="text-2xl font-semibold tracking-tight">Organization overview</h2>
                        <p className="mt-1 text-sm text-muted-foreground">Design, monitor and govern your automations.</p>
                    </header>
                    <section aria-labelledby="overview-executions-title" className="rounded-xl border bg-card text-card-foreground shadow-sm">
                        <div className="grid gap-5 p-[var(--density-card-p)] md:grid-cols-[minmax(0,1fr)_minmax(14rem,0.75fr)] md:items-start">
                            <div className="min-w-0 space-y-3">
                                <span className="inline-flex rounded-lg bg-primary/10 p-3 text-primary"><Activity aria-hidden className="h-6 w-6" /></span>
                                <div>
                                    <h3 id="overview-executions-title" className="text-xl font-semibold tracking-tight">Execution operations</h3>
                                    <p className="mt-1 max-w-prose text-sm leading-relaxed text-muted-foreground">
                                        Open your execution history to inspect workflow runs, including their status, version and progress.
                                    </p>
                                </div>
                                <Link
                                    to="/executions"
                                    data-testid="landing-card-executions"
                                    className="inline-flex min-h-11 w-full items-center justify-between gap-3 rounded-lg bg-primary px-4 py-2 text-sm font-semibold text-primary-foreground hover:bg-primary/90 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background sm:w-auto"
                                >
                                    Open execution history <ArrowRight aria-hidden className="h-4 w-4 shrink-0" />
                                </Link>
                            </div>
                            <div className="space-y-3 rounded-lg border bg-muted/30 p-4">
                                <h4 className="text-sm font-semibold">In execution history</h4>
                                <ul className="space-y-2 text-sm text-muted-foreground">
                                    <li className="flex gap-2"><span aria-hidden className="mt-2 h-1.5 w-1.5 shrink-0 rounded-full bg-primary" />Inspect run status and duration</li>
                                    <li className="flex gap-2"><span aria-hidden className="mt-2 h-1.5 w-1.5 shrink-0 rounded-full bg-primary" />Review workflow version and progress</li>
                                    <li className="flex gap-2"><span aria-hidden className="mt-2 h-1.5 w-1.5 shrink-0 rounded-full bg-primary" />Open the current or failed step in run details</li>
                                </ul>
                                <p className="border-t pt-3 text-xs leading-relaxed text-muted-foreground">For up-to-date results, refresh execution history after opening it.</p>
                            </div>
                        </div>
                    </section>
                    <section aria-labelledby="overview-actions-title" className="space-y-3">
                        <h3 id="overview-actions-title" className="text-lg font-semibold tracking-tight">Quick actions</h3>
                        <nav aria-label="Quick actions" className="grid gap-3 md:grid-cols-2 xl:grid-cols-3">
                            {shortcuts.map(option => (
                                <Link
                                    to={option.path}
                                    data-testid={option.testId}
                                    key={option.title}
                                    className="group flex min-w-0 items-start gap-3 rounded-xl border bg-card p-[var(--density-card-p)] text-left shadow-sm motion-safe:transition-colors hover:border-primary/60 hover:bg-muted/30 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
                                >
                                    <span className="inline-flex shrink-0 rounded-lg bg-primary/10 p-3 text-primary"><option.icon aria-hidden className="h-5 w-5" /></span>
                                    <span className="min-w-0 flex-1">
                                        <span className="block font-semibold">{option.title}</span>
                                        <span className="mt-1 block text-sm text-muted-foreground">{option.description}</span>
                                    </span>
                                    <ArrowRight aria-hidden className="mt-1 h-4 w-4 shrink-0 text-muted-foreground group-hover:text-foreground" />
                                </Link>
                            ))}
                        </nav>
                    </section>
                </div>
            </div>
        </div>
    );
}
