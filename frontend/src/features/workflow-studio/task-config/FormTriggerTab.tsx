import { useRef, useState } from 'react';
import { Info } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Button } from '@/components/ui/button';
import { FormSchemaBuilder } from '@/features/forms/builder/FormSchemaBuilder';
import { defaultLandingFormSchema } from '@/types/form';
import type { FormTriggerConfig } from '@/types/form';

interface FormTriggerTabProps {
    config: FormTriggerConfig;
    onChange: (next: FormTriggerConfig) => void;
}

export function FormTriggerTab({ config, onChange }: FormTriggerTabProps) {
    const [copyFeedback, setCopyFeedback] = useState<{ slug: string; message: string } | null>(null);
    const copyAttempt = useRef(0);
    const slug = config.slug ?? '';
    const publicUrl = slug ? `${window.location.origin}/f/${encodeURIComponent(slug)}` : '';
    const testUrl = slug ? `${window.location.origin}/f/${encodeURIComponent(slug)}?test=1` : '';
    const embedCode = slug
        ? `<iframe src="${publicUrl}" title="Form" width="100%" height="640" style="border:0;" loading="lazy"></iframe>`
        : '';

    const copy = async (label: string, text: string) => {
        const attempt = ++copyAttempt.current;
        let message: string;
        try {
            await navigator.clipboard.writeText(text);
            message = `${label} copied.`;
        } catch {
            message = 'Could not copy. Try again in a secure browser context.';
        }
        if (copyAttempt.current === attempt) setCopyFeedback({ slug, message });
    };

    return (
        <div className="space-y-6">
            <div className="rounded-md border border-info/30 bg-info-muted/30 p-3 text-xs text-muted-foreground flex items-start gap-2.5">
                <Info className="h-4 w-4 shrink-0 text-info mt-0.5" />
                <span>
                    Single-page forms work automatically from this trigger without needing any form nodes on the canvas. Add canvas <strong>Form</strong> nodes only when you need multi-step forms or customized mid-flow completion screens.
                </span>
            </div>

            <div className="space-y-1.5">
                <Label htmlFor="form-url-slug">Form URL slug</Label>
                <Input
                    id="form-url-slug"
                    value={slug}
                    placeholder="contact-us"
                    onChange={(e) => onChange({ ...config, slug: e.target.value.trim().toLowerCase().replace(/\s+/g, '-') })}
                />
                {publicUrl ? (
                    <div className="grid gap-3">
                        <section aria-labelledby="form-production-link" className="rounded-lg border bg-card p-3 space-y-2">
                            <h3 id="form-production-link" className="text-sm font-medium">Production form · Public</h3>
                            <p className="text-xs text-muted-foreground">Available to anyone with the link after publishing.</p>
                            <p className="text-xs break-all">{publicUrl}</p>
                            <div className="flex flex-wrap gap-2">
                                <Button type="button" variant="outline" size="sm" onClick={() => void copy('Public URL', publicUrl)}>
                                    Copy public URL
                                </Button>
                                <Button type="button" variant="outline" size="sm" onClick={() => void copy('Embed HTML', embedCode)}>
                                    Copy embed HTML
                                </Button>
                            </div>
                        </section>
                        <section aria-labelledby="form-private-test-link" className="rounded-lg border bg-card p-3 space-y-2">
                            <h3 id="form-private-test-link" className="text-sm font-medium">Test form · Organization only</h3>
                            <p className="text-xs text-muted-foreground">Sign in to the same organization to test the saved draft. External test links are not available yet; this link is not for external recipients.</p>
                            <p className="text-xs break-all">{testUrl}</p>
                            <Button type="button" variant="outline" size="sm" onClick={() => void copy('Organization test URL', testUrl)}>
                                Copy organization test URL
                            </Button>
                        </section>
                    </div>
                ) : (
                    <p className="text-xs text-muted-foreground">Set a URL slug to access the saved form.</p>
                )}
                <p role="status" className="text-xs text-muted-foreground">{copyFeedback?.slug === slug ? copyFeedback.message : ''}</p>
            </div>

            <div className="space-y-2">
                <Label>Landing page</Label>
                <FormSchemaBuilder
                    value={config.landingPage ?? defaultLandingFormSchema()}
                    onChange={(landingPage) => onChange({ ...config, landingPage })}
                />
            </div>

            <div className="space-y-1.5">
                <Label htmlFor="form-completion-message">Completion message (optional)</Label>
                <Input
                    id="form-completion-message"
                    value={config.completionMessage ?? ''}
                    onChange={(e) => onChange({ ...config, completionMessage: e.target.value })}
                />
            </div>
            <div className="space-y-1.5">
                <Label htmlFor="form-completion-redirect">Redirect URL after submit (optional)</Label>
                <Input
                    id="form-completion-redirect"
                    value={config.redirectUrl ?? ''}
                    onChange={(e) => onChange({ ...config, redirectUrl: e.target.value })}
                />
            </div>
        </div>
    );
}
