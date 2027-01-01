# Session lifecycle: non-upserting tenant switch

## Threat model

A browser holds a random 256-bit session cookie; MongoDB stores the SHA-256 digest as its identifier. An already-loaded AuthSession object is not a write grant. Previously, organization switching mutated that object and called MongoRepository.save, an upserting full replacement. A concurrent logout, administrator policy removal or user-wide revocation could delete the row; a stale switch could recreate it. A stale simultaneous switch could overwrite the first.

The switch checks owner and expiry, validates membership, and performs a conditional existing-row update on exact identifier, user, expected active organization and expiry greater than the current instant. Only the active organization changes; neither the session identifier, expiry nor creation time changes. Same-organization requests do not write; each successful response rereads the persisted live session. Failed, deleted, expired or stale snapshots fail closed with a fixed unauthorized response. The controller does not reissue the session cookie during a switch. An observed administrator policy revocation deletes all sessions for that account and rejects the current request rather than continuing with an already-revoked session.

## OAuth authority review (CodeQL run 53131196872)

The two Java high-severity conditional-bypass records point to AuthController.java:93 and UserAuthService.java:115 in the evaluated commit. The callback takes a browser-controlled authorization code and state, but must first pass constant-time state/cookie comparison, PKCE proof, fixed Google HTTPS token and userinfo endpoints, and no-redirect transport. Only OAuthSignInService can construct the immutable VerifiedOAuthIdentity; its claims come from the provider userinfo response, not request JSON. UserAuthService resolves the account by OAUTH and exact provider subject; the platform grant also requires a currently configured unique exact subject and case-normalized verified email pair. No first-user or email-only grant is accepted. Ordinary OAuth sign-ins never enroll in a shared reserved operator or demo tenant. Persisted privilege is rechecked against current policy.

These facts document the reviewed trust boundary, not a formal CodeQL resolution: the full SARIF dataflow and provider/TLS failure tests are still required. Do not suppress the reports or mark release-ready based on this review alone. This change addresses an independently identified session resurrection issue, not the scanner alone.

## Tests and remaining gates

Unit tests check revoked, expired/foreign and unchanged-tenant requests, exact persisted success and policy revocation. AuthSessionOrganizationSwitchMongoIT uses the actual Spring Data repository against the isolated CI Mongo replica set, checks one exact change, preserved metadata, stale/expired/wrong-owner denial, and a separately established revocation-before-switch. E2E uses an explicitly labeled in-memory mirror; only Mongo integration proves actual update mapping.

This is local session mutation hardening, not cross-collection source coordination. Membership and account revocation races across active requests, policy regrant, session-grant epoch binding, bulk-revocation indexing, hardened IdP/OIDC ID-token validation, and audited source-fenced session creation/revocation remain production gates. No runtime migration or existing session deletion is performed by this development patch.
