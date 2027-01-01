import type { FormFieldDefinition, FormFieldType, FormPageDefinition } from '@/types/form';

const MAX_RESPONSE = 1024 * 1024;
const DEADLINE_MS = 15_000;
const types = new Set<FormFieldType>(['TEXT', 'TEXTAREA', 'EMAIL', 'NUMBER', 'PHONE', 'SELECT', 'RADIO', 'CHECKBOX', 'DATE', 'DATETIME', 'CONSENT', 'SECTION_HEADER']);
const reserved = new Set(Object.getOwnPropertyNames(Object.prototype).concat(['prototype']));
const unavailable = () => new Error('External test preview unavailable.');

function record(value: unknown, keys: readonly string[]): Record<string, unknown> {
    if (!value || typeof value !== 'object' || Array.isArray(value)
        || Object.keys(value).some(key => !keys.includes(key))) throw unavailable();
    return value as Record<string, unknown>;
}
function text(value: unknown, max: number, required = false): string | undefined {
    if (value == null && !required) return undefined;
    if (typeof value !== 'string' || value.length > max || (required && !value.trim())) throw unavailable();
    return value;
}
function number(value: unknown, low: number, high: number, integer = false): number | undefined {
    if (value == null) return undefined;
    if (typeof value !== 'number' || !Number.isFinite(value) || value < low || value > high || (integer && !Number.isInteger(value))) throw unavailable();
    return value;
}
function flag(value: unknown): boolean {
    if (typeof value !== 'boolean') throw unavailable();
    return value;
}
export interface ExternalTestLanding { phase: 'LANDING'; workflowName?: string; page: FormPageDefinition }

export function projectExternalTestLanding(value: unknown): ExternalTestLanding {
    const view = record(value, ['phase', 'workflowName', 'page']);
    if (view.phase !== 'LANDING') throw unavailable();
    const page = record(view.page, ['pageId', 'title', 'descriptionHtml', 'submitButtonLabel', 'layoutMode', 'fields']);
    if (!Array.isArray(page.fields) || page.fields.length > 100 || (page.layoutMode !== 'STACK' && page.layoutMode !== 'GRID')) throw unavailable();
    const seen = new Set<string>();
    const fields: FormFieldDefinition[] = page.fields.map(raw => {
        const f = record(raw, ['key', 'type', 'label', 'description', 'required', 'placeholder', 'minLength', 'maxLength', 'min', 'max', 'options', 'pii', 'layout']);
        const key = text(f.key, 64, true);
        if (!key || !/^[A-Za-z0-9_][A-Za-z0-9_-]{0,63}$/.test(key) || reserved.has(key) || seen.has(key)) throw unavailable();
        seen.add(key);
        const type = f.type as FormFieldType;
        if (!types.has(type) || !Array.isArray(f.options) || f.options.length > 100) throw unavailable();
        const options = f.options.map(option => {
            const result = text(option, 256, true);
            if (!result) throw unavailable();
            return result;
        });
        if (new Set(options).size !== options.length || ((type === 'SELECT' || type === 'RADIO') !== (options.length > 0))) throw unavailable();
        let layout: FormFieldDefinition['layout'];
        if (f.layout != null) {
            const grid = record(f.layout, ['x', 'y', 'w', 'h']);
            const x = number(grid.x, 0, 11, true), y = number(grid.y, 0, 1000, true);
            const w = number(grid.w, 1, 12, true), h = number(grid.h, 1, 100, true);
            if (x === undefined || y === undefined || w === undefined || h === undefined || x + w > 12) throw unavailable();
            layout = { x, y, w, h };
        } else if (page.layoutMode === 'GRID') throw unavailable();
        return { key, type, label: text(f.label, 512, true), description: text(f.description, 2048), placeholder: text(f.placeholder, 512),
            required: flag(f.required), pii: flag(f.pii), minLength: number(f.minLength, 0, 4096, true),
            maxLength: number(f.maxLength, 0, 4096, true), min: number(f.min, -1e12, 1e12),
            max: number(f.max, -1e12, 1e12), options, layout };
    });
    const html = text(page.descriptionHtml, 8192);
    // No link, attribute, image, remote resource or executable markup. The shared
    // renderer additionally sanitizes the allowlisted static typography.
    if (html && /</.test(html.replace(/<\/?(?:p|h[1-6]|strong|b|em|i|u|s|del|blockquote|ul|ol|li|pre|code|br|hr) ?\/?>/g, ''))) throw unavailable();
    return { phase: 'LANDING', workflowName: text(view.workflowName, 256), page: {
        pageId: text(page.pageId, 128), title: text(page.title, 512), descriptionHtml: html,
        submitButtonLabel: text(page.submitButtonLabel, 128), layoutMode: page.layoutMode, fields,
    } };
}

async function boundedJson(response: Response): Promise<unknown> {
    const reader = response.body?.getReader();
    if (!reader) throw unavailable();
    const decoder = new TextDecoder('utf-8', { fatal: true });
    let bytes = 0;
    let result = '';
    try {
        for (;;) {
            const chunk = await reader.read();
            if (chunk.done) break;
            bytes += chunk.value.byteLength;
            if (bytes > MAX_RESPONSE) throw unavailable();
            result += decoder.decode(chunk.value, { stream: true });
        }
        result += decoder.decode();
        return JSON.parse(result) as unknown;
    } finally {
        void reader.cancel().catch(() => undefined);
        reader.releaseLock();
    }
}

export async function fetchExternalTestLanding(slug: string, bearer: string, signal: AbortSignal): Promise<ExternalTestLanding> {
    if (!/^[a-z0-9-]{1,128}$/.test(slug) || !/^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/.test(bearer)) throw unavailable();
    const controller = new AbortController();
    const abort = () => controller.abort();
    if (signal.aborted) throw unavailable();
    signal.addEventListener('abort', abort, { once: true });
    const deadline = setTimeout(abort, DEADLINE_MS);
    try {
        const response = await fetch('/rest/forms/public/test-share/landing/' + slug, {
            method: 'GET', mode: 'same-origin', credentials: 'omit', redirect: 'error',
            cache: 'no-store', referrerPolicy: 'no-referrer', signal: controller.signal,
            headers: { Accept: 'application/json', Authorization: 'TestFormShare ' + bearer },
        });
        if (!response.ok || !/^application\/json(?:\s*;|$)/i.test(response.headers.get('content-type') ?? '')) {
            void response.body?.cancel().catch(() => undefined);
            throw unavailable();
        }
        const projected = projectExternalTestLanding(await boundedJson(response));
        if (controller.signal.aborted) throw unavailable();
        return projected;
    } catch {
        // Never propagate a browser error, response body, URL, or header.
        throw unavailable();
    } finally {
        clearTimeout(deadline);
        signal.removeEventListener('abort', abort);
    }
}
