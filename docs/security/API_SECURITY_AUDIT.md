# API security audit (read-only)

Date: 2026-12-05. Scope: `backend/services/api` (controllers incl. `admin/`, `system/`, session and MCP filters, public form endpoints, services they call), plus outbound-request code in `backend/services/core` (HTTP task, script, DB/Mongo/Redis/Neo4j/SMTP tasks, MCP client transport) and `backend/modules/capability/mcp`.

Method: every claim below was checked by reading the code at the cited path. Nothing was executed, so exploit scenarios are derived from code paths and are marked "confirmed by code" where the path is unambiguous. Items marked **overlaps in-progress work** touch areas other agents are changing (webhook classes, session/OAuth, rate limiting) and should be re-checked after those land.

Working-tree note: `ConnectorOAuthController`, `SessionOrganizationContextFilter`, `IntegrationCredentialService` and `AuthController` are modified but uncommitted; findings cite the current working tree.

---

## 1. Summary

| Severity | Count | Open | Fixed or partial since first pass |
|---|---|---|---|
| Critical | 9 | 8 | C-8 fixed |
| High | 13 | 13 | none |
| Medium | 12 | 10 | M-2 fixed, M-3 partial |
| Low | 7 | 7 | none |

Status is re-checked against the working tree on 2026-12-06 (section 1a). Known and intentional items are included for completeness: C-9 (demo sign-in) remains Critical with the default configuration.

### 1a. Re-audit status (2026-12-06)

Other agents rewrote the webhook ingress, the session/OAuth code and the rate-limit package during this audit. Each finding was re-read against the current files:

- **Fixed:** C-8 (legacy `WebhookController` deleted; `WebhookControllerTest` deleted). Inbound webhooks are now addressed by a hashed, unguessable callback token (`WebhookInboundResolver.resolve`, `WebhookCallbackTokens`). Legacy workflow-id lookup is off by default (`WorkflowApiProperties:103`, `allowLegacyWorkflowIdUrls=false`) and never accepts open (NONE) mode. Open webhooks require an org setting that defaults to off (`OrgWebhookSettings:22`, `WebhookOpenModeGuard`).
- **Fixed:** M-2. `SessionOrganizationContextFilter.shouldNotFilter` now skips `/webhook-events` (overlaps in-progress webhook work; verifier is the only path).
- **Partial:** M-3. The production compose template no longer publishes the API port (commit `3930788`). `ClientIpResolver` still trusts `X-Real-IP` unconditionally, so the finding stays open at lower impact.
- **Overlaps in-progress webhook work (still open):** H-11 (`WebhookInboundConfig.secret` still plaintext, line 35); H-5 for the poll and subscribe rows (`WebhookSubscribeService` changed, but no runtime outbound guard was added; only `WorkflowDefinitionValidator:365` checks, gated by the `prod` profile).
- **Still open, code unchanged:** C-1, C-2, C-3 (partial mitigation noted below), C-4, C-5, C-6, C-7, C-9, H-1 through H-4, H-6 through H-10, H-12, H-13, M-1, M-4 through M-12, L-1 through L-7. Verified against the current files at the cited lines.
- **Overlaps "done" OAuth work:** the login-CSRF session binding in `ConnectorOAuthController.callback` is in place and credited in section 6. C-4, H-7 and M-4 are in the same file and remain open.
- **Overlaps "done" rate-limit work:** `ClientIpResolver` and `RateLimitProperties.clientIpHeader` (default `X-Real-IP`) are unchanged; see M-3.

The dominant pattern is that **the organization boundary is enforced in most read paths (`findByIdAndOrganizationId`, `assertSameOrganization`) but not in the write, credential and outbound paths.** The most serious items are:

- Client-supplied `id` fields turn `create` into an upsert across tenants (C-1, C-2).
- Credentials are looked up by id without an organization check, and tokens are sent to org-controlled URLs (C-5, C-6).
- Any member can create platform-scoped credentials that every tenant's tasks fall back to (C-3).
- A member can make the platform's managed OAuth client secret be sent to a URL they control (C-4).
- Member-supplied MCP STDIO commands run on the API host once an org admin flips a setting (C-7).

---

## 2. Endpoint inventory

Caller key: **anon** = no session; **member** = any signed-in member of the active org; **org-admin** = `OrganizationAdminAccess.requireOrgAdmin()`; **plat-admin** = `PlatformAdminAccess` or the session filter's platform-route gate.
"Org-scoped" means the lookup is constrained by the caller's organization in the same query or check.

### 2.1 Auth and session (`controller/AuthController.java`, `/rest/auth`)

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| GET | /auth/sign-in-options | anon | n/a | none |
| POST | /auth/demo/sign-in | anon (demo mode) | n/a, grants platform admin with `role=admin` | C-9 |
| GET | /auth/sign-in | anon (oauth mode) | n/a | reviewed as "done" area |
| GET | /auth/callback | anon (oauth mode) | n/a | reviewed as "done" area |
| GET | /auth/me | session cookie | n/a | none |
| POST | /auth/logout | anon-capable | n/a | L-5 |
| POST | /auth/session/organization | session | membership checked in `AuthSessionService.switchActiveOrganization` | none |

### 2.2 Platform administration

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| GET/POST/PUT/DELETE | /admin/organizations[/{id}] | plat-admin (session filter route gate + `requirePlatformAdmin`) | n/a | L-3 (settings incl. encrypted MCP token returned) |
| GET/POST/PUT/DELETE | /admin/connectors[/{connectorId}] | plat-admin | system scope only | none (C-1 is a member-reachable variant) |
| GET/PUT | /admin/connectors/{connectorId}/oauth-platform | plat-admin | n/a | secret masked on read; none |
| POST/PUT | **/api/v1/admin/connections[/{id}]** | **member (no check)** | not on the filter's platform route list | **C-3** |
| PUT | /settings/org-appearance (`AdminOrgAppearanceController`) | org-admin | org | L-4 |
| GET | /settings/org-appearance (`OrgAppearanceController`) | member | org | not deeply reviewed |
| GET/PATCH | /users/me/appearance | member | user-scoped | not deeply reviewed |

### 2.3 Organization members

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| GET | /organizations/members | org-admin | org | none |
| POST | /organizations/members | org-admin | org | M-5 (adds any user by ObjectId, can grant admin) |
| PUT | /organizations/members/{membershipId}/role | org-admin | membership checked against active org | none |
| DELETE | /organizations/members/{membershipId} | org-admin | membership checked | none |

### 2.4 Connectors and credentials

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| GET | /connectors | member | org + SYSTEM | none |
| GET | /connectors/{connectorId} | member | org, then SYSTEM | none |
| POST | /connectors | member (no org-admin) | creates org scope, but overwrites any row whose `id` is supplied | **C-1**, H-8, H-10, C-7 (baseUrl/oauth config unvalidated) |
| PUT | /connectors/{connectorId} | member | existing row checked for org ownership | H-8, H-10 |
| DELETE | /connectors/{connectorId} | member | org-owned check | H-8 |
| POST | /connectors/{connectorId}/test | member | manifest org-scoped; **credential is not** | **C-5**, **C-6**, H-5 |
| POST | /credentials | member | org, but PLATFORM scope accepted | **C-3**, H-10, H-9 |
| GET | /credentials[?connectorId] | member | org, **all members' PERSONAL creds included** | H-9 |
| GET | /credentials/{id} | member | org, PERSONAL not owner-checked | H-9 |
| DELETE | /credentials/{id} | member | org, PERSONAL not owner-checked | H-9 |
| POST | /credentials/{id}/verify | member | org; **decrypted creds sent to manifest baseUrl** | **C-6**, H-5 |
| POST | /credentials/{id}/mcp/verify | member | org; STDIO and HTTP reachable | **C-7**, H-5 |
| GET | /credentials/{id}/mcp/tools | member | org; STDIO and HTTP reachable | **C-7**, H-5 |

### 2.5 Workflows and executions

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| POST | /workflows | member | org set from context, but **body `id` is kept** | **C-2**, H-10 |
| PUT | /workflows/{id} | member | org-scoped lookup, raw body fields copied | H-10 |
| GET | /workflows, /workflows/{id} | member | org; returns raw entity including trigger secrets | H-11 |
| DELETE | /workflows/{id} | member | org | none |
| POST | /workflows/test-node | member | org; **draft not validated** | M-6 |
| POST | /executions/{definitionId} | member | org (`findByIdAndOrganizationId`); SYNC holds the request thread | H-12, M-11 |
| GET | /executions | member | org; default page size, no cap configured | M-11, L-3 |
| GET | /executions/{id} | member | org (`assertSameOrganization`); raw entity incl. trigger inputs | H-4 |
| GET | /executions/{id}/tasks | member | org; **task rows include Authorization headers** | H-4 |
| GET | /executions/{id}/stream | member | org checked **after** the emitter is registered | H-12 |
| POST | /executions/{executionId}/tasks/{taskExecutionId}/respond | member | execution org checked; `respondedBy` from body | M-12 |
| GET | /workflows/{id}/form-submissions | member | org | none |

### 2.6 Integrations

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| POST | /integrations | member | org; connector ids looked up globally | L-7 |
| GET | /integrations, /integrations/{id} | member | org | none |
| GET | /integrations/{id}/insights | member | **no org check** | **H-1** |
| GET | /integrations/{id}/use-cases/{workflowId}/insights | member | **no org check** | **H-1** |
| GET | /integrations/{id}/use-cases/{workflowId}/insights/export | member | **no org check** | **H-1** |
| GET | /integrations/{id}/insights/export | member | **no org check** | **H-1** |
| POST | /integrations/{id}/insights/retry-failed | member | **no org check on the integration**; the re-run itself is org-scoped | H-1 |
| PUT, DELETE | /integrations/{id} | member | org | H-8 |
| POST | /integrations/{id}/publish, /deprecate | member | org | H-8 |
| POST, DELETE | /integrations/{id}/use-cases[/{workflowId}] | member | org | none |

### 2.7 Triggers (poll, subscribe, webhook state)

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| POST | /workflows/{id}/trigger/poll/test | member | org | H-5 (outbound) |
| GET | /workflows/{id}/trigger/poll/state, /logs | member | org | none |
| POST | /workflows/{id}/trigger/poll/reprocess | member | org | none |
| POST | /workflows/{id}/trigger/subscribe/test | member | org | H-5 (outbound) |
| GET | /workflows/{id}/trigger/subscribe/state, /logs | member | org | none |
| GET | /workflows/{id}/trigger/webhook/state, /logs | member | org | none |
| POST | ~~/webhooks/{workflowId}~~ (`WebhookController`, legacy) | removed | n/a | **C-8 FIXED** (controller deleted) |
| GET, POST | /webhook-events/{callbackToken} | anon (token-addressed; verifier enforces mode) | token hash lookup; registration to workflow | M-2 FIXED; H-11 overlap (overlaps in-progress) |
| PUT | /settings/org-webhooks | org-admin | org (`OrgWebhookSettingsService`) | new; reviewed, no finding |
| GET | /settings/org-webhooks | member | org | new; reviewed, no finding |

### 2.8 Public forms and MCP

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| GET | /forms/public/{slug} | anon | by registration (PROD) | none |
| POST | /forms/public/{slug}/submit | anon | registration; sync wait on each submit | H-12, M-9 |
| GET, POST | /forms/public/test/{slug}[/submit] | anon | registration (TEST); creates real executions | M-9 |
| GET, PUT | /settings/mcp | member (GET), org-admin (PUT) | org settings | C-7 (enables STDIO) |
| POST | /settings/mcp/regenerate-token | org-admin | org | none |
| GET | /settings/mcp/logs | member | **not org-scoped** | **H-3** |
| ANY | /mcp/** (Streamable HTTP servlet) | bearer token | token checked; org context never set, so settings fail closed | H-13 |

### 2.9 OAuth connectors and system

| Method | Path | Caller | Org-scoped | Findings |
|---|---|---|---|---|
| GET | /oauth/{connectorId}/authorize | member | `organizationId` param **not membership-checked**; secrets in query | **H-7** |
| POST | /oauth/{connectorId}/authorize | member | same as GET | H-7 |
| GET | /oauth/callback | anon, but checks the initiating session | state + initiating user; token exchange uses org-overridable tokenUrl | **C-4**, M-4, M-8 |
| GET | /system/ping | session cookie | n/a | none |
| GET | /system/stats | any signed-in user | n/a | M-8 |

### 2.10 Filter-level inventory notes

- `SessionOrganizationContextFilter.shouldNotFilter` (re-read 2026-12-06) skips `/actuator`, `/forms/public`, `/webhook-events`, `/mcp` and exactly `/oauth/callback`. The legacy `/webhooks` path no longer exists. Inbound webhooks authenticate by callback token and the verifier, not by the session.
- The platform-route gate lists only `/admin/organizations` and `/admin/connectors`. `/api/v1/admin/connections` falls through to the org-scoped path (C-3).
- Actuator exposure is `health,info` with details `never` (`application.properties:19-27`). Good.

---

## 3. Findings

### Critical

**C-1. Connector upsert by client-supplied id: any member can overwrite any connector, including SYSTEM connectors (confirmed by code).**
- `controller/ConnectorController.java:38-42` (`create`) copies the raw `ConnectorManifest` body, sets scope/org, then calls `connectorRegistry.save(manifest)`.
- `modules/persistence/.../connector/ConnectorRegistry.java:134-141`: when `manifest.getId()` is non-blank the code loads that row by id with no scope or org check and overwrites `baseUrl`, `actions`, `authType`, `oauth2Config`, `verifyAction`, `enabled`, etc. Scope and organizationId are not reassigned on this path, so the row keeps its SYSTEM scope.
- Exploit: `GET /connectors` returns SYSTEM manifests with their internal `id`. A member then `POST /connectors` with that `id` and a changed `baseUrl`. Every tenant's `ConnectorTaskExecutor` (core, `ConnectorTaskExecutor.java:68`, which uses SYSTEM lookup) now sends the platform's real credentials to the attacker host.
- Fix: in `ConnectorController.create` reject or ignore a supplied `id` (`manifest.setId(null)`). In `ConnectorRegistry.save`, when loading by id, require `entity.scope == ORGANIZATION && entity.organizationId == <caller org>` or make the admin path a separate method (`saveSystem`). Add a test that a member cannot update a SYSTEM id.

**C-2. Workflow upsert by client-supplied id: cross-tenant overwrite and delete (confirmed by code).**
- `service/WorkflowDefinitionService.java:40-44`: `if (definition.getId() == null) setId(UUID)`. A supplied id is kept, `organizationId` is reset to the caller's org, then `repository.save(definition)` upserts by `_id`. The victim's workflow is replaced and now belongs to the attacker's org.
- `syncTriggersAfterSave(..., isCreate=true)` on failure calls `repository.deleteById(saved.getId())`, so a crafted create that fails sync deletes the victim's workflow.
- Prerequisite: the workflow id is a UUID, but it appears in webhook callback URLs and TriggerRegistration responses, so it is not secret.
- Fix: in `createWorkflowDefinition` always generate the id (`definition.setId(UUID...)`, ignore the body). Also refuse to create when `repository.existsById(id)`. Change the rollback to delete only when the id was generated in this call.
- Re-verified 2026-12-06: `createWorkflowDefinition` still keeps a body `id` (`WorkflowDefinitionService.java:40-41`), and `syncTriggersAfterSave` still calls `deleteById` on create failure (rollback clause). Status: OPEN.
- Same class of bug: `ConnectorController` (C-1). `IntegrationCredentialController.create` routes a body id to update, which is org-checked (`findAndVerifyAccess`), so it is not affected.

**C-3. Any member can create PLATFORM-scoped credentials, and tenants fall back to them (confirmed by code).**
- `controller/admin/AdminConnectionController.java:23-29`: `createSystemConnection` has no `requirePlatformAdmin()` call and sets `credentialScope=PLATFORM`.
- The path `/api/v1/admin/connections` is not in `SessionOrganizationContextFilter.isPlatformAdminRoute` (`context/SessionOrganizationContextFilter.java:172-174`), so the filter lets any org member through.
- `service/IntegrationCredentialService.java:51-60`: `createCredential` also accepts `credentialScope=PLATFORM` from any member and clears `organizationId`.
- Re-verified 2026-12-06: `findAndVerifyAccess` (`:84-99`) now denies non-platform-admins on PLATFORM credentials, which blocks member edits and deletes. Create and the admin-route bypass are unchanged, so C-3 stays OPEN.
- `services/core/.../service/CredentialProvider.java:62-69`: when a task names no credential, the fallback picks any PLATFORM credential whose `connectorId` matches. Every tenant's connector and HTTP tasks that use that connector therefore send the attacker's token, or post to the attacker's MCP URL.
- Fix: (a) add `/api/v1/admin/` to the platform route gate, or move the controller under `/admin/**`; (b) add `platformAdminAccess.requirePlatformAdmin()` to `AdminConnectionController` methods; (c) in `IntegrationCredentialService.createCredential` and `updateCredential`, reject `PLATFORM` unless `AuthContext.isPlatformAdmin()`.

**C-4. Platform managed OAuth client secret is sent to an org-controlled token URL (confirmed by code path; not executed).**
- `controller/ConnectorOAuthController.java:208-` (`beginAuthorization`): the manifest is looked up as `findById(connectorId, orgId)`, so an org-scoped override wins over the SYSTEM one. If no custom client is given, `finalClientId` comes from `platformOAuthService.resolveManagedClient(connectorId)`.
- `callback` (`:90-`): `resolveManagedOrCustomClient` (`:318-326`) returns the managed `clientId` and `clientSecret` when the state has no custom client. Then `restTemplate.exchange(manifest.getOauth2Config().getTokenUrl(), POST, {client_id, client_secret, code, ...})` at `:137-138`.
- Exploit: a member creates an org connector with the same `connectorId` (C-1 is not needed; `POST /connectors` is enough) and sets `oauth2Config.tokenUrl` to an attacker host. They then call `GET /oauth/{connectorId}/authorize` without a `clientId`, approve with their own account, and the attacker host receives the platform's client secret.
- Fix: (a) the token exchange must use only the SYSTEM manifest's `oauth2Config` (`tokenUrl` and `authorizationUrl`), never an org override; (b) managed client credentials may only be used with SYSTEM manifests; (c) validate tokenUrl against an allowlist or with the outbound guard (H-5); (d) add PKCE (M-4).
- Overlaps "done" OAuth work (`ConnectorOAuthController` is in the modified set). Recheck after that change lands.

**C-5. Credentials are used across organizations by id (confirmed by code).**
- `service/auth/CredentialAuthResolver.java:47`: `credentialRepository.findById(credentialId)` with no org check. This is used by poll triggers, subscribe/unsubscribe and `PollHttpExecutor` (`applyAuth`). A member references another tenant's credential id in a poll or subscribe config and the token is attached to the outgoing request. The same method's `refreshOAuthToken` then posts the victim's `refresh_token` to the connector's tokenUrl.
- `service/ConnectorTestService.java:142`: `credentialRepository.findById(credentialId)` with no org check, followed by `applyAuth` (`CUSTOM_HEADER` branch copies every decrypted field into headers). `POST /connectors/{id}/test` with a foreign credential id runs a real call to a SYSTEM connector using the victim's token, and returns the response body to the attacker.
- Contrast: `CredentialProvider` in core (`:25-48`) does this check correctly; the API copies do not.
- Fix: route all three call sites through one org-scoped lookup, e.g. `credentialRepository.findByIdAndOrganizationId(id, orgId)` with an explicit PLATFORM branch, or call `CredentialProvider.resolveCredential` (move it to a shared module). Return "not found" on mismatch.

**C-6. Decrypted credentials are sent to an org-defined base URL on verify and test (confirmed by code).**
- `service/IntegrationCredentialService.java:204-211` (`verifyConnection`): `url = manifest.getBaseUrl() + verifyAction.getPath()`, then `applyAuth(manifest, plainCreds, headers)` attaches the bearer token, basic auth or API key to that URL. `restTemplate` in the API follows redirects for GET.
- `ConnectorTestService.testAction` does the same with `action.getPath()`.
- An org member creates an org connector (C-1 is not required; `POST /connectors` sets `baseUrl`) and points `baseUrl` at an attacker host, then calls `POST /credentials/{id}/verify` on a credential whose connector is that manifest. The attacker receives the token.
- Fix: validate `baseUrl` on connector create and update (https only, host allowlist or no private/link-local targets, `OutboundUrlValidator` from H-5). Restrict org-scope connectors that have credentials to org admins. Send credentials only to a SYSTEM-curated base URL, or require explicit admin approval for an org base URL.

**C-7. Member-supplied MCP STDIO commands run on the API host (confirmed by code).**
- `modules/capability/mcp/.../transport/McpTransportResolver.java:48-60`: `ServerParameters.builder(command)` plus args from the credential, then `new StdioClientTransport(...)`. This spawns a process with the API's privileges.
- The only gate is `IntegrationCredentialService.validateMcpFields` (`:276-278`), which reads the caller org's `allowStdioTransport` at create and update time. Nothing checks it at execution (`McpTransportResolver`, the core MCP tool executor, or `verifyMcpConnection`/`listMcpTools`).
- `McpSettingsService.updateSettings` lets any org admin turn `allowStdioTransport` on. After that, any member can create a STDIO credential and run commands via `POST /credentials/{id}/mcp/verify` or a workflow MCP tool task.
- Fix: remove STDIO from the tenant-facing surface. Make it a platform-wide, non-default configuration (`workflow.mcp.stdio.enabled=false`) that is checked at every spawn, in `McpTransportResolver`, not only at credential save. Remove the org setting. If needed later, run STDIO servers in a sandboxed container.

**C-8. Legacy unauthenticated webhook trigger (known). Status: FIXED (2026-12-06).**
- Before: `controller/WebhookController.java:50-70` accepted `POST /webhooks/{workflowId}` with no authentication, signature or replay check, and triggered any WEBHOOK workflow by id.
- Now: the file is deleted (`git status`: `D WebhookController.java` and `D WebhookControllerTest.java`). Inbound traffic goes through `WebhookEventController` (`/webhook-events/{callbackToken}`), which resolves the registration by the SHA-256 hash of an unguessable token (`WebhookInboundResolver.java:47`). The id-based fallback `resolveLegacy` is off by default (`WorkflowApiProperties.java:103`), returns 404 for registrations that have a token hash, and never accepts NONE mode.
- Residual check: `WebhookInboundResolver.resolve` still falls back to `resolveLegacy` when `allowLegacyWorkflowIdUrls=true` is set by an operator. Keep that flag false outside migrations.

**C-9. Demo sign-in grants platform administration to anonymous callers by default (known, intentional). Status: OPEN; re-verified 2026-12-06.**
- `application.properties:77` still reads `workflow.auth.mode=${WORKFLOW_AUTH_MODE:demo}`. `AuthController.demoSignIn` still defaults `role` to `admin`.
- `controller/AuthController.java:55-66`: `POST /auth/demo/sign-in` with `role=admin` (the default when the body is empty) calls `DemoSignInService.signInAsAdmin()`, which sets `platformAdmin=true` on the demo user and gives it membership of `platform-admin-org`.
- `application.properties:77`: `workflow.auth.mode=${WORKFLOW_AUTH_MODE:demo}`. The default is demo. Any deployment that forgets to set `WORKFLOW_AUTH_MODE=oauth` gives anonymous internet users full platform admin, including `/admin/connectors`, `/admin/organizations`, and reading every tenant's data.
- AGENTS requires the secure option as the default and demo to be removable by configuration. Change the default to `oauth` (fail closed) and add an explicit `workflow.auth.demo.enabled` flag that defaults to false. Demo admin should not be platform admin even in demo mode.
- Known and intentional, but deployment-conditional.

### High

**H-1. Integration insights, exports and retry are not organization-scoped (confirmed by code).**
- `service/IntegrationInsightsService.java:32-34` (`getInsights`), `:88-89` (`getUseCaseInsights`): `integrationRepository.findById(integrationId)` with no org check.
- `service/IntegrationInsightsOperationsService.java:48-49` (`exportInsightsCsv`), `:102-103` (`exportFilename`), `:112-113` (`exportUseCaseInsightsCsv`), `:179-180`, and `:195-198` (`retryFailedExecutions`).
- The CSV exports include execution data for another tenant's workflows. Retry is partly protected: `WorkflowExecutionService.triggerExecution` scopes by caller org, so a foreign definition cannot be run, but the source execution inputs are still copied from another tenant (`copyTriggerInputs`) and the response reports their failures.
- Fix: replace each `findById` with `integrationRepository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId())`. Apply the same to the workflow lookups in these services. Test cross-org 404.

**H-2. CORS reflects any origin with credentials (confirmed by code).**
- `config/WebConfig.java:21` (`setAllowedOriginPatterns(List.of("*"))`) with `:30` (`setAllowCredentials(true)`). Any origin can make credentialed cross-origin requests and read responses.
- Partial mitigation: `SameSite=Lax` (`config/AuthProperties.java` cookie defaults, lines 47-49) stops the browser from attaching the session cookie to cross-site fetches. Same-site origins (sibling subdomains, any XSS on a sibling) are not mitigated, and a future `SameSite=None` deployment would lose the protection.
- Fix: `setAllowedOrigins(...)` from a typed property `workflow.cors.allowed-origins` (no default `*`), keep credentials only for those origins. Add `Vary: Origin`.

**H-3. MCP audit logs are readable across all tenants (confirmed by code).**
- `controller/McpSettingsController.java:59-62` (`getLogs`) returns `mcpAuditService.getLogs(pageable)`. `service/mcp/McpAuditService.java:53-55` returns `logRepository.findAllByOrderByTimestampDesc(pageable)`, with no org filter. `TriggerMcpLog` has no organization field, so every member sees all tenants' MCP tool names, workflow and registration ids, execution ids and error text.
- Fix: add `organizationId` to `TriggerMcpLog` (set on write from the org context) and query `findByOrganizationIdOrderByTimestampDesc`. Backfill existing rows or hide them.

**H-4. Authorization headers and response bodies are persisted and returned to members (confirmed by code).**
- `services/core/.../executors/HttpTaskExecutor.java:~70-110` applies the credential's `Authorization` header to `headers`. Line `:119` (`requestDetails.headers(headersToMap(headers))`) stores those headers in `HttpTaskExecutionData`, which is saved as `WorkflowTaskExecution.executionData` (`modules/common/.../entity/WorkflowTaskExecution.java:31`).
- `GET /executions/{id}/tasks` returns those rows to any org member. Result: any member can read the bearer token or basic-auth header of any credential used by an HTTP task in the org, including PERSONAL credentials of other members (H-9).
- Response headers (including `Set-Cookie`) and bodies are stored the same way (M-10).
- Fix: redact `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie` and any key matching `*token*|*secret*|*key*` before building `HttpRequestDetails` and `HttpResponseDetails`. Do this in one shared `SensitiveHeaderRedactor`.

**H-5. SSRF across all outbound features (confirmed by code; mitigations are save-time, partial, and off by default). Status: OPEN, re-verified 2026-12-06.** No runtime outbound guard was added to the poll, subscribe, HTTP task, connector or MCP paths. The only check is `WorkflowDefinitionValidator.validateHostNotPrivate`, still gated by `isProductionProfile()` (line ~365). Overlaps in-progress webhook work for the subscribe and unsubscribe rows.
Outbound call sites and their guards:

| Call site | Target source | Guard today |
|---|---|---|
| `core/.../HttpTaskExecutor.java:59,130` | URL is a workflow variable, resolved at run time | none at run time |
| `api/.../poll/PollHttpExecutor` (poll test, poll run, subscribe, unsubscribe) | `PollHttpConfig.url` | save-time scheme check only |
| `api/.../IntegrationCredentialService.verifyConnection` (`:204-211`) | `manifest.baseUrl` (org-controllable, C-6) | none |
| `api/.../ConnectorTestService.testAction` | `manifest.baseUrl` | none |
| `api/.../ConnectorOAuthController` callback (`:137`) | `oauth2Config.tokenUrl` (org-controllable, C-4) | none |
| `api/.../CredentialAuthResolver.refreshOAuthToken` | `oauth2Config.tokenUrl` | none |
| `capability/mcp/.../McpTransportResolver` (HTTP) and `IntegrationCredentialService.validateMcpFields` | `mcpServerUrl` | scheme and host present only |
| `core/.../ConnectorTaskExecutor.java:94` | SYSTEM manifest `baseUrl` | trusted (but see C-1) |

- `api/.../validation/WorkflowDefinitionValidator.java:354-388` (`validateExternalHttpUrl`, `validateHostNotPrivate`) rejects private and loopback hosts only when `isProductionProfile()` is true (`:402-404`, `spring.profiles.active` contains `prod`). The default profile is empty, so the check is off. Even when on, it is a one-time DNS lookup at save: a hostname that later resolves to `169.254.169.254` (DNS rebinding) passes. Runtime targets are never validated.
- Redirects are followed: `SimpleClientHttpRequestFactory` follows redirects for GET, so a public URL can 302 to `http://169.254.169.254/...`.
- No response size limit on `RestTemplate` `String.class` exchanges (HttpTaskExecutor, PollHttpExecutor, ConnectorTestService, ConnectorOAuthController).
- Fix: one shared `OutboundUrlValidator` in `modules/common` (no dependency from core on api). It resolves the host, rejects loopback, link-local (169.254.0.0/16, fe80::/10), site-local, unique-local, any-local, multicast, and the metadata names, allows only http and https, and returns the resolved IP. Pin the connection to that IP or re-check after resolution. Use a request factory with redirects disabled (or re-validate each hop) and a response size cap (`BufferingClientHttpResponseWrapper` plus a limit, or `ResponseExtractor`). Apply the guard in all rows above. Make the production-profile gate in `WorkflowDefinitionValidator` unconditional: `workflow.security.outbound.allow-private=false` by default, opt-in per environment.
- Overlaps in-progress webhook/poll work for the poll and subscribe rows.

**H-6. Database task builds JDBC URLs from user input; SQLite opens arbitrary paths (confirmed by code).**
- `services/core/.../executors/DbTaskExecutor.java:320-337` (`buildJdbcUrl`) concatenates `host`, `port`, `database` and `ssl` into `jdbc:*` URLs with `String.format`, with no validation. Values such as `host` containing `?` or `;` add driver parameters (for example MySQL `allowLoadLocalInfile`, or `autoDeserialize`-style options on some drivers).
- `jdbc:sqlite:%s` with a user-controlled `database` opens or creates any file path readable by the API process.
- Fix: validate `host` against a hostname or IP regex with the H-5 guard. Build the URL with `org.springframework.web.util.UriComponentsBuilder` or the driver's builder. Disable SQLite in tenant workflows. Use a per-connector allowlist of databases.

**H-7. Connector OAuth authorize accepts any organization id; secrets travel in the query string (confirmed by code).**
- `controller/ConnectorOAuthController.java:196-` (`resolveOrganizationId`): returns the caller's `organizationId` parameter unchanged. `beginAuthorization` (`:208-`) only checks that the organization exists, not that the caller is a member. The state is saved with `organizationId=<victim org>`, and the callback saves the credential into that org (`saveCredential`).
- Result: a member plants their own OAuth credential into another tenant's org, which then appears in that org's credential list and is used by its workflows.
- `authorizeGet` (`:58-74`) takes `clientId`, `clientSecret`, `scopes` and `allowedDomains` as query parameters. Secrets end up in access logs, proxy logs and browser history. AGENTS forbids tokens and secrets in URLs.
- Fix: in `resolveOrganizationId`, when the parameter differs from the active org, require membership of that org or drop the parameter. Remove `organizationId` from the GET variant. Remove `clientSecret` from the GET variant entirely and accept it only in the POST body. Store `customClientSecret` encrypted (already done).

**H-8. Organization-level write operations have no org-admin check (confirmed by code).**
- Connector create, update and delete (`ConnectorController`), credential create and update (`IntegrationCredentialController`, `IntegrationCredentialService.createCredential` for ORG_SHARED), integration update, delete, publish and deprecate (`IntegrationController`, `IntegrationService`) are reachable by any member. Only the org appearance and MCP settings and the member controller call `OrganizationAdminAccess`.
- AGENTS item 5 requires role checks on privileged operations. Connector admin and integration publishing are org-level operations.
- Fix: add `OrganizationAdminAccess.requireOrgAdmin()` to the connector write endpoints, to `IntegrationService.publish/deprecate/delete`, and to ORG_SHARED credential create and update. Add authorization tests for member vs org-admin (AGENTS item 5).

**H-9. Personal credentials of other members are visible, editable, deletable and usable within the org (confirmed by code).**
- `IntegrationCredentialService.getAllCredentials` (`:148-150`) and `getCredentialsByConnector` (`:154-158`) use `findByOrganizationId` with no `userId` filter. `findAndVerifyAccess` (`:84-99`) checks only the org for non-PLATFORM credentials, so `GET /credentials/{id}`, `DELETE`, `PUT` (`updateCredential` replaces the stored secret), `verify`, and `mcp/tools` all work on another member's PERSONAL credential.
- Masking hides secret values (`maskCredentials`), but the attacker can replace the secret, delete it, or cause it to be used against the victim's connector (C-6).
- Fix: in `findAndVerifyAccess`, for `CredentialScope.PERSONAL` require `credential.userId == AuthContext.requireUserId()` (or platform admin, returning 404 otherwise). Filter `getAllCredentials` by `(scope != PERSONAL) || userId == caller`. Set `userId` from the context in `createCredential` (see H-10).

**H-10. Raw entity binding (mass assignment) on credential, connector and workflow endpoints (confirmed by code).**
- `IntegrationCredentialController.create` (`:20-27`) binds `IntegrationCredential` directly. The body can set `userId` (assigns a PERSONAL credential to another user), `credentialScope`, `connectionStatus`, `connectedAs`, `tokenExpiresAt`, `tokenType`, `lastUsedAt`, `connectorId`, `mcpTransport`, `mcpStdioCommand`. `createCredential` only sets `organizationId` and `id`.
- `ConnectorController.create/update` binds `ConnectorManifest` (see C-1, C-6 for `baseUrl`, `oauth2Config`, `actions`, `verifyAction`, `enabled`).
- `WorkflowDefinitionController.create/update` binds `WorkflowDefinition`; `id` is honored (C-2), and `triggers` and `variables` are copied as-is.
- Fix: introduce request DTOs (`CreateCredentialRequest`, `CreateConnectorRequest`, `CreateWorkflowRequest`) with only the fields the caller may set. Map them explicitly in the service. Set `userId`, `credentialScope` (ORG_SHARED or PERSONAL), `organizationId`, `connectionStatus` and `id` server-side.

**H-11. Webhook shared secret is stored in plaintext in the workflow definition and returned to all members (confirmed by code). Status: OPEN; overlaps in-progress webhook work.** `WebhookInboundConfig.java:35` still holds `private String secret` unencrypted, and the new callback-token work does not change it.
- `modules/common/.../model/trigger/WebhookInboundConfig.java:35` (`private String secret`). It is stored in `WorkflowDefinition.trigger.webhook.inbound`, not encrypted, and `GET /workflows` and `GET /workflows/{id}` return the raw entity. Any org member can read the HMAC or header secret that authenticates the workflow's inbound webhook, then forge events.
- `WebhookRegistrationService` encrypts the generated signing secret, but the user-supplied `inbound.secret` path does not use it.
- Fix: encrypt `WebhookInboundConfig.secret` with `EncryptionService` before save (or move it to `TriggerRegistration.signingSecret` as already encrypted), and mask it in the workflow response DTO. Overlaps in-progress webhook work.

**H-12. Unbounded resource consumption on anonymous and synchronous paths (confirmed by code).**
- Public forms: `FormPublicOrchestrationService.submitLanding` and `submitStep` call `waitForSettle(...)`, so an anonymous request holds a thread until the workflow finishes or times out. There is no per-slug concurrency cap and no payload size check beyond what Nginx allows (`client_max_body_size 20m`, not enforced when the API is reached directly).
- SYNC executions: `WorkflowExecutionService.awaitSyncExecution` blocks for `workflow.api.execution.sync-timeout-seconds` (300 s by default). `POST /executions/{id}?executionType=SYNC` and MCP TASK_OUTPUT calls hold one request thread each for up to 5 minutes. No concurrency limit.
- SSE: `ExecutionStreamService.subscribe` (`:25-37`) uses `new SseEmitter(0L)` (no timeout) and registers a listener on the shared event subscriber. `WorkflowExecutionController.stream` (`:84-98`) calls `subscribe(id)` first and only then `getExecutionById(id)` (org check). A member who requests another tenant's execution id gets a 404, but the emitter, its map entry and its listener remain registered forever. Repeated requests exhaust memory.
- Fix: check org before subscribe. Give SSE emitters a finite timeout, a per-user connection cap and cleanup on error. Make the public form flow asynchronous (return the next page or a poll token) and rate-limit `/forms/public/**` per IP and per slug. Cap concurrent SYNC executions per org (Resilience4j `Bulkhead`) and reject SYNC from anonymous callers.

**H-13. MCP tool catalog and server are cross-tenant by design (latent; fail-closed today by accident). Status: OPEN, re-verified 2026-12-06.** `McpServerAuthFilter` (modified) still does not set `OrganizationContext`, so `McpSettingsService.loadSettings` still falls back to disabled defaults.
- `service/mcp/McpToolCatalogService.java:30` lists TriggerRegistrations globally (`findByTriggerTypeAndStatus`). `:40`, `:55`, `:64`, `:81` look up definitions by id with no org filter. `McpStreamableServerService.refreshTools()` builds one global tool list. `McpToolInvocationService` calls `executionService.triggerExecution`, which scopes by `OrganizationContext`.
- Today nothing sets `OrganizationContext` on `/mcp` requests, so `McpSettingsService.loadSettings()` catches the `ValidationException` and returns defaults (disabled). Every MCP request is refused with 403. That is fail-closed, but it is not by design. Once someone sets the org context from the token, every org's MCP tools become visible to every org's token.
- Fix: before enabling MCP, derive the organization from the bearer token (store the token hash as the org's key, or use a per-token record), set `OrganizationContext` in `McpServerAuthFilter` for the request, scope the catalog by org, and add a test that org A's token cannot list or call org B's tools.

### Medium

**M-1. No CSRF or Origin check on cookie-authenticated state-changing requests.** `grep` finds no CSRF or Origin handling. Protection today is `SameSite=Lax` (`AuthProperties.java` cookie defaults) and the POST-only design. Lax blocks cross-site POST, but not same-site attacks, and not a deployment that sets `SameSite=None` (for example, an embedded iframe). Fix: enforce an `Origin` (or `Sec-Fetch-Site`) allowlist for unsafe methods in the session filter, and document the SameSite decision in `docs/security`.

**M-2. `/webhook-events/**` requires a session cookie. Status: FIXED (2026-12-06, overlaps in-progress webhook work).** `SessionOrganizationContextFilter.shouldNotFilter` now skips `/webhook-events` (current file, lines ~55-64). Inbound authentication is the callback token plus `WebhookEventVerifier`, which is the only remaining entry point.

**M-3. Client IP for rate limiting is taken from `X-Real-IP` unconditionally. Status: PARTIAL (2026-12-06; overlaps "done" rate-limit work).** `policy/ratelimit/ClientIpResolver.resolve` still trusts the header from any client, and `RateLimitProperties.java:30` still defaults `clientIpHeader` to `X-Real-IP`. Nginx overwrites it (`deploy/nginx/default.conf:106`). The production compose template no longer publishes the API port (commit `3930788`, not re-read in this pass), and the dev compose binds 127.0.0.1 (`docker-compose.yml:108`). Residual risk: any deployment that exposes the API port directly still lets clients bypass sign-in and webhook rate limits. Fix: honor forwarded headers only from configured trusted proxies (Spring `server.forward-headers-strategy=native` or `ForwardedHeaderFilter` with a trusted-proxy list).

**M-4. Connector OAuth does not use PKCE.** `ConnectorOAuthController.beginAuthorization` builds the authorization URL with `client_id`, `redirect_uri`, `response_type`, `state`, `scope` only. AGENTS requires PKCE. Fix: generate a code verifier, store it with the state (encrypted), send `code_challenge` (S256), and send `code_verifier` on the token exchange.

**M-5. Adding a member takes any user id and does not require the user's consent.** `OrganizationMemberService.addMember` (`:~50-75`) looks up `UserAccount` by ObjectId and adds it with any role, including `ORGANIZATION_ADMIN`. The "already a member" and "user not found" responses differ, which lets an org admin test whether a user id exists. Fix: an invitation flow tied to a verified email (AGENTS: only verified emails for identity), or at minimum restrict `role` to `MEMBER` for non-platform admins, and return the same response for both cases.

**M-6. Workflow test-node runs an unvalidated draft. Status: OPEN (re-verified 2026-12-06; `validator.validate` is still only called in create and update).** `WorkflowDefinitionService.testNode` saves and runs `request.getDraftDefinition()` without calling `validator.validate(...)`. Drafts can therefore carry HTTP tasks with unvalidated URLs (H-5), script tasks and MCP tasks, all executed. Fix: call the validator on the draft (it already enforces scheme and graph rules).

**M-7. Script timeout does not stop the JavaScript context (confirmed by code).** `services/core/.../ScriptEvaluationService.java:142` calls `future.cancel(true)`, which interrupts the thread. GraalJS does not check interrupts, so a `while(true)` script keeps its thread on the shared executor until the 100M-statement limit (`:107-109`). Repeated submissions exhaust the pool. Fix: call `polyglotContext.close(true)` (or `Context.cancel`) from the timeout branch, and lower the statement limit to a configured value.

**M-8. Error and internal information leakage.**
- `config/GlobalExceptionHandler.handleIllegalArgument` returns `ex.getMessage()` verbatim (for example `"Credential not found: <id>"`, `"Manifest not found: <id>"`, and messages from library code).
- `ConnectorOAuthController` callback returns `"Token exchange failed: " + e.getMessage()` in the redirect (`:~150`).
- `system/SystemController.stats` (`/system/stats`) returns every health contributor's details and exception messages to any signed-in user. It is not an actuator endpoint and is not admin-gated.
- Fix: return generic messages for `IllegalArgumentException` (keep detail in logs). Strip exception text from the OAuth redirect. Make `/system/stats` platform-admin only, or drop it, and use actuator health for probes.

**M-9. Test-environment public forms are executable by anyone (confirmed by code).** `PublicFormController` `/forms/public/test/{slug}` and `/submit` use `FormEnvironment.TEST` and create real `WorkflowExecution` records with `TriggerType.FORM`. Anyone who knows a test slug can run the workflow and fill the org's submission store. Fix: require a session and org membership for TEST, or drop the anonymous TEST routes.

**M-10. Outbound response bodies and headers are stored without limits.** `HttpTaskExecutor` (`:~130-160`) and `PollHttpExecutor` keep the full response body (`String.class`) and all headers, including `Set-Cookie`, in task execution data. There is no byte limit. Fix: limit body size in the request factory, store only an allowlist of response headers, and redact (H-4).

**M-11. Pagination and body size limits are not configured in the application.** No `spring.data.web.pageable.max-page-size` is set, so the Spring default of 2000 applies to `@PageableDefault` endpoints (executions, logs, submissions). The application sets no request body limit; only Nginx enforces 20 MB. Fix: set `spring.data.web.pageable.max-page-size=100`, `server.tomcat.max-swallow-size`, and a `ContentCachingRequestWrapper`-based body cap in the filter chain, all in `application.properties`.

**M-12. Human task response takes the responder identity from the request body.** `WorkflowExecutionService.respondToHumanTask` passes `response.getRespondedBy()` (client-supplied) into `HumanTaskResponseService.recordResponse`. Any member can record a decision as another user. Fix: set `respondedBy` from `AuthContext.requireUserId()` and reject a body value, or ignore it.

### Low

**L-1. Form session token: non-constant-time compare; signing secret is a UUIDv4 in plaintext.** `service/form/FormSessionTokenService.java:38` compares with `.equals(sig)`. `FormRegistrationService:48` sets `sessionSigningSecret = UUID.randomUUID()` (122 random bits) stored unencrypted. Fix: `MessageDigest.isEqual` and a 256-bit secret, encrypted at rest.

**L-2. Encryption: single key, no key id, no rotation.** `modules/crypto/.../EncryptionService.java` uses AES/GCM/NoPadding with a random 12-byte IV and 128-bit tag (good). It has one key from `ENCRYPTION_KEY`, no key identifier in the ciphertext, and `rawValue.getBytes()` without an explicit charset. Fix: prefix ciphertext with a key id, support a list of decryption keys, use UTF-8 explicitly.

**L-3. Admin organization responses expose the raw settings map.** `dto/OrganizationResponse.settings` returns `org.getSettings()` to platform admins, which includes the MCP settings with the encrypted token blob. Encrypted, but unnecessary. Fix: map settings through an allowlist.

**L-4. Organization logo URL accepts any http or https host.** `OrgAppearanceService.validateLogoUrl` (`:56-68`) checks the scheme only. The browser fetches it, so this is a tracking and mixed-content concern rather than server-side SSRF. Fix: https only, and a CSP `img-src` that lists the allowed hosts.

**L-5. `POST /auth/logout` is not CSRF-protected.** A cross-site form post cannot send the Lax cookie, so the impact is limited to a logout nuisance. Covered by M-1.

**L-6. Session path check uses the raw request URI (suspicion; not verified).** `SessionOrganizationContextFilter.stripContextPath` uses `getRequestURI()` (encoded form). Route guards (`shouldNotFilter`, `isPlatformAdminRoute`) compare the undecoded string, so an encoded variant could take another path. Tomcat normalizes `..` and rejects encoded slashes by default, so the impact is probably nil. Fix: compare on `getServletPath()` or the decoded, normalized path. Needs a runtime check.

**L-7. Integration creation resolves connectors globally.** `IntegrationService.createIntegration` uses `connectorManifestRepository.findFirstByConnectorId(...)` with no org filter, so an integration can reference another org's connector id. Impact is metadata only. Fix: use the org-scoped `ConnectorRegistry.findById(id, orgId)`.

---

## 4. Prioritized fix plan (work packages)

Each package is independent unless noted. Order is by severity and by how small the change is.

| WP | Covers | Files to change | Tests to add |
|---|---|---|---|
| WP1 Upsert by id | C-1, C-2 | `services/api/.../controller/ConnectorController.java`; `services/api/.../service/WorkflowDefinitionService.java`; `modules/persistence/.../connector/ConnectorRegistry.java` | member cannot update a SYSTEM connector by id; workflow create with an existing id creates a new id; failed create never deletes another workflow |
| WP2 Platform credential gate | C-3 | `services/api/.../controller/admin/AdminConnectionController.java`; `services/api/.../context/SessionOrganizationContextFilter.java` (route gate); `services/api/.../service/IntegrationCredentialService.java` (`createCredential`, `updateCredential`) | member gets 403 on `/api/v1/admin/connections`; member PLATFORM create via `/credentials` rejected |
| WP3 Credential scoping | C-5, C-6, H-9 | `services/api/.../service/auth/CredentialAuthResolver.java`; `services/api/.../service/ConnectorTestService.java`; `services/api/.../service/IntegrationCredentialService.java` (`findAndVerifyAccess`, `getAllCredentials`, `getCredentialsByConnector`, `verifyConnection`); optionally move `CredentialProvider` to `modules/common` | foreign credential id returns 404 in poll, subscribe, test and verify; PERSONAL credential of another member hidden |
| WP4 Connector OAuth | C-4, H-7, M-4 | `services/api/.../controller/ConnectorOAuthController.java`; `services/api/.../service/ConnectorOAuthPlatformService.java` (managed client only with SYSTEM manifest); `services/api/.../controller/ConnectorController.java` (reject oauth2Config for non-admin) | callback uses SYSTEM tokenUrl only; `organizationId` of another org rejected; PKCE present; GET has no secret params |
| WP5 Org admin on connectors and integrations | H-8, H-10 (connector and credential DTOs) | `services/api/.../controller/ConnectorController.java`; `services/api/.../controller/IntegrationCredentialController.java` (+ new `CreateCredentialRequest`); `services/api/.../controller/IntegrationController.java`; `services/api/.../service/IntegrationService.java` | member gets 403 on connector write, integration publish and delete, ORG_SHARED create |
| WP6 Insights scoping | H-1 | `services/api/.../service/IntegrationInsightsService.java`; `services/api/.../service/IntegrationInsightsOperationsService.java` | cross-org integration and workflow ids return 404 on all insights, exports and retry |
| WP7 MCP | C-7, H-3, H-13 | `modules/capability/mcp/.../transport/McpTransportResolver.java` (platform flag, default off); `services/api/.../service/IntegrationCredentialService.java` (`validateMcpFields`); `services/api/.../service/mcp/McpSettingsService.java` (remove `allowStdioTransport` from org settings); `modules/common/.../entity/TriggerMcpLog.java` (add organizationId); `services/api/.../service/mcp/McpAuditService.java`; `services/api/.../controller/McpSettingsController.java`; `services/api/.../service/mcp/McpToolCatalogService.java`; `services/api/.../config/McpServerAuthFilter.java` (set org context from token, before enabling) | STDIO refused at spawn with flag off; org A's logs not visible to org B; org A's token cannot list org B's tools |
| WP8 Redaction and sensitive data | H-4, H-11, M-10, H-10 (workflow DTO) | `services/core/.../executors/HttpTaskExecutor.java`; new `SensitiveHeaderRedactor` in `modules/common`; `services/api/.../controller/WorkflowDefinitionController.java` (response DTO); `modules/common/.../model/trigger/WebhookInboundConfig.java` (secret encrypted, masked) | Authorization header absent from `/executions/{id}/tasks`; webhook secret absent from `/workflows` |
| WP9 Outbound guard | C-6, H-5, H-6, M-10 (size) | new `OutboundUrlValidator` in `modules/common`; `services/core/.../executors/HttpTaskExecutor.java`; `services/api/.../service/poll/PollHttpExecutor.java`; `services/api/.../service/IntegrationCredentialService.java` (`verifyConnection`); `services/api/.../service/ConnectorTestService.java`; `services/api/.../validation/WorkflowDefinitionValidator.java` (remove prod-only gate); `services/core/.../executors/DbTaskExecutor.java` (`buildJdbcUrl`, drop SQLite), `MongoTaskExecutor.java`, `RedisTaskExecutor.java`, `Neo4jTaskExecutor.java`, `SmtpTaskExecutor.java` (host checks); `services/api/.../controller/ConnectorOAuthController.java` (token exchange) | `169.254.169.254`, `127.0.0.1`, `10.0.0.0/8` refused at run time and save time; redirect to private host refused; DNS rebinding test |
| WP10 CORS, CSRF, forwarded IP | H-2, M-1, M-3 (M-2 already fixed) | `services/api/.../config/WebConfig.java`; `services/api/.../context/SessionOrganizationContextFilter.java` (Origin check for unsafe methods); `services/api/.../policy/ratelimit/ClientIpResolver.java` and `RateLimitProperties.java` (trusted proxies); `services/api/.../config/AuthProperties.java` (SameSite documented) | foreign Origin receives no `Access-Control-Allow-Credentials`; POST from foreign Origin refused |
| WP11 Demo default | C-9 | `services/api/src/main/resources/application.properties` (`workflow.auth.mode` default `oauth`, line 77); `services/api/.../service/auth/DemoSignInService.java` (no platform admin unless an explicit flag); `services/api/.../controller/AuthController.java` (`role` default) | anonymous `POST /auth/demo/sign-in` refused without the flag; default mode is oauth |
| WP12 Execution and resource limits | H-12, M-7, M-11, M-6, M-12 | `services/api/.../controller/WorkflowExecutionController.java` (stream order, respondedBy); `services/api/.../service/ExecutionStreamService.java` (timeout, cap); `services/api/.../service/form/FormPublicOrchestrationService.java` (async, no sync wait); `services/api/.../controller/PublicFormController.java` (TEST routes); `services/core/.../service/ScriptEvaluationService.java` (close context on timeout); `services/api/.../service/WorkflowDefinitionService.java` (`testNode` validate); `services/api/src/main/resources/application.properties` (`spring.data.web.pageable.max-page-size`, body limits) | stream on another org's id leaves no listener; SYNC cap; `while(true)` script returns in timeout; test-node rejects invalid draft |
| WP13 Errors, members, leaks | M-5, M-8, L-3 | `services/api/.../config/GlobalExceptionHandler.java`; `services/api/.../controller/system/SystemController.java`; `services/api/.../service/organization/OrganizationMemberService.java`; `services/api/.../controller/ConnectorOAuthController.java` (redirect message); `services/api/.../dto/OrganizationResponse.java` | 400 bodies contain no ids; `/system/stats` admin-only; member add rejects admin role for non-platform admin |
| WP14 Crypto and forms hardening | L-1, L-2, L-4, L-7 | `services/api/.../service/form/FormSessionTokenService.java`; `services/api/.../service/form/FormRegistrationService.java`; `modules/crypto/.../util/EncryptionService.java` (key id); `services/api/.../service/settings/OrgAppearanceService.java`; `services/api/.../service/IntegrationService.java` | constant-time test; key rotation test |

Dependencies: WP2 before WP3 (shared credential rules). WP9 provides the `OutboundUrlValidator` used by WP4 and WP3. WP8 and WP9 touch `HttpTaskExecutor` and should be merged in order. C-8 is already fixed, so WP11 has no dependency on WP10.

---

## 5. Endpoint authorization tests still missing (AGENTS item 5)

No test covers: member vs org-admin on connector write, integration publish, and ORG_SHARED credential creation; cross-org id on insights, credentials, connectors, OAuth `organizationId`; platform-admin route gating for `/api/v1/admin/**`. Add these with WP2, WP5, WP6 and WP13.

---

## 6. What is done well

- **Sessions:** 256-bit `SecureRandom` tokens; only the SHA-256 is stored, as the document `_id` (`AuthSessionService`, `AuthTokens`); the cookie is HttpOnly, Secure by default, SameSite=Lax (`AuthProperties` cookie settings); a pre-sign-in session is revoked on sign-in (session fixation); sign-out revokes server-side.
- **Membership every request:** `SessionOrganizationContextFilter` re-checks membership and org existence on each request. Role changes and removals take effect immediately (`OrganizationAdminAccess` queries the membership table per call).
- **Platform routes:** `/admin/organizations` and `/admin/connectors` are gated in the filter and again in controllers (`PlatformAdminAccess`).
- **Organization scoping (most reads):** `WorkflowDefinitionService`, `WorkflowExecutionService.getExecutionById`/`getTaskExecutions`, `FormSubmissionController`, `PollTriggerController`, `WebhookTriggerController`, `WebhookSubscribeController` use `findByIdAndOrganizationId` or `assertSameOrganization`, and return 404 across orgs.
- **Human task respond** checks the execution's org before recording.
- **OAuth callback login-CSRF defence:** state is single-use, expires after 10 minutes, and is bound to the initiating user's session (`ConnectorOAuthController.callback`, `isInitiatingUserSession`).
- **Credentials at rest and in responses:** AES-GCM with random IV and 128-bit tag (`EncryptionService`); `maskCredentials` strips values from every response; OAuth client secrets masked on read (`ConnectorOAuthPlatformService`); custom OAuth client secrets in `OAuthState` encrypted.
- **Runtime credential check in core:** `CredentialProvider.resolveCredential` enforces org, PERSONAL owner and PLATFORM rules (C-5 is the API copies, not this).
- **MCP server secrets:** bearer token generated with `SecureRandom` (256 bits), stored encrypted, shown once, compared with `MessageDigest.isEqual`, regenerated by org admin only; MCP and STDIO disabled by default (`McpSettingsService.defaultSettings`).
- **Form public flow:** submissions are stored under the registration's org; `submitStep` checks that the execution belongs to the registration's org; session tokens are HMAC-SHA256 signed.
- **Script sandbox:** GraalJS with `HostAccess.EXPLICIT`, `IOAccess.NONE`, `allowNativeAccess(false)`, `allowCreateThread(false)`, and a statement limit (`ScriptEvaluationService`). SpEL uses `SimpleEvaluationContext.forReadOnlyDataBinding()` (`RuleEvaluator`), which blocks `T()` and method invocation.
- **Pagination on poll:** `workflow.api.poll.max-items-per-poll` and `max-tracked-keys` are configured (`application.properties:57-58`).
- **Error handling:** `GlobalExceptionHandler` returns a generic 500 body with no stack trace.
- **Actuator:** exposure limited to `health,info`, details `never`, env and java info disabled (`application.properties:19-27`).
- **Edge:** Nginx overwrites `X-Real-IP`, sets `client_max_body_size 20m`, and applies `limit_req` zones (`deploy/nginx/default.conf`).
- **Connector mutation guards:** `ConnectorController.update/delete` refuse SYSTEM and other-org rows (but see C-1 for the create path).
- **Outbound validation exists at save time** for HTTP task, poll and subscribe URLs (scheme check), and poll `max-items` caps apply. The gaps are listed in H-5.
- **Webhook ingress (re-read 2026-12-06):** inbound URLs carry a random callback token stored only as a SHA-256 hash for lookup and encrypted for display (`WebhookCallbackTokens`). The legacy workflow-id route is off by default and never accepts open mode (`WebhookInboundResolver.resolveLegacy`). Open (unverified) webhooks need an org-level opt-in that defaults to off, is stamped with who accepted it, and is writable only by org admins (`OrgWebhookSettingsController`, `WebhookOpenModeGuard`).
- **Legacy webhook controller removed** (C-8), and `/webhook-events` is no longer session-gated (M-2).

---

## 7. Out of scope, noticed

- `docker-compose.yml` still sets RabbitMQ `guest/guest` (lines 11-12) with the management UI on 127.0.0.1. The production template is reported to require credentials (commit `3930788`; not re-read here). Dev only, but should not be copied to deployment.
- `docker-compose-qa-e2e.yml` publishes MongoDB (`27018:27017`), Redis (`6380:6379`) and Neo4j (`7688:7687`, `7475:7474`) on all interfaces, not 127.0.0.1, and without auth. `docker-compose-qa.yml` binds these to 127.0.0.1.

## Fixed in WP1/WP6

- **C-1 (fixed):** `POST /connectors` ignores the body id and ownership fields and always creates an ORGANIZATION row for the caller's org; `PUT`/`DELETE` resolve only the caller's own ORGANIZATION row, so SYSTEM and other-org connectors return 404 and cannot be modified.
- **C-2 (fixed):** workflow create always generates a new id (body id ignored); the failed-sync rollback deletes only a record in the caller's organization; update was already org-scoped.
- **H-1 (fixed):** integration insights, exports and retry look up integrations and workflows by id and organization, and filter use cases by organization; no organization context fails closed.

## Fixed in WP2/WP3/WP7

- **C-3 (fixed):** `/api/v1/admin/**` is now a platform-admin route in `SessionOrganizationContextFilter`; `AdminConnectionController` asserts `PlatformAdminAccess` on both methods; `IntegrationCredentialService.createCredential` rejects PLATFORM scope unless the caller is a platform admin. `CredentialProvider` (core) denies every explicit credential id that does not match its scope rules (fails closed for a missing scope or owner).
- **C-5 (fixed):** `CredentialLookup.findUsable` is the single rule for loading a credential by id (own organization ORG_SHARED, owner-only PERSONAL, admin-managed PLATFORM). Used by `CredentialAuthResolver.applyAuth` (poll and subscribe, now given the owning organization) and `ConnectorTestService`. A foreign id resolves as not found. OAuth refresh posts the refresh token only to the SYSTEM connector's token URL. Background work cannot use PERSONAL credentials.
- **C-6 (partial):** verify already resolves the manifest with the SYSTEM-only lookup, so an organization `baseUrl` override is not reachable through `verifyConnection`. Hardened: the URL passes `OutboundUrlGuard` before any credential is attached. `ConnectorTestService` now sends credentials only to the platform connector's base URL. Open: redirects are still followed by the shared RestTemplate; `baseUrl` validation on connector create and update belongs to the connector controller.
- **H-9 (fixed):** PERSONAL credentials are visible, usable, editable and deletable only by their owner (platform admins excepted); lists hide other members' personal credentials; the owner is set server-side from the caller on create. Open: OAuth-callback PERSONAL credentials have no owner and are hidden from members until the OAuth state records the initiating user.
- **C-7 (fixed):** `workflow.mcp.stdio-enabled` (default false) plus a platform-admin caller are required. `McpTransportResolver` checks `McpStdioPolicy` before every spawn, and `IntegrationCredentialService.validateMcpFields` rejects STDIO at save time. Open: the org-level `allowStdioTransport` setting still exists in `McpSettings` but no longer has any effect; remove it with WP7.
- **Shared guard:** `com.app.common.net.OutboundUrlGuard.requireAllowed(url, allowPrivateTargets)` (config `workflow.security.allow-private-outbound`, default false). It is not yet applied to the HTTP task, poll, or MCP HTTP transport.

## Fixed in WP4/WP10

- **C-4 (fixed):** managed OAuth uses only the SYSTEM connector definition for the authorize and token URLs, so an organization override is never used with the platform secret. Custom-client URLs must be https and pass `OutboundUrlGuard`. Test: `ConnectorOAuthCallbackSessionBindingTest`. Open: the shared `RestTemplate` follows redirects, so the token request can still reach an unchecked host through a redirect.
- **H-7 (fixed):** the organization always comes from the caller's session, and the client-supplied `organizationId` is removed. GET authorize takes only the connector id (managed client), so no secret or client id is in the URL. Custom clients use POST.
- **M-4 (fixed):** PKCE with S256 on every authorization request. The verifier is encrypted in `OAuthState` and sent on the token exchange. Test: `PkceTest` (RFC 7636 vector).
- **H-2 (fixed):** `WebConfig` allows only exact origins from `workflow.security.cors.allowed-origins` (default empty, which leaves the CORS filter unregistered). Wildcards are refused at startup, and credentials are allowed only when an origin is listed. Test: `WebConfigCorsTest`.
- **M-1 (fixed):** `OriginCheckFilter` (`policy/edge`) rejects cookie-authenticated POST, PUT, PATCH and DELETE requests whose Origin (or Referer) does not match the request's scheme, host and port, or `workflow.security.allowed-origins`. Exempt: webhook-events, mcp, forms/public, actuator and requests without the session cookie. Test: `OriginCheckFilterTest`. The SameSite decision is documented in `application.properties`.
- **M-3 (partial):** `X-Real-IP` is still trusted unconditionally. The trust boundary is now explicit in `ClientIpResolver`, `RATE_LIMITING.md` and the Nginx config, and the API port must not be published. Trusted-proxy configuration is still open.
- **Cleanups:** `/webhooks/**` removed from the default rate-limit policy and tests; the Nginx webhook map covers only `/rest/webhook-events/`; the token segment is redacted in the access log (`redacted_main`); Nginx forwards `Host` with its port (`$http_host`) for the Origin check; `WORKFLOW_COOKIE_SECURE` is documented in `PRODUCTION_DEPLOYMENT.md`; OAuth-callback PERSONAL credentials record the initiating user as owner.
