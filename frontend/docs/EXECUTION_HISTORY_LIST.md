# Execution history list: provenance, accessibility and narrow layout

The list retains the existing server-side paginated, virtualized table and native details links. The table owns its horizontal scroll rather than wrapping the virtualizer in a second scroll container. Column headings remain semantic, the scroll region is keyboard focusable and named, and the workflow name is the leading native detail link (with start time/version in its accessible name). It has a visible semantic focus ring and at least 44px height; narrow viewports can scroll to see more fields rather than crush the columns. Row pointer navigation remains available. Loading and empty states announce a status; errors stay generic and support retry.

## Pinned history is not editable draft

For a run pinned to version N, the list uses only a detail response with matching workflow definition ID, exact version and PUBLISHED snapshot type. If the version is missing, unavailable or mismatched, it retains the recorded vN badge and displays “Pinned version unavailable” and unavailable step/progress where those depend on the definition. It never requests or uses the mutable draft as fallback for a pinned row. Refresh retries missing version lookups. Unpinned/draft runs continue to fetch the draft. This is presentation integrity, not client authorization; existing server tenant scoping remains mandatory. The detail viewer's separate, explicitly warned draft fallback is outside this list change. Raw API exceptions are no longer printed by this list.

No new endpoint, permission, dependency, payload capture, credential or provider usage. Existing pagination, route and test IDs retained. Data-model migration is not needed for this change. Known follow-ups: full historical snapshot remediation, server paging/load and tenant-isolation acceptance, full keyboard/screen-reader and cross-browser audit.

## Verification

From `frontend`: `yarn test:unit:run`, `yarn build`, and `yarn playwright test --config playwright.execution-list.config.ts --reporter=line`. The isolated browser config starts a loopback-only Vite server; service workers are blocked, live backend mode rejected, mocks are synthetic, unmatched REST or external requests are denied. Tests assert valid and missing historical version, mismatch/backup denial, keyboard focus/navigation in both themes, actual 390px coarse viewport/table scrolling, and recovery from loading/error to empty. This is not live backend or WCAG certification.
