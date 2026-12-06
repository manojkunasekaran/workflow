# Session and OAuth sign-in security

## Risks and fixes
| Risk | Fix |
|---|---|
| Session token guessable or replayable from a DB leak | 256-bit `SecureRandom` token in the cookie; only its SHA-256 is stored as the `_id` (`AuthSessionService`, `AuthTokens`). |
| Session fixation | `startSession` revokes any session the browser presents, then issues a new token on every sign-in (demo and OAuth). |
| No sign-out-everywhere | `revokeAllSessionsForUser` (`deleteByUserId`) is available for password, role or privilege changes. Not yet wired to an endpoint. |
| Cookie theft / CSRF on cookies | HttpOnly always; Secure, SameSite and Path from `workflow.auth.cookie.*`. |
| OAuth login CSRF (attacker completes their own login in victim's browser) | Random `state` in a cookie, compared in constant time (`MessageDigest.isEqual`). Connector callback also requires a session of the user who started the flow (`OAuthState.initiatingUserId`). |
| Authorization code interception | PKCE S256: verifier in an HttpOnly cookie, sent on token exchange. |
| Access token leaked in URLs or logs | Userinfo call sends `Authorization: Bearer`; no token in query strings. |
| Unverified email grants platform admin | Admin by email only when `email_verified` is true; missing claim counts as false. |
| Silent first-user platform admin | Bootstrap rule runs only when `bootstrap-first-user-as-platform-admin` is true (default false). |

## Configuration keys (`workflow.auth.*`)
- `session-cookie-name`: `workflow`
- `session-ttl`: `PT720H` (30 days)
- `oauth-state-cookie-name`: `workflow_oauth_state`
- `oauth-pkce-cookie-name`: `workflow_oauth_verifier`
- `oauth-state-ttl`: `PT10M` (state and PKCE cookies)
- `bootstrap-first-user-as-platform-admin`: `false`
- `platform-admin-emails`: `[]` (verified emails only)
- `cookie.secure`: `true`. Set `false` only while the site is served over plain HTTP.
- `cookie.same-site`: `Lax`; `cookie.path`: `/`

## Behaviour changes to know
- After deploy, existing sessions and in-flight connector OAuth states are invalid (users sign in again).
- Fresh installs no longer make the first OAuth user an admin; use `platform-admin-emails`.

## Tests
- `AuthTokensTest`, `AuthSessionServiceTest`: token encoding, hashed id, cookie flags, fixation, expiry, logout, revoke-all.
- `OAuthSignInServiceTest`: S256 challenge matches the verifier cookie, cookie TTL, state mismatch, `email_verified` default.
- `UserAuthServiceTest`: verified-email admin rule, bootstrap flag. `ConnectorOAuthCallbackSessionBindingTest`: wrong or missing session never reaches the token exchange.

## Future migration
Spring Security (session management, CSRF, OAuth2 login with PKCE) and Spring Session (Mongo-backed sessions) are the
standard replacements for this custom session code. Moving to an external IdP (OIDC) would remove the local password
and provider handling. Both swaps are contained in `service/auth` and `AuthContext`, so business code is unaffected.
