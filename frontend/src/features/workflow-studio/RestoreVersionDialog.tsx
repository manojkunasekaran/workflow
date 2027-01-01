import { useState } from 'react';
import { AlertTriangle, FileEdit, RotateCcw, UploadCloud } from 'lucide-react';
import { getApiErrorMessage } from '@/api/apiErrors';
import type {
    RestoreWorkflowVersionRequest,
    RestoreWorkflowVersionResponse,
    WorkflowVersionSummary,
} from '@/types/api';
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
import { StatusBadge } from '@/components/ui/status-badge';
import { Textarea } from '@/components/ui/textarea';
import {
    CHANGE_NOTE_MAX_LENGTH,
    formatVersionTimestamp,
    snapshotTypeBadgeVariant,
    snapshotTypeLabel,
} from '@/features/workflow-studio/lib/versionFormatters';
import { cn } from '@/lib/utils';

export interface RestoreVersionDialogProps {
    open: boolean;
    onOpenChange: (open: boolean) => void;
    version: WorkflowVersionSummary | null;
    currentPublishedVersion?: number | null;
    isDirty: boolean;
    isRestoring?: boolean;
    onConfirmRestore: (
        version: number,
        payload: RestoreWorkflowVersionRequest,
    ) => Promise<RestoreWorkflowVersionResponse>;
}

interface RestoreDialogBodyProps {
    version: WorkflowVersionSummary;
    currentPublishedVersion?: number | null;
    isDirty: boolean;
    isBusy: boolean;
    onSubmittingChange: (submitting: boolean) => void;
    onCancel: () => void;
    onConfirmRestore: (
        version: number,
        payload: RestoreWorkflowVersionRequest,
    ) => Promise<RestoreWorkflowVersionResponse>;
}

function RestoreVersionDialogBody({
    version,
    currentPublishedVersion,
    isDirty,
    isBusy,
    onSubmittingChange,
    onCancel,
    onConfirmRestore,
}: RestoreDialogBodyProps) {
    const [restoreMode, setRestoreMode] = useState<'draft' | 'publish'>('draft');
    const [changeNote, setChangeNote] = useState('');
    const [submitError, setSubmitError] = useState<string | null>(null);

    const noteTooLong = changeNote.length > CHANGE_NOTE_MAX_LENGTH;
    const publishImmediately = restoreMode === 'publish';

    const handleSubmit = async (event: React.FormEvent) => {
        event.preventDefault();
        if (noteTooLong || isBusy) return;
        onSubmittingChange(true);
        setSubmitError(null);
        try {
            const trimmed = changeNote.trim();
            await onConfirmRestore(version.version, {
                publish: publishImmediately,
                ...(trimmed ? { changeNote: trimmed } : {}),
            });
        } catch (error) {
            setSubmitError(getApiErrorMessage(error, `Failed to restore version v${version.version}`));
        } finally {
            onSubmittingChange(false);
        }
    };

    return (
        <form onSubmit={(e) => void handleSubmit(e)} className="flex min-h-0 flex-1 flex-col">
            <div className="min-h-0 flex-1 space-y-4 overflow-y-auto px-4 pb-5 pt-5 sm:px-6 sm:pt-6">
                <DialogHeader className="space-y-1.5 text-left">
                    <DialogTitle className="flex items-center gap-2">
                        <RotateCcw className="h-5 w-5 text-primary" aria-hidden />
                        <span>Restore version v{version.version}</span>
                    </DialogTitle>
                    <DialogDescription className="leading-relaxed">
                        Choose whether to restore snapshot{' '}
                        <span className="font-medium text-foreground">v{version.version}</span> into your
                        working Draft or restore and publish it immediately.
                    </DialogDescription>
                </DialogHeader>

                <div className="rounded-lg border border-border bg-muted/35 p-3.5 text-xs">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex items-center gap-2">
                            <span className="font-mono text-sm font-semibold text-foreground">
                                v{version.version}
                            </span>
                            <StatusBadge
                                variant={snapshotTypeBadgeVariant(version.snapshotType)}
                                size="sm"
                            >
                                {snapshotTypeLabel(version.snapshotType)}
                            </StatusBadge>
                        </div>
                        <span className="text-muted-foreground">
                            {version.taskCount} task{version.taskCount === 1 ? '' : 's'}
                            {version.triggerType ? ` · ${version.triggerType}` : ''}
                        </span>
                    </div>
                    <p className="mt-1.5 font-medium text-foreground">{version.name}</p>
                    <p className="mt-0.5 text-muted-foreground">
                        Saved {formatVersionTimestamp(version.publishedAt)}
                        {version.publishedByEmail ? ` by ${version.publishedByEmail}` : ''}
                    </p>
                </div>

                {isDirty ? (
                    <div
                        data-testid="restore-dirty-warning"
                        className="flex items-start gap-2.5 rounded-lg border border-warning/30 bg-warning-muted/30 px-3.5 py-2.5 text-xs text-foreground"
                    >
                        <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden />
                        <span>
                            Unsaved local edits in the studio will be replaced when this version is
                            restored.
                        </span>
                    </div>
                ) : null}

                <div className="space-y-2" role="radiogroup" aria-label="Restore target mode">
                    <Label className="text-xs font-medium">Restore destination</Label>
                    <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                        <button
                            type="button"
                            role="radio"
                            aria-checked={restoreMode === 'draft'}
                            data-testid="restore-mode-draft"
                            disabled={isBusy}
                            onClick={() => setRestoreMode('draft')}
                            className={cn(
                                'flex flex-col items-start gap-1.5 rounded-lg border p-3.5 text-left transition-all',
                                restoreMode === 'draft'
                                    ? 'border-primary bg-primary/5 ring-1 ring-primary'
                                    : 'border-border bg-background hover:bg-muted/40',
                            )}
                        >
                            <div className="flex w-full items-center justify-between gap-2">
                                <span className="inline-flex items-center gap-1.5 text-xs font-semibold text-foreground">
                                    <FileEdit className="h-3.5 w-3.5 text-muted-foreground" aria-hidden />
                                    Restore to Draft
                                </span>
                                <span className="rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">
                                    Default
                                </span>
                            </div>
                            <p className="text-[11px] leading-relaxed text-muted-foreground">
                                Updates your working Draft only.
                                {currentPublishedVersion != null
                                    ? ` Live triggers keep running v${currentPublishedVersion} until you publish.`
                                    : ' Live triggers remain inactive until you publish.'}
                            </p>
                        </button>

                        <button
                            type="button"
                            role="radio"
                            aria-checked={restoreMode === 'publish'}
                            data-testid="restore-mode-publish"
                            disabled={isBusy}
                            onClick={() => setRestoreMode('publish')}
                            className={cn(
                                'flex flex-col items-start gap-1.5 rounded-lg border p-3.5 text-left transition-all',
                                restoreMode === 'publish'
                                    ? 'border-primary bg-primary/5 ring-1 ring-primary'
                                    : 'border-border bg-background hover:bg-muted/40',
                            )}
                        >
                            <div className="flex w-full items-center justify-between gap-2">
                                <span className="inline-flex items-center gap-1.5 text-xs font-semibold text-foreground">
                                    <UploadCloud className="h-3.5 w-3.5 text-success" aria-hidden />
                                    Restore &amp; Publish immediately
                                </span>
                            </div>
                            <p className="text-[11px] leading-relaxed text-muted-foreground">
                                Restores into Draft and immediately publishes a new live version, syncing
                                all active triggers.
                            </p>
                        </button>
                    </div>
                </div>

                <div className="space-y-1.5">
                    <div className="flex items-center justify-between gap-2">
                        <Label htmlFor="restore-change-note" className="text-xs font-medium">
                            Audit / change note{' '}
                            <span className="font-normal text-muted-foreground">(optional)</span>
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
                        id="restore-change-note"
                        data-testid="restore-change-note-input"
                        value={changeNote}
                        onChange={(e) => setChangeNote(e.target.value)}
                        placeholder="Why are you restoring this version? (e.g. Reverting broken webhook mapping)..."
                        rows={2}
                        disabled={isBusy}
                        aria-invalid={noteTooLong}
                    />
                    {noteTooLong ? (
                        <p data-testid="restore-change-note-error" role="alert" className="text-xs text-danger">
                            Change note must be {CHANGE_NOTE_MAX_LENGTH} characters or fewer.
                        </p>
                    ) : null}
                </div>

                {submitError ? (
                    <ErrorBanner data-testid="restore-dialog-error" message={submitError} />
                ) : null}
            </div>

            <DialogFooter className="shrink-0 border-t border-border bg-muted/30 px-4 py-3.5 sm:px-6 sm:py-4">
                <Button type="button" variant="outline" onClick={onCancel} disabled={isBusy}>
                    Cancel
                </Button>
                <Button
                    type="submit"
                    data-testid="restore-confirm-btn"
                    isLoading={isBusy}
                    disabled={isBusy || noteTooLong}
                >
                    {isBusy
                        ? publishImmediately
                            ? 'Restoring & Publishing...'
                            : 'Restoring...'
                        : publishImmediately
                          ? 'Restore & Publish'
                          : 'Restore to Draft'}
                </Button>
            </DialogFooter>
        </form>
    );
}

export function RestoreVersionDialog({
    open,
    onOpenChange,
    version,
    currentPublishedVersion,
    isDirty,
    isRestoring: isRestoringProp = false,
    onConfirmRestore,
}: RestoreVersionDialogProps) {
    const [submitting, setSubmitting] = useState(false);
    const isBusy = Boolean(isRestoringProp) || submitting;

    return (
        <Dialog
            open={open}
            onOpenChange={(next) => {
                if (!isBusy) onOpenChange(next);
            }}
        >
            <DialogContent
                data-testid="restore-version-dialog"
                overlayClassName="z-[100]"
                className="z-[100] flex max-h-[90vh] w-[calc(100%-1.5rem)] max-w-xl flex-col gap-0 p-0 sm:w-full"
            >
                {open && version ? (
                    <RestoreVersionDialogBody
                        key={`${version.id}-${version.version}`}
                        version={version}
                        currentPublishedVersion={currentPublishedVersion}
                        isDirty={isDirty}
                        isBusy={isBusy}
                        onSubmittingChange={setSubmitting}
                        onCancel={() => {
                            if (!isBusy) onOpenChange(false);
                        }}
                        onConfirmRestore={onConfirmRestore}
                    />
                ) : null}
            </DialogContent>
        </Dialog>
    );
}
