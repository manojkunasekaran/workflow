import { useId, useState } from 'react';
import { ChevronDown, ChevronUp, Copy } from 'lucide-react';
import { Button } from '@/components/ui/button';

export function TaskExecutionOutput({ executionData }: { executionData: unknown }) {
    const panelId = useId();
    const [open, setOpen] = useState(true);
    const [copyResult, setCopyResult] = useState<{ text: string; status: 'pending' | 'copied' | 'failed' } | null>(null);

    if (executionData == null) return null;

    let text: string;
    try {
        text = JSON.stringify(executionData, null, 2) ?? String(executionData);
    } catch {
        text = String(executionData);
    }

    const copyState = copyResult?.text === text ? copyResult.status : 'idle';
    const copyPending = copyResult?.status === 'pending';

    async function copyOutput() {
        if (copyPending) return;
        setCopyResult({ text, status: 'pending' });
        try {
            await navigator.clipboard.writeText(text);
            setCopyResult({ text, status: 'copied' });
        } catch {
            // Clipboard permissions or availability may vary. Never log output data.
            setCopyResult({ text, status: 'failed' });
        }
    }

    return (
        <section className="min-w-0 space-y-2">
            <Button
                type="button"
                variant="ghost"
                size="sm"
                data-testid="execution-output-toggle"
                className="w-full justify-between px-0 text-left text-xs font-semibold uppercase tracking-wider text-muted-foreground"
                aria-expanded={open}
                aria-controls={panelId}
                onClick={() => setOpen((value) => !value)}
            >
                Output data
                {open ? <ChevronUp aria-hidden /> : <ChevronDown aria-hidden />}
            </Button>
            <div id={panelId} hidden={!open} className="space-y-2">
                <div className="flex flex-wrap items-center justify-end gap-2">
                    <span role="status" data-testid="execution-output-status" className="min-w-0 break-words text-xs text-foreground">
                        {copyState === 'copied' ? 'Output copied.' : copyState === 'failed'
                            ? 'Could not copy. Select and copy the output manually.'
                            : copyState === 'pending' ? 'Copying output…' : ''}
                    </span>
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        data-testid="execution-output-copy"
                        aria-disabled={copyPending}
                        onClick={() => void copyOutput()}
                    >
                        <Copy aria-hidden />
                        Copy output
                    </Button>
                </div>
                <pre
                    data-testid="execution-output-region"
                    role="region"
                    aria-label="Task output data"
                    tabIndex={0}
                    className="scrollbar-thin max-h-56 overflow-auto rounded-md border border-border bg-muted/40 p-3 font-mono text-xs leading-relaxed text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                >
                    {text}
                </pre>
            </div>
        </section>
    );
}
