import { API_BASE_URL } from '@/api/config';
import type { FormPublicView, FormSubmitRequest, FormSubmitResponse } from '@/types/form';

// Public responses can contain proxy pages, internal diagnostics or sensitive
// payloads. Never read or include non-success response bodies in client errors.
class PublicFormRequestError extends Error {
    readonly status: number;

    constructor(status: number) {
        super('Public form request failed');
        this.status = status;
    }
}

export function publicFormErrorMessage(error: unknown, operation: 'load' | 'submit'): string {
    const status = error instanceof PublicFormRequestError ? error.status : undefined;
    if (status === 401 || status === 403 || status === 404 || status === 410) {
        return operation === 'load'
            ? 'This form is unavailable. Check the link or contact the form owner.'
            : 'This form or session is unavailable. Contact the form owner before submitting again.';
    }
    if (status === 429) {
        return 'Too many requests. Please wait before trying again.';
    }
    if (operation === 'submit') {
        if (status === 400 || status === 422) {
            return 'We could not confirm your submission. Review your answers and check with the form owner before trying again.';
        }
        if (status === 413) {
            return 'Your response is too large. Shorten your answers and try again.';
        }
        // Do not promise that the submission was not recorded or auto-retry.
        return 'We could not confirm your submission. Check with the form owner before trying again.';
    }
    return 'Unable to load this form right now. Please try again later.';
}

async function parseJson<T>(response: Response): Promise<T> {
    if (!response.ok) {
        throw new PublicFormRequestError(response.status);
    }
    return response.json() as Promise<T>;
}

export async function fetchPublicForm(slug: string, testMode: boolean): Promise<FormPublicView> {
    const prefix = testMode ? `${API_BASE_URL}/forms/public/test` : `${API_BASE_URL}/forms/public`;
    const response = await fetch(`${prefix}/${encodeURIComponent(slug)}`, {
        method: 'GET',
        ...(testMode ? { credentials: 'include' as const, cache: 'no-store' as const } : {}),
        headers: { Accept: 'application/json' },
    });
    return parseJson(response);
}

export async function submitPublicForm(
    slug: string,
    testMode: boolean,
    body: FormSubmitRequest,
): Promise<FormSubmitResponse> {
    const prefix = testMode ? `${API_BASE_URL}/forms/public/test` : `${API_BASE_URL}/forms/public`;
    const response = await fetch(`${prefix}/${encodeURIComponent(slug)}/submit`, {
        method: 'POST',
        ...(testMode ? { credentials: 'include' as const, cache: 'no-store' as const } : {}),
        headers: {
            Accept: 'application/json',
            'Content-Type': 'application/json',
        },
        body: JSON.stringify(body),
    });
    return parseJson(response);
}
