import { useId } from 'react';
import { Clock3, FileJson, LockKeyhole, Sparkles } from 'lucide-react';
import { decodeProposalPreview, type ProposalPreviewState } from './proposalPreview';

export function AiProposalReview({ state, supplied = false }: { state: ProposalPreviewState; supplied?: boolean }) {
    const title = useId();
    const proposal = state.status === 'available' ? decodeProposalPreview(state.projection) : null;
    const unavailable = state.status === 'unavailable' || (state.status === 'available' && !proposal);
    return (
        <section aria-labelledby={title} className="min-w-0 space-y-4 rounded-xl border bg-card p-[var(--density-card-p)] text-card-foreground">
            <header className="space-y-2">
                <div className="flex flex-wrap items-center gap-2">
                    <Sparkles aria-hidden className="h-5 w-5 shrink-0" />
                    <h2 id={title} className="text-xl font-semibold tracking-tight">{supplied ? 'Supplied workflow proposal' : 'AI workflow proposal'}</h2>
                    <span className="rounded-md border px-2 py-1 text-xs font-medium">Review only</span>
                </div>
                <p className="text-sm">Inspect the suggested steps before any future editing. Nothing is saved, published or executed here.</p>
            </header>
            {state.status === 'loading' && <p role="status" className="text-sm">Waiting for a verified proposal…</p>}
            {state.status === 'denied' && <p role="status" className="text-sm">Permission required to view a proposal.</p>}
            {state.status === 'empty' && <p role="status" className="text-sm">No verified proposal is available.</p>}
            {unavailable && <p role="alert" className="rounded-md border p-3 text-sm">Proposal unavailable. Its structure could not be verified. No steps are shown.</p>}
            {proposal && (
                <>
                    <dl className="grid grid-cols-1 gap-3 rounded-lg border bg-card p-3 sm:grid-cols-3">
                        <div><dt className="text-xs">Trigger</dt><dd className="font-semibold">Manual</dd></div>
                        <div><dt className="text-xs">Proposed steps</dt><dd className="font-semibold tabular-nums">{proposal.steps.length}</dd></div>
                        <div><dt className="text-xs">Total planned wait</dt><dd className="font-semibold tabular-nums">{(proposal.totalWaitMs / 1000).toLocaleString('en-US', { maximumFractionDigits: 3 })} s</dd></div>
                    </dl>
                    <h3 className="font-semibold">Ordered workflow steps</h3>
                    <ol className="list-decimal space-y-3 pl-6">
                        {proposal.steps.map((step, index) => (
                            <li key={index} className="min-w-0 rounded-lg border bg-card p-3">
                                <div className="flex items-center gap-2 font-medium">
                                    {step.type === 'WAIT' ? <Clock3 aria-hidden className="h-4 w-4" /> : <FileJson aria-hidden className="h-4 w-4" />}
                                    {step.type === 'WAIT' ? 'Wait' : 'Data transform'}
                                </div>
                                {step.type === 'WAIT' ? (
                                    <p className="mt-2 text-sm tabular-nums">Duration: {step.durationMs.toLocaleString('en-US')} ms. Verify the timing.</p>
                                ) : (
                                    <div className="mt-2 space-y-1 text-sm">
                                        <p>Operation: {step.operation === 'JSON_STRINGIFY' ? 'Convert to JSON string' : 'Flatten array'}</p>
                                        <p className="font-semibold">Human input required</p>
                                        <p>No input binding has been proposed. This step is incomplete.</p>
                                    </div>
                                )}
                                <details className="mt-2">
                                    <summary className="min-h-11 cursor-pointer rounded-md py-3 text-sm font-medium focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-current">Review notes for step {index + 1}</summary>
                                    <p className="text-sm">{step.type === 'WAIT'
                                        ? 'Confirm this delay is appropriate. It must be independently validated when editing is enabled.'
                                        : 'An authorized editor must configure the source data and validate the actual workflow before execution.'}</p>
                                </details>
                            </li>
                        ))}
                    </ol>
                </>
            )}
            <aside className="flex items-start gap-2 rounded-lg border bg-card p-3 text-sm">
                <LockKeyhole aria-hidden className="mt-0.5 h-4 w-4 shrink-0" />
                <p><strong>Authoring is not connected.</strong> No provider request or apply action is available. Future authoring requires your authorized provider credentials, human review and server validation.</p>
            </aside>
        </section>
    );
}
