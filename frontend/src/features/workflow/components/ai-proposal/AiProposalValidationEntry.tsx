import { useEffect, useId, useRef, useState } from 'react';
import { FileJson } from 'lucide-react';
import { Button } from '@/components/ui/button';
import {
    Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle, DialogTrigger,
} from '@/components/ui/dialog';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import type { AuthMeResponse } from '@/api/authApi';
import { useAuthStore } from '@/auth/authStore';
import { AiProposalReview } from './AiProposalReview';
import { MAX_PROPOSAL_BYTES, validateSuppliedProposal } from './proposalValidationApi';
import type { ProposalPreviewState } from './proposalPreview';

/** Presentation scope only; the server rechecks real session, tenant, role and draft. */
function scopeOf(me: AuthMeResponse | null): string | null {
    if (me?.authMode !== 'OAUTH' || me.signInRequired || me.platformAdmin || !me.userId || !me.activeOrganizationId
        || !Array.isArray(me.organizations) || !me.organizations.some(org => org.id === me.activeOrganizationId && org.role === 'ORGANIZATION_ADMIN')) return null;
    return JSON.stringify([me.userId, me.activeOrganizationId]);
}

export function AiProposalValidationEntry({ workflowId, draftVersion }: { workflowId: string; draftVersion: number }) {
    const scope = useAuthStore(state => scopeOf(state.me));
    if (!scope || !/^[A-Za-z0-9_-]{1,128}$/.test(workflowId)
        || !Number.isInteger(draftVersion) || draftVersion < 1 || draftVersion > 2147483647) return null;
    return <ScopedEntry key={JSON.stringify([scope, workflowId, draftVersion])}
        scope={scope} workflowId={workflowId} draftVersion={draftVersion} />;
}

function ScopedEntry({ scope, workflowId, draftVersion }: {
    scope: string; workflowId: string; draftVersion: number;
}) {
    const [open, setOpen] = useState(false);
    return (
        <Dialog open={open} onOpenChange={setOpen}>
            <DialogTrigger asChild>
                <Button type="button" variant="outline" size="sm"
                    className="h-6 gap-1 px-2 text-[11px] sm:h-[var(--density-control-h-sm)] sm:px-3 sm:text-xs"
                    aria-label="Review supplied proposal">
                    <FileJson aria-hidden className="h-3.5 w-3.5 sm:h-4 sm:w-4" />
                    <span>Review proposal</span>
                </Button>
            </DialogTrigger>
            {open && (
                <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-2xl">
                    <DialogHeader>
                        <DialogTitle>Validate supplied workflow proposal</DialogTitle>
                        <DialogDescription>
                            Review JSON you already have for saved draft version {draftVersion}.
                            This is schema validation only. It does not generate a proposal,
                            contact an AI provider, select a key or save, publish or run a workflow.
                        </DialogDescription>
                    </DialogHeader>
                    <ProposalInput scope={scope} workflowId={workflowId} draftVersion={draftVersion} />
                </DialogContent>
            )}
        </Dialog>
    );
}

function ProposalInput({ scope, workflowId, draftVersion }: {
    scope: string; workflowId: string; draftVersion: number;
}) {
    const id = useId();
    const [supplied, setSupplied] = useState('');
    const [state, setState] = useState<ProposalPreviewState>({ status: 'empty' });
    const pending = useRef<AbortController | null>(null);
    const bytes = new TextEncoder().encode(supplied).byteLength;
    const tooLarge = bytes > MAX_PROPOSAL_BYTES;
    const loading = state.status === 'loading';

    useEffect(() => () => {
        pending.current?.abort();
        pending.current = null;
    }, []);

    async function validate(event: React.FormEvent) {
        event.preventDefault();
        if (!supplied.trim() || tooLarge || pending.current || scopeOf(useAuthStore.getState().me) !== scope) return;
        const controller = new AbortController();
        pending.current = controller;
        setState({ status: 'loading' });
        let result: ProposalPreviewState;
        try {
            result = await validateSuppliedProposal(workflowId, draftVersion, supplied, controller.signal);
        } catch {
            result = { status: 'unavailable' };
        }
        if (pending.current !== controller || controller.signal.aborted
            || scopeOf(useAuthStore.getState().me) !== scope) return;
        pending.current = null;
        setState(result);
    }

    return (
        <div className="space-y-4">
            <form onSubmit={event => void validate(event)} className="space-y-3">
                <div className="space-y-1.5">
                    <div className="flex items-center justify-between gap-2">
                        <Label htmlFor={id}>Paste proposal JSON</Label>
                        <Button type="button" variant="ghost" size="sm" onClick={() => {
                            pending.current?.abort();
                            pending.current = null;
                            setSupplied(JSON.stringify({ schemaVersion: 1, trigger: 'MANUAL', tasks: [
                                { taskId: 'step_1', type: 'WAIT', nextTaskId: null, parameters: { duration: 1000 } },
                            ] }, null, 2));
                            setState({ status: 'empty' });
                        }}>Use local example</Button>
                    </div>
                    <Textarea id={id} aria-describedby={id + '-help'} rows={7} maxLength={MAX_PROPOSAL_BYTES}
                        spellCheck={false} autoComplete="off" className="font-mono text-xs"
                        value={supplied}
                        onChange={event => {
                            pending.current?.abort();
                            pending.current = null;
                            const next = event.target.value;
                            // Never silently truncate or preserve a previous successful preview.
                            setSupplied(next.length <= MAX_PROPOSAL_BYTES ? next : '');
                            setState(next.length <= MAX_PROPOSAL_BYTES ? { status: 'empty' } : { status: 'unavailable' });
                        }} />
                    <p id={id + '-help'} className="text-xs text-muted-foreground">
                        Only a sequential manual-trigger v1 review skeleton with wait and supported data-transform
                        steps is accepted. Do not include credentials, prompts, secrets, expressions or input data.
                        { ' ' }{bytes}/{MAX_PROPOSAL_BYTES} UTF-8 bytes.
                    </p>
                    {tooLarge && <p role="alert" className="text-sm text-destructive">Proposal exceeds the byte limit.</p>}
                </div>
                <Button type="submit" disabled={!supplied.trim() || tooLarge || loading}>
                    {loading ? 'Validating…' : 'Validate supplied proposal'}
                </Button>
            </form>
            {state.status === 'denied' && (
                <p role="alert" className="text-sm text-muted-foreground">
                    Validation is unavailable for this saved draft. Refresh the draft and check organization access.
                </p>
            )}
            <AiProposalReview state={state} supplied />
        </div>
    );
}
