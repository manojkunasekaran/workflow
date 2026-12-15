import { useEffect, useState } from 'react';
import { isAxiosError } from 'axios';
import { Label } from '@/components/ui/label';
import { ErrorBanner } from '@/components/ui/error-banner';
import { LoaderState } from '@/components/ui/loader-state';
import { orgWebhookSettingsApi } from '@/api/orgWebhookSettingsApi';
import { cn } from '@/lib/utils';

/**
 * Organization switch that permits open (unverified) webhooks. Only organization
 * administrators can change it; the server enforces that, and this UI reports the refusal.
 */
export function OrgWebhookSettings() {
  const [allowOpen, setAllowOpen] = useState<boolean | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [saved, setSaved] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let cancelled = false;
    orgWebhookSettingsApi
      .get()
      .then((settings) => {
        if (cancelled) return;
        setError(null);
        setAllowOpen(settings.allowOpenWebhooks);
      })
      .catch(() => {
        if (!cancelled) setError('Unable to load webhook security settings. Please try again.');
      });
    return () => {
      cancelled = true;
    };
  }, [attempt]);

  const retry = () => setAttempt((n) => n + 1);

  const toggle = async () => {
    if (allowOpen === null) return;
    setError(null);
    setSaved(false);
    setIsSaving(true);
    try {
      const updated = await orgWebhookSettingsApi.update({ allowOpenWebhooks: !allowOpen });
      setAllowOpen(updated.allowOpenWebhooks);
      setSaved(true);
    } catch (err) {
      setError(
        isAxiosError(err) && err.response?.status === 403
          ? 'Only organization administrators can change webhook security settings.'
          : 'Unable to save webhook security settings. Please try again.',
      );
    } finally {
      setIsSaving(false);
    }
  };

  if (allowOpen === null && error === null) {
    return <LoaderState className="py-8" />;
  }

  return (
    <div className="space-y-4 border-t pt-6" data-testid="org-webhook-section">
      <div>
        <h3 className="text-base font-semibold">Webhook security</h3>
        <p className="text-sm text-muted-foreground">
          Open webhooks accept events without any signature check. Allow them only when a sender cannot sign
          requests.
        </p>
      </div>
      {error ? <ErrorBanner message={error} onRetry={retry} /> : null}
      {saved ? <p className="text-sm text-success">Webhook security settings saved.</p> : null}
      <div className="flex items-center justify-between gap-4">
        <Label htmlFor="org-allow-open-webhooks" className="text-sm font-medium">
          Allow open webhooks (no verification)
        </Label>
        <button
          id="org-allow-open-webhooks"
          type="button"
          role="switch"
          aria-checked={allowOpen === true}
          disabled={allowOpen === null || isSaving}
          onClick={() => void toggle()}
          className={cn(
            'inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border-2 border-transparent transition-colors disabled:cursor-not-allowed disabled:opacity-60',
            allowOpen === true ? 'bg-primary' : 'bg-input',
          )}
        >
          <span
            className={cn(
              'pointer-events-none block h-4 w-4 rounded-full bg-background shadow-lg ring-0 transition-transform',
              allowOpen === true ? 'translate-x-4' : 'translate-x-0',
            )}
          />
        </button>
      </div>
    </div>
  );
}
