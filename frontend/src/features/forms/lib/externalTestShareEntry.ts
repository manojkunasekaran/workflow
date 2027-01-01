// Imported before App creates its browser router. The initial fragment must
// never enter router state. Only a fresh document navigation can redeem a link.
const PATH = /^\/f\/test-share\/([a-z0-9-]{1,128})$/;
// The exact /f/test-share path can be an ordinary PROD/internal slug.
const SHARE_PATH = /^\/f\/test-share\//;
const FRAGMENT = /^#share=([A-Za-z0-9_-]{42}[AEIMQUYcgkosw048])$/;
let pending: { slug: string; bearer: string } | null = null;

export function captureExternalTestShareEntry(browser: Pick<Window, 'location' | 'history'>): void {
    pending = null;
    const match = PATH.exec(browser.location.pathname);
    if (!SHARE_PATH.test(browser.location.pathname) || (!browser.location.hash && !browser.location.search)) return;
    const fragment = FRAGMENT.exec(browser.location.hash);
    const query = browser.location.search;
    try {
        // Preserve history state; no replacement entry and no fragment in new URL.
        browser.history.replaceState(browser.history.state, '', browser.location.pathname);
    } catch {
        return; // No dispatch unless scrubbing succeeded.
    }
    if (match && fragment && !query) pending = { slug: match[1], bearer: fragment[1] };
}

export function claimExternalTestShareEntry(slug: string): string | null {
    const current = pending;
    pending = null;
    return current?.slug === slug ? current.bearer : null;
}

// A same-document fragment change is not a fresh trusted document entry.
// Scrub it, fail closed, and require opening the original link in a new tab.
function discardLaterFragment() {
    pending = null;
    if (SHARE_PATH.test(window.location.pathname) && (window.location.hash || window.location.search)) {
        try { window.history.replaceState(window.history.state, '', window.location.pathname); }
        catch { /* No redemption is attempted. */ }
    }
}

if (typeof window !== 'undefined') {
    captureExternalTestShareEntry(window);
    window.addEventListener('popstate', discardLaterFragment);
    window.addEventListener('hashchange', discardLaterFragment);
    window.addEventListener('pagehide', () => { pending = null; });
    window.addEventListener('pageshow', event => {
        if (event.persisted && PATH.test(window.location.pathname)) window.location.reload();
    });
}
