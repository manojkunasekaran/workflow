# Session and OAuth sign-in security

## Risks and fixes
| Risk | Fix |
|---|---|
| Session token guessable or replayable from a DB leak | 256-bit `SecureRandom` token in the cookie; only its SHA-256 is stored as the `_id` (`AuthSessionService`, `AuthTokens`). |
| Session fixation | `startSession` revokes any session the browser presents, then issues a new token on every sign-in (demo and OAuth). |
| No sign-out-everywhere | `revokeAllSessionsForUser` (`deleteByUserId`) is available for password, role or privilege changes. Not yet wired to an endpoint. |
| Cookie theft / CSRF on cookies | HttpOnly always; OAuth requires Secure, SameSite=Lax, Path=/ and distinct `__Host-` names with no Domain; duplicate or malformed tokens are rejected. Explicit local DEMO has distinct unprefixed names. |
| OAuth login CSRF (attacker completes their own login in victim's browser) | Random `state` in a cookie, compared in constant time (`MessageDigest.isEqual`). Connector callback also requires a session of the user who started the flow (`OAuthState.initiatingUserId`). |
| Authorization code interception | PKCE S256: verifier in an HttpOnly cookie, sent on token exchange. |
| Access token leaked in URLs or logs | Userinfo call sends `Authorization: Bearer`; no token in query strings. |
| Unverified email grants platform admin | Exact configured provider subject and verified email pair only; missing verified claim and email-only grants fail closed. |
| Silent first-user platform admin | Unsafe bootstrap configuration is rejected. |

## Configuration keys (`workflow.auth.*`)
- `session-cookie-name`: `__Host-workflow` in OAuth; `workflow` in explicit local DEMO.
- `session-ttl`: `PT720H` (30 days)
- `oauth-state-cookie-name`: `__Host-workflow_oauth_state` in OAuth.
- `oauth-pkce-cookie-name`: `__Host-workflow_oauth_verifier` in OAuth.
- `oauth-state-ttl`: `PT10M` (state and PKCE cookies)
- `bootstrap-first-user-as-platform-admin`: `false`; true rejected.
- `platform-admin-identities`: explicit unique provider subject=verified-email pairs; legacy email-only configuration rejected.
- `cookie.secure`: `true`. Set `false` only for isolated explicit DEMO on local HTTP; OAuth rejects this configuration.
- `cookie.same-site`: `Lax`; `cookie.path`: `/`

## Behaviour changes to know
- No legacy OAuth cookie-name fallback. Existing old-name cookies require reauthentication. OAuth names must be distinct `__Host-` names. Rate limiting and CSRF use the effective session name from AuthProperties.
- Fresh installs never grant the first OAuth user administrator authority; explicitly configure verified identity pairs.

## Tests
- `AuthTokensTest`, `AuthSessionServiceTest`: token encoding, hashed id, cookie flags, fixation, expiry, logout, revoke-all.
- `OAuthSignInServiceTest`: S256 challenge matches the verifier cookie, cookie TTL, state mismatch, `email_verified` default.
- `UserAuthServiceTest`: verified-identity pair rule and rejected bootstrap. `ConnectorOAuthCallbackSessionBindingTest`: wrong or missing session never reaches the token exchange.

## Future migration
Spring Security (session management, CSRF, OAuth2 login with PKCE) and Spring Session (Mongo-backed sessions) are the
standard replacements for this custom session code. Moving to an external IdP (OIDC) would remove the local password
and provider handling. Both swaps are contained in `service/auth` and `AuthContext`, so business code is unaffected.
