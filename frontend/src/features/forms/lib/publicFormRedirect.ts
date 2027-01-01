/** Public form completion intentionally permits configured Web destinations.
 * Reject executable/non-Web URL schemes, credentials, control characters,
 * malformed absolute schemes, and implicit cross-origin relative references.
 */
export function resolvePublicFormRedirect(raw: string, base: string): string | null {
    if (!raw || raw !== raw.trim() || [...raw].some(c => c.charCodeAt(0) < 32 || c.charCodeAt(0) === 127 || c === '\\')) {
        return null;
    }
    try {
        const current = new URL(base);
        const destination = new URL(raw, current);
        if (!['http:', 'https:'].includes(destination.protocol) || destination.username || destination.password) {
            return null;
        }
        const explicitlyAbsolute = /^https?:\/\/[^/]/i.test(raw);
        if (/^[a-z][a-z\d+.-]*:/i.test(raw) && !explicitlyAbsolute) return null;
        if (!explicitlyAbsolute && destination.origin !== current.origin) return null;
        return destination.href;
    } catch {
        return null;
    }
}

export function navigateToPublicFormCompletion(raw: string): void {
    const target = resolvePublicFormRedirect(raw, window.location.href);
    if (target) window.location.assign(target);
}
