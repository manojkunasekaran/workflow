# Contributing to Workflow Automation Platform (WAP)

Thank you for your interest in contributing! Bug reports, fixes, new connectors, new task types, templates, and documentation improvements are all welcome.

## Getting Started

1. **Find or open an issue:** Check [open issues](https://github.com/manojkunasekaran/workflow/issues) or [GitHub Discussions](https://github.com/manojkunasekaran/workflow/discussions). For larger changes, open an issue first so we can align on the approach.
2. **Fork & branch:** Fork the repository and create a branch from `main` (e.g., `feat/slack-triggers` or `fix/join-timeout`).
3. **Run locally:** Follow the [Quick start](README.md#-quick-start) and [Development](README.md#-development) sections in `README.md`.

## Architecture & Guidelines

- **Respect layer boundaries:** Dependencies point downward (`foundation` -> `capability` -> `engine`/`ingress`). Capability modules must never depend on `api` or `core`, controllers must not call databases directly, and `core` must not depend on `api`. ArchUnit tests enforce module boundaries.
- **Add tests:** Include happy-path, negative-path, and edge-case tests for every change.
- **Backend:** Java 21 / Spring Boot 3.3. Run `cd backend && mvn -B -ntp verify` before pushing.
- **Frontend:** React 19 / TypeScript. Use `yarn` (not `npm`). Run `yarn lint`, `yarn build`, and `yarn test:unit:run` before pushing. See [`frontend/tests/rules.md`](frontend/tests/rules.md).
- **Keep PRs focused:** One concern per pull request makes review faster.

## Adding a Connector (Data, Not Code)

1. Add a manifest at `backend/modules/common/src/main/resources/connectors/<connector_id>.json` (use `stripe.json` as a reference).
2. Optionally add trigger presets at `backend/modules/common/src/main/resources/connectors/triggers/<connector_id>.json`.
3. Verify it in the Workflow Studio or prototype it first in the in-app Connector Builder.

## Security

Please do **not** open public issues for security vulnerabilities. See [`SECURITY.md`](SECURITY.md).
