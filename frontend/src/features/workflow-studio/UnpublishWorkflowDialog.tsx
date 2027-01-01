import { useState } from 'react';
import { AlertTriangle } from 'lucide-react';
import { getApiErrorMessage } from '@/api/apiErrors';
import { Button } from '@/components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '@/components/ui/dialog';
import { ErrorBanner } from '@/components/ui/error-banner';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import { CHANGE_NOTE_MAX_LENGTH } from '@/features/workflow-studio/lib/versionFormatters';
import { cn } from '@/lib/utils';

export interface UnpublishWorkflowDialogProps {
    open: boolean;
    onOpenChange: (open: boolean) => void;
    workflowName: string;
    publishedVersion?: number | null;
    isUnpublishing: boolean;
    onConfirm: (note?: string) => Promise<void>;
}

interface UnpublishDialogBodyProps {
    workflowName: string;
    publishedVersion?: number | null;
    isUnpublishing: boolean;
    onCancel: () => void;
    onConfirm: (note?: string) => Promise<void>;
}

function UnpublishWorkflowDialogBody({
    workflowName,
    publishedVersion,
    isUnpublishing,
    onCancel,
    onConfirm,
}: UnpublishDialogBodyProps) {
    const [note, setNote] = useState('');
    const [submitError, setSubmitError] = useState<string | null>(null);

    const noteTooLong = note.length > CHANGE_NOTE_MAX_LENGTH;

    const handleSubmit = async (event: React.FormEvent) => {
        event.preventDefault();
        if (noteTooLong || isUnpublishing) return;
        setSubmitError(null);
        try {
            const trimmed = note.trim();
            await onConfirm(trimmed ? trimmed : undefined);
        } catch (error) {
            setSubmitError(getApiErrorMessage(error, 'Failed to unpublish workflow'));
        }
    };

    return (
        <form onSubmit={(e) => void handleSubmit(e)} className="flex min-h-0 flex-1 flex-col">
            <div className="min-h-0 flex-1 space-y-4 overflow-y-auto px-4 pb-5 pt-5 sm:px-6 sm:pt-6">
                <DialogHeader className="space-y-1.5 text-left">
                    <DialogTitle className="flex items-center gap-2">
                        <AlertTriangle className="h-5 w-5 text-warning" aria-hidden />
                        <span>Unpublish workflow</span>
                    </DialogTitle>
                    <DialogDescription className="leading-relaxed">
                        Deactivate live triggers for{' '}
                        <span className="font-medium text-foreground">
                            {workflowName.trim() || 'Untitled Workflow'}
                        </span>
                        {publishedVersion != null ? ` (currently v${publishedVersion})` : ''}.
                    </DialogDescription>
                </DialogHeader>

                <div className="rounded-lg border border-warning/30 bg-warning-muted/30 px-3.5 py-2.5 text-xs leading-relaxed text-foreground">
                    Existing executions are not cancelled by unpublishing. Version snapshots and audit history remain
                    preserved. Guarded mode supports MANUAL workflows without trigger or form registrations; other
                    trigger types need coordinated deactivation.
                </div>

                <div className="space-y-1.5">
                    <div className="flex items-center justify-between gap-2">
                        <Label htmlFor="unpublish-note" className="text-xs font-medium">
                            Reason <span className="font-normal text-muted-foreground">(optional)</span>
                        </Label>
                        <span
                            className={cn(
                                'text-[11px] tabular-nums',
                                noteTooLong ? 'font-medium text-danger' : 'text-muted-foreground',
                            )}
                        >
                            {note.length}/{CHANGE_NOTE_MAX_LENGTH}
                        </span>
                    </div>
                    <Textarea
                        id="unpublish-note"
                        data-testid="unpublish-note-input"
                        value={note}
                        onChange={(e) => setNote(e.target.value)}
                        placeholder="Optional note (leave blank for guarded manual unpublish)"
                        rows={2}
                        disabled={isUnpublishing}
                        aria-invalid={noteTooLong}
                    />
                    {noteTooLong ? (
                        <p data-testid="unpublish-note-error" role="alert" className="text-xs text-danger">
                            Note must be {CHANGE_NOTE_MAX_LENGTH} characters or fewer.
                        </p>
                    ) : null}
                </div>

                {submitError ? (
                    <ErrorBanner data-testid="unpublish-dialog-error" message={submitError} />
                ) : null}
            </div>

            <DialogFooter className="shrink-0 border-t border-border bg-muted/30 px-4 py-3.5 sm:px-6 sm:py-4">
                <Button type="button" variant="outline" onClick={onCancel} disabled={isUnpublishing}>
                    Cancel
                </Button>
                <Button
                    type="submit"
                    variant="destructive"
                    data-testid="unpublish-confirm-btn"
                    isLoading={isUnpublishing}
                    disabled={isUnpublishing || noteTooLong}
                >
                    {isUnpublishing ? 'Unpublishing...' : 'Unpublish'}
                </Button>
            </DialogFooter>
        </form>
    );
}

export function UnpublishWorkflowDialog({
    open,
    onOpenChange,
    workflowName,
    publishedVersion,
    isUnpublishing,
    onConfirm,
}: UnpublishWorkflowDialogProps) {
    return (
        <Dialog
            open={open}
            onOpenChange={(next) => {
                if (!isUnpublishing) onOpenChange(next);
            }}
        >
            <DialogContent
                data-testid="unpublish-workflow-dialog"
                className="flex max-h-[90vh] w-[calc(100%-1.5rem)] max-w-lg flex-col gap-0 p-0 sm:w-full"
            >
                {open ? (
                    <UnpublishWorkflowDialogBody
                        workflowName={workflowName}
                        publishedVersion={publishedVersion}
                        isUnpublishing={isUnpublishing}
                        onCancel={() => onOpenChange(false)}
                        onConfirm={onConfirm}
                    />
                ) : null}
            </DialogContent>
        </Dialog>
    );
}
