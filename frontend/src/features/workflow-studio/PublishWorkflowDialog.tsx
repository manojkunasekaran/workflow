import { useState } from 'react';
import { Info, UploadCloud } from 'lucide-react';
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

export interface PublishWorkflowDialogProps {
    open: boolean;
    onOpenChange: (open: boolean) => void;
    workflowName: string;
    currentPublishedVersion?: number | null;
    isDirty: boolean;
    hasWorkflowId: boolean;
    isPublishing: boolean;
    onConfirm: (changeNote?: string) => Promise<void>;
}

interface PublishDialogBodyProps {
    workflowName: string;
    currentPublishedVersion?: number | null;
    willSaveDraftFirst: boolean;
    isPublishing: boolean;
    onCancel: () => void;
    onConfirm: (changeNote?: string) => Promise<void>;
}

function PublishWorkflowDialogBody({
    workflowName,
    currentPublishedVersion,
    willSaveDraftFirst,
    isPublishing,
    onCancel,
    onConfirm,
}: PublishDialogBodyProps) {
    const [changeNote, setChangeNote] = useState('');
    const [submitError, setSubmitError] = useState<string | null>(null);

    const noteTooLong = changeNote.length > CHANGE_NOTE_MAX_LENGTH;

    const handleSubmit = async (event: React.FormEvent) => {
        event.preventDefault();
        if (noteTooLong || isPublishing) return;
        setSubmitError(null);
        try {
            const trimmed = changeNote.trim();
            await onConfirm(trimmed ? trimmed : undefined);
        } catch (error) {
            setSubmitError(getApiErrorMessage(error, 'Failed to publish workflow'));
        }
    };

    return (
        <form onSubmit={(e) => void handleSubmit(e)} className="flex min-h-0 flex-1 flex-col">
            <div className="min-h-0 flex-1 space-y-4 overflow-y-auto px-4 pb-5 pt-5 sm:px-6 sm:pt-6">
                <DialogHeader className="space-y-1.5 text-left">
                    <DialogTitle className="flex items-center gap-2">
                        <UploadCloud className="h-5 w-5 text-primary" aria-hidden />
                        <span>Publish workflow</span>
                    </DialogTitle>
                    <DialogDescription className="leading-relaxed">
                        Create an immutable snapshot of{' '}
                        <span className="font-medium text-foreground">
                            {workflowName.trim() || 'Untitled Workflow'}
                        </span>{' '}
                        and sync live triggers.
                    </DialogDescription>
                </DialogHeader>

                <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border bg-muted/40 px-3.5 py-2.5 text-xs">
                    <span className="text-muted-foreground">Live version status</span>
                    <span className="font-medium text-foreground">
                        {currentPublishedVersion != null
                            ? `Currently live: v${currentPublishedVersion} → New snapshot on publish`
                            : 'Not yet published → Creates initial live snapshot'}
                    </span>
                </div>

                {willSaveDraftFirst ? (
                    <div
                        data-testid="publish-save-first-notice"
                        className="flex items-start gap-2.5 rounded-lg border border-info/30 bg-info-muted/40 px-3.5 py-2.5 text-xs text-foreground"
                    >
                        <Info className="mt-0.5 h-4 w-4 shrink-0 text-info" aria-hidden />
                        <span>Unsaved edits will be saved to Draft before publishing.</span>
                    </div>
                ) : null}

                <div className="space-y-1.5">
                    <div className="flex items-center justify-between gap-2">
                        <Label htmlFor="publish-change-note" className="text-xs font-medium">
                            Change note <span className="font-normal text-muted-foreground">(optional)</span>
                        </Label>
                        <span
                            className={cn(
                                'text-[11px] tabular-nums',
                                noteTooLong ? 'font-medium text-danger' : 'text-muted-foreground',
                            )}
                        >
                            {changeNote.length}/{CHANGE_NOTE_MAX_LENGTH}
                        </span>
                    </div>
                    <Textarea
                        id="publish-change-note"
                        data-testid="publish-change-note-input"
                        value={changeNote}
                        onChange={(e) => setChangeNote(e.target.value)}
                        placeholder="Summarize what changed in this release (e.g. Updated retry timeout and webhook mapping)..."
                        rows={3}
                        disabled={isPublishing}
                        aria-invalid={noteTooLong}
                    />
                    {noteTooLong ? (
                        <p data-testid="publish-change-note-error" role="alert" className="text-xs text-danger">
                            Change note must be {CHANGE_NOTE_MAX_LENGTH} characters or fewer.
                        </p>
                    ) : null}
                </div>

                {submitError ? (
                    <ErrorBanner data-testid="publish-dialog-error" message={submitError} />
                ) : null}
            </div>

            <DialogFooter className="shrink-0 border-t border-border bg-muted/30 px-4 py-3.5 sm:px-6 sm:py-4">
                <Button type="button" variant="outline" onClick={onCancel} disabled={isPublishing}>
                    Cancel
                </Button>
                <Button
                    type="submit"
                    data-testid="publish-confirm-btn"
                    isLoading={isPublishing}
                    disabled={isPublishing || noteTooLong}
                >
                    {isPublishing ? 'Publishing...' : 'Publish'}
                </Button>
            </DialogFooter>
        </form>
    );
}

export function PublishWorkflowDialog({
    open,
    onOpenChange,
    workflowName,
    currentPublishedVersion,
    isDirty,
    hasWorkflowId,
    isPublishing,
    onConfirm,
}: PublishWorkflowDialogProps) {
    const willSaveDraftFirst = !hasWorkflowId || isDirty;

    return (
        <Dialog
            open={open}
            onOpenChange={(next) => {
                if (!isPublishing) onOpenChange(next);
            }}
        >
            <DialogContent
                data-testid="publish-workflow-dialog"
                className="flex max-h-[90vh] w-[calc(100%-1.5rem)] max-w-lg flex-col gap-0 p-0 sm:w-full"
            >
                {open ? (
                    <PublishWorkflowDialogBody
                        workflowName={workflowName}
                        currentPublishedVersion={currentPublishedVersion}
                        willSaveDraftFirst={willSaveDraftFirst}
                        isPublishing={isPublishing}
                        onCancel={() => onOpenChange(false)}
                        onConfirm={onConfirm}
                    />
                ) : null}
            </DialogContent>
        </Dialog>
    );
}
