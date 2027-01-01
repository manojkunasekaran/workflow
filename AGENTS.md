# Agents / AI Assistant Instructions

This file contains **mandatory standing instructions** for any AI assistant working on this codebase.
Read this file completely before making any code changes.

---

## Developer Mindset & Architecture Rules

As an AI worker on this enterprise application, you MUST think and act as a **Senior Engineer**.

1. **Do not write code like a compiler:** Do not just blindly fix compilation errors with quick hacks. Write code for developers. Ensure your code is readable, maintainable, and easy for long-term use.
2. **Analyze Positive and Negative Implications:** Before implementing a feature or fixing a bug, thoroughly analyze all the positive and negative implications of your proposed approach. Explain your thought process to the user.
3. **Wait for a Clear Route:** Only proceed to implementation after you have explained your route and established a clear, well-reasoned architectural path.
4. **Maintain Proper Layer Following:** Respect the architectural boundaries of the application. Do not bypass layers (e.g., controllers calling databases directly, or core modules depending on API modules). Keep the dependency graph clean.
5. **Always Verify the Broader Context:** When modifying one module, verify that it does not break downstream or upstream modules. Check compilation and tests proactively before assuming a task is done.
6. This is not a prototype, Think like this is an Enterprise application.

---

## Top Priorities: Reuse, Flexibility, Configuration, Standards

These outrank personal preference and speed. When two designs are possible, pick the one that scores higher here.

1. **Reuse first (highest priority):** Before writing code, look for an existing module in this repository, then a mature, widely adopted library or standard product (Spring Security, Spring Session, Bucket4j, Resilience4j, Keycloak/Auth0/WorkOS-style identity providers, and so on). Write custom code only when no maintained option fits, and say why in the summary. Never hand-roll authentication, cryptography, session handling, rate limiting or token signing.
2. **Flexibility at the highest level:** Depend on interfaces and extension points, not concrete choices. Every capability that has more than one reasonable provider (identity provider, rate-limit store, secret store, queue) sits behind an interface, so swapping it is a configuration change and not a rewrite.
3. **Configuration over code:** Behaviour that differs between environments, tenants or customers (auth modes, rate limits, lockout thresholds, webhook verification mode, session lifetime, CORS origins) is driven by typed configuration properties with safe defaults, and can be overridden per environment. Do not hardcode policy values.
4. **Follow proven enterprise standards:** Prefer what most enterprises already do: OAuth 2.0 / OIDC, SAML for SSO, PKCE, HMAC-signed webhooks, RFC 9457 problem responses, 12-factor configuration, OpenTelemetry. Name the standard that a design follows.
5. **Keep layers separate:** Cross-cutting concerns live in their own layer, not inside business code.
   - **Edge / gateway layer:** TLS, request size limits, CORS, security headers, coarse IP-based rate limiting. Implemented with a standard gateway or reverse proxy.
   - **Auth layer:** authentication, session or token validation, lockout, MFA and SSO. Implemented with a standard identity provider and Spring Security.
   - **Policy layer:** authorization, tenant scoping, per-organization and per-user rate limits and quotas.
   - **Business layer:** workflows, connectors and execution. It receives an already-authenticated, already-authorized context and does not re-implement security.

---



## Code Style Rules

- Use **yarn** (not npm) for all package management in the frontend.



## Delegation & Supervisor Model

1. **Act as a Supervisor:** The primary agent orchestrating the conversation MUST act as a supervisor/manager. Do not implement large chunks of code yourself.
2. **Use Subagents for Implementation:** Explicitly delegate development tasks to subagents. Provide them with extremely clear, proper guidance and strict boundaries.
3. **Monitor & Audit:** The supervisor must carefully monitor the implementation's effectiveness. You are responsible for orchestrating the process smoothly, verifying that the subagents' work strictly meets enterprise and robustness requirements, and conducting (or delegating) thorough QA reviews before finalizing any feature.

---

## Security Standards (mandatory for every change)

Every change must be written as if it will face the public internet. Before finishing any task, check the change against these rules and state in the summary how each applies.

### Authentication & sessions
- Session identifiers must come from a cryptographically secure random generator with at least 128 bits of entropy (256 recommended). Do not use database ObjectIds, sequential IDs or timestamps as session tokens. Store a hash of the token as the document `_id` (a string), so lookups use the built-in `_id` index and need no extra index. Prefer a maintained session library (for example Spring Session) over custom session code.
- Session cookies must be `HttpOnly`, `Secure` (except in local development), and `SameSite` set deliberately. Issue a new session ID on every sign-in and on any privilege change.
- Sessions must be revocable. Password changes, role changes and "sign out everywhere" must revoke all existing sessions for that user.
- Demo sign-in is an intentional, supported mode. It must stay behind an explicit configuration flag, use an isolated demo organization, and be removable by configuration alone. Revisit what the demo mode may grant (especially platform-administrator access) before any deployment that holds real customer data.
- Any credential-based login must include account lockout or progressive delay after repeated failures, rate limiting per IP and per account, and generic error messages that do not reveal whether an account exists.
- OAuth flows must use `state`, bind it to the initiating browser session, and use PKCE. Tokens must be sent in headers, never in URLs or logs.
- Only verified email addresses may be used for identity or for granting platform-administrator rights.

### Authorization & tenancy
- Every lookup by ID must be scoped to the caller's organization in the same query or check. A cross-organization request returns 404, not 403, to avoid revealing that the resource exists.
- Platform-administrator access must be explicit, auditable and never granted by default, bootstrap logic included.
- Routes that accept unauthenticated input (webhooks, public forms) must verify a per-resource secret or signature with a constant-time comparison (`MessageDigest.isEqual`) and must reject replayed requests (signed timestamp plus de-duplication). Verification mode is configurable per webhook. An unverified mode must be an explicit opt-in that shows the owner a warning and records who accepted it. Every webhook entry point must go through the same verifier, with no legacy or alternate path that skips it.
- Endpoints that run workflows, change credentials or change organization settings must be covered by an authorization test.

### Secrets & data
- Secrets, keys and passwords come only from environment variables or a secret store. Never commit real values, and never ship default credentials in any file used outside local development.
- Credentials stored in the database must be encrypted with an authenticated cipher (AES-GCM or similar) with a key that can be rotated.
- Logs must never contain tokens, passwords, cookies, authorization headers or personal data. Logging levels such as TRACE must not be enabled in production configuration.
- Error responses must not include stack traces, internal class names or SQL.

### Configuration & deployment
- Production defaults must be the secure option. For example, the auth mode must not default to demo.
- Management and actuator endpoints must expose only what is needed (`health`, `info`) and must be unreachable from the public internet.
- Containers run as non-root users, keep images minimal, and are scanned for vulnerabilities in CI.
- Cookies, CORS and CSRF settings must be reviewed and documented whenever authentication changes.

### API security checklist (OWASP API Security Top 10, 2023)
Every new or changed endpoint is reviewed against all ten items, and the summary says how each is handled:
1. **Broken object level authorization:** every object lookup is scoped to the caller's organization and permissions.
2. **Broken authentication:** use the standard auth layer only; no custom credential or token handling.
3. **Broken object property level authorization:** responses and updates expose and accept only the fields the caller may see or change (use explicit DTOs, never raw entities; guard against mass assignment).
4. **Unrestricted resource consumption:** rate limits, quotas, payload size limits, pagination caps and execution timeouts, all configurable.
5. **Broken function level authorization:** role checks on every privileged operation (platform admin, organization admin, member), tested.
6. **Unrestricted access to sensitive business flows:** protect flows that can be abused at volume (sign-in, webhook triggers, workflow execution, credential creation).
7. **Server-side request forgery:** any feature that calls a user-supplied URL (HTTP tasks, MCP client, webhook subscribe, OAuth connectors) must block private, loopback and link-local addresses, restrict schemes and redirects, and apply timeouts.
8. **Security misconfiguration:** secure defaults, no debug endpoints or verbose logging in production, reviewed CORS and headers.
9. **Improper inventory management:** keep one documented list of endpoints and versions; remove legacy or duplicate routes instead of leaving them live.
10. **Unsafe consumption of APIs:** treat responses from third-party APIs and connectors as untrusted input; validate, size-limit and time-limit them.

### Layer separability
- The gateway, auth, policy and business layers each live in their own module and talk through small interfaces and contract types (for example `AuthContext` and `OrganizationContext`). Business code never reads cookies, tokens or headers directly.
- No layer reaches into another layer's internals, so the gateway or the auth layer can later be moved into its own service by replacing an implementation, with no change to business code.

### Dependencies & CI
- Dependencies are kept current and scanned (Dependabot or equivalent, plus CodeQL or equivalent static analysis). Do not add a dependency without checking its maintenance status and known advisories.
- CI must run the test suites before any image is built or pushed, and must fail on security findings above the agreed threshold.

### Working on this codebase
- Security-sensitive changes (authentication, sessions, authorization, webhooks, OAuth, encryption, configuration defaults) require a written threat note explaining the risk, the fix and the test that proves it.
- Never weaken a control to make a test or demo pass. If a demo needs an exception, add it behind an explicit, non-default configuration flag and document it.
- Report any vulnerability found during other work, even if it is outside the current task.

