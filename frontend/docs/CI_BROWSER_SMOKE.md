# Mocked browser smoke gate

The frontend CI job runs a small Chromium Playwright suite after type-check,
build and unit tests. It is deliberately separate from the broader Playwright
suite: older navigation/smoke specs lack mocked authentication, and other
scenarios support a real backend. This gate verifies browser-facing behavior,
not backend execution, end-to-end security, or full enterprise E2E coverage.

## Selected scenarios

- `src/layouts/__tests__/responsive-shell.spec.ts`: mobile navigation, focus
  and Escape, responsive header and document containment, role-aware
  navigation, and desktop collapse preservation across viewport changes.
- `src/features/workflows/__tests__/workflow-list-badges.spec.ts`: version
  badges, list/grid, error state and narrow viewport.
- `src/features/audits/__tests__/audits-navigation.spec.ts`: audit navigation,
  filtering, diff presentation, error and empty states.

Each spec uses mocked user/session and API fixtures. The smoke config starts
its own Vite server at localhost:5173 with a relative /rest base URL. The
shared test fixture in smoke mode rejects unmatched REST requests and external
hosts, while scenario routes take precedence. Service workers are blocked.
This prevents inadvertently contacting a real backend or using external
assets during the test. Fonts may therefore use their local fallback.

## Reproduce locally

From `frontend/` (Node 24 and Yarn):

```sh
yarn install --frozen-lockfile
yarn playwright install --with-deps chromium
yarn test:e2e:smoke
```

To inspect selection without running the browser after dependencies install:
`yarn test:e2e:smoke --list`.

The smoke gate has no retries: failures fail CI. Chromium traces, screenshots
and the HTML report are collected for failing tests, and CI uploads browser
failure diagnostics for seven days. These are synthetic fixtures, not live
customer or credential data. The full Playwright suite remains separately
available as `yarn test:e2e`; plan its live-backend setup separately.
