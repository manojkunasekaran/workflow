import { useEffect, useRef, useState } from 'react';
import { useLocation, useParams } from 'react-router-dom';
import { Loader2 } from 'lucide-react';
import { FormRenderer } from './FormRenderer';
import { claimExternalTestShareEntry } from './lib/externalTestShareEntry';
import { fetchExternalTestLanding, type ExternalTestLanding } from '@/api/externalTestLandingApi';

export default function ExternalTestLandingPage() {
    const { slug } = useParams<{ slug: string }>();
    const location = useLocation();
    return <ExternalPreview key={JSON.stringify([slug, location.key])} slug={slug ?? ''} />;
}

function ExternalPreview({ slug }: { slug: string }) {
    const bearer = useRef<string | null>(null);
    const attempted = useRef(false);
    const [view, setView] = useState<ExternalTestLanding | null>(null);
    const [failed, setFailed] = useState(false);

    useEffect(() => {
        // Effect setup repeats in development Strict Mode. Retain the entry
        // only until the single actual dispatch, never in render/state/router.
        if (!attempted.current) {
            attempted.current = true;
            bearer.current = claimExternalTestShareEntry(slug);
        }
        const controller = new AbortController();
        let current = true;
        const invalidate = () => {
            current = false;
            controller.abort();
            bearer.current = null;
            setView(null);
            setFailed(true);
        };
        window.addEventListener('hashchange', invalidate);
        window.addEventListener('popstate', invalidate);
        window.addEventListener('pagehide', invalidate);
        queueMicrotask(() => {
            if (!current) return;
            const credential = bearer.current;
            bearer.current = null;
            if (!credential) { setFailed(true); return; }
            void fetchExternalTestLanding(slug, credential, controller.signal).then(
                result => { if (current) setView(result); },
                () => { if (current) setFailed(true); },
            );
        });
        return () => {
            current = false;
            controller.abort();
            window.removeEventListener('hashchange', invalidate);
            window.removeEventListener('popstate', invalidate);
            window.removeEventListener('pagehide', invalidate);
        };
    }, [slug]);

    return (
        <main className="mx-auto max-w-2xl p-6 md:p-10 space-y-5">
            <header className="space-y-2 border-b pb-4">
                <p className="text-xs font-medium text-muted-foreground">External TEST · Read-only</p>
                <h1 className="text-xl font-semibold">Test form preview</h1>
                <p className="text-sm text-muted-foreground">Preview the saved form. Submissions and workflow execution are not available through this link.</p>
            </header>
            {failed ? (
                <p role="alert" className="text-sm text-destructive">
                    This external test preview is unavailable. Open the original link in a new tab or contact the form owner.
                </p>
            ) : view ? (
                <section aria-label="Read-only form preview" className="rounded-lg border bg-card p-4 md:p-6">
                    {view.workflowName ? <p className="text-xs text-muted-foreground mb-2">{view.workflowName}</p> : null}
                    <FormRenderer page={view.page} disabled hideSubmitButton onSubmit={() => undefined} />
                </section>
            ) : (
                <div role="status" className="flex items-center gap-2 text-sm text-muted-foreground">
                    <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" aria-hidden="true" /> Loading test preview…
                </div>
            )}
        </main>
    );
}
