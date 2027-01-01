import { useEffect, useRef, useState } from 'react';
import { useParams, useSearchParams } from 'react-router-dom';
import { fetchPublicForm, submitPublicForm, publicFormErrorMessage } from '@/api/formPublicApi';
import { FormRenderer } from '@/features/forms/FormRenderer';
import type { FormPublicView } from '@/types/form';
import { Loader2 } from 'lucide-react';
import DOMPurify from 'dompurify';
import { navigateToPublicFormCompletion } from './lib/publicFormRedirect';

export default function PublicFormPage() {
    const { slug } = useParams<{ slug: string }>();
    const [searchParams] = useSearchParams();
    const testMode = searchParams.get('test') === '1';

    // A public form's slug and test mode are its identity. Remount before a
    // different identity can display or submit a previous session's data.
    if (!slug) return <p role="alert">Form not found</p>;
    return <PublicFormSession key={JSON.stringify([slug, testMode])} slug={slug} testMode={testMode} />;
}

function PublicFormSession({ slug, testMode }: { slug: string; testMode: boolean }) {
    const [view, setView] = useState<FormPublicView | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [loading, setLoading] = useState(true);
    const active = useRef(false);
    const submitting = useRef(false);
    const redirectedTo = useRef<string | null>(null);

    useEffect(() => {
        active.current = true;
        let cancelled = false;
        // The initial loading state belongs to this keyed session. Only an
        // asynchronous result may change it; ignore a superseded request.
        void fetchPublicForm(slug, testMode).then(
            data => {
                if (cancelled) return;
                setView(data);
                setLoading(false);
            },
            (e: unknown) => {
                if (cancelled) return;
                setError(publicFormErrorMessage(e, 'load'));
                setLoading(false);
            },
        );
        return () => {
            cancelled = true;
            active.current = false;
        };
    }, [slug, testMode]);

    const redirectUrl = view?.phase === 'COMPLETE' && view.completionType === 'REDIRECT'
        ? view.redirectUrl
        : undefined;
    useEffect(() => {
        if (!redirectUrl || redirectedTo.current === redirectUrl) return;
        // Navigation is an external side effect, never performed during render
        // or by a stale submission. Strict Mode may repeat effect setup.
        redirectedTo.current = redirectUrl;
        navigateToPublicFormCompletion(redirectUrl);
    }, [redirectUrl]);

    const handleSubmit = async (answers: Record<string, unknown>) => {
        if (!view || view.phase === 'COMPLETE' || submitting.current) return;
        submitting.current = true;
        try {
            const res = await submitPublicForm(slug, testMode, {
                answers,
                sessionToken: view.sessionToken,
            });
            if (active.current) setView(res.next);
        } catch (e) {
            // A current submission still reports failure through FormRenderer;
            // an obsolete session must not publish its diagnostic.
            if (active.current) throw new Error(publicFormErrorMessage(e, 'submit'));
        } finally {
            submitting.current = false;
        }
    };

    if (loading) {
        return (
            <div role="status" aria-label="Loading form" className="flex min-h-screen items-center justify-center">
                <Loader2 aria-hidden="true" className="h-8 w-8 animate-spin text-muted-foreground" />
            </div>
        );
    }

    if (error || !view) {
        return (
            <div className="flex min-h-screen items-center justify-center p-6">
                <p role="alert" className="text-destructive text-sm">{error ?? 'Form not found'}</p>
            </div>
        );
    }

    if (view.phase === 'COMPLETE') {
        return (
            <div className="mx-auto max-w-lg p-8 space-y-4">
                {testMode ? (
                    <p className="text-xs font-medium text-amber-700 bg-amber-500/10 px-2 py-1 rounded">Test mode</p>
                ) : null}
                {view.completionType === 'CUSTOM_HTML' && view.customHtml ? (
                    <div
                        className="prose prose-sm dark:prose-invert max-w-none"
                        dangerouslySetInnerHTML={{ __html: DOMPurify.sanitize(view.customHtml) }}
                    />
                ) : (
                    <>
                        <h1 className="text-xl font-semibold">Thank you</h1>
                        <p className="text-muted-foreground">
                            {view.completionMessage ?? 'Your response has been recorded.'}
                        </p>
                    </>
                )}
            </div>
        );
    }

    if (!view.page) {
        return null;
    }

    return (
        <div className="mx-auto max-w-2xl p-6 md:p-10">
            {testMode ? (
                <p className="text-xs font-medium text-amber-700 bg-amber-500/10 px-2 py-1 rounded mb-4">Test mode</p>
            ) : null}
            {view.workflowName ? (
                <p className="text-xs text-muted-foreground mb-2">{view.workflowName}</p>
            ) : null}
            <FormRenderer page={view.page} submitLabel={view.page.submitButtonLabel} onSubmit={handleSubmit} />
        </div>
    );
}
