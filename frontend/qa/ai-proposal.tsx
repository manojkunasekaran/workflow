import { StrictMode, useState } from 'react';
import { createRoot } from 'react-dom/client';
import '@/index.css';
import { AiProposalReview } from '@/features/workflow/components/ai-proposal/AiProposalReview';
import type { ProposalPreviewState } from '@/features/workflow/components/ai-proposal/proposalPreview';
const projection = { schemaVersion: 1, trigger: 'MANUAL', tasks: [
    { taskId: 'step_1', nextTaskId: 'step_2', type: 'WAIT', parameters: { duration: 1500 } },
    { taskId: 'step_2', nextTaskId: null, type: 'DATA_TRANSFORM', parameters: { operation: 'JSON_STRINGIFY' } },
] };
document.documentElement.classList.toggle('dark', new URLSearchParams(location.search).get('theme') === 'dark');
function Harness() {
    const [status, setStatus] = useState('available');
    const state: ProposalPreviewState = status === 'available' ? { status: 'available', projection }
        : status === 'invalid' ? { status: 'available', projection: { ...projection, prompt: 'synthetic-private-value' } }
        : status === 'denied' ? { status: 'denied' }
        : status === 'loading' ? { status: 'loading' } : { status: 'empty' };
    return <main className="mx-auto max-w-3xl p-4 space-y-4">
        <label htmlFor="fixture">QA-only fixture</label>
        <select id="fixture" value={status} onChange={e => setStatus(e.target.value)} className="block rounded border bg-background text-foreground p-2">
            {['available','invalid','denied','loading','empty'].map(s => <option key={s}>{s}</option>)}
        </select>
        <AiProposalReview key={status} state={state} />
    </main>;
}
createRoot(document.getElementById('ai-proposal-qa-root')!).render(<StrictMode><Harness /></StrictMode>);
