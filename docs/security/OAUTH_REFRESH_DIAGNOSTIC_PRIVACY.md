# OAuth refresh diagnostic privacy

Status: scoped P0 candidate from workflow audit/version baseline 8677b7c. This is a logging producer change, not token lifecycle redesign.

## Risk and decision

The scheduled OAuthTokenRefreshJob logged credential and connector identifiers, a complete invalid provider response map, and generic exception messages plus stack traces. The on-demand CredentialAuthResolver logged the raw exception message and credential ID. A provider may return arbitrary nested values, reflect a secret, or cause a client exception containing a request URL, token, CR/LF or nested cause. An incomplete response is not audit evidence. Do not attempt key-name heuristics or regex secret detection.

Both producers now use a shared closed diagnostic classifier: HTTP status only within 100–599, NETWORK_FAILURE for the transport exception class, and REFRESH_FAILURE for other exceptions. Null/missing access-token responses use fixed NO_ACCESS_TOKEN; skipped and successful actions log only fixed classifications and the scheduled count. No credential/connector identifier, URL, body, token, exception message or Throwable is passed to those loggers. No new endpoint, dependency, crypto or capture mechanism. This change does not claim all framework DEBUG logs, credential lookup, crypto service errors or other OAuth producers are safe. Keep verbose HTTP logging disabled in production. A future canonical audit event should use verified context and fixed type/outcome, not turn these operational strings into an immutable journal.

## Behavior preserved

- Scheduled success still encrypts/stores refreshed values, preserves refresh token when absent from a valid refreshed response, advances expiry if numeric, and saves once. Scheduled 4xx still marks REVOKED and saves, other exception/invalid response still marks EXPIRED and saves; missing refresh token still clears expiry to avoid continual scheduling.
- On-demand success still decorates the current request with refreshed access token and saves. On-demand failure continues existing use of old credential for that call, with no new save/expiry/status change. This behavior is **not a recommendation that expired/revoked tokens are safe to use**; review refresh error semantics separately from log containment.
- Existing provider/client selection, org and credential lookup, refresh windows, ShedLock, form encoding, encryption, provider URL/redirect/egress, and response storage are not changed. No new provider traffic. Scheduled refresh can race with on-demand refresh; token rotation, atomic compare-and-set and refresh failure policy, untrusted token response validation, key/version/retention, common egress and bounded response handling are follow-up release gates.

Historical log exposure may exist. Do not copy old diagnostic text or identifiers into canonical audit; review approved retention/access/export and purge, backups and potential affected credential rotation with tenant authorization. No historical reads, deletion, production keys or provider secrets in this task.

## Acceptance and corrected disabled tests

Provider-free Mockito RestTemplate fixtures exercise both actual producer entrypoints. Real Logback producer appenders capture DEBUG/INFO/WARN/ERROR messages and assert no throwable proxy or synthetic credential/connector/org/token/client/query/nested-secret/CR-LF text. Mock persistence checks scheduled success, no refresh token, EXPIRED for network/5xx/invalid nested map/unexpected failure, REVOKED for 401; on-demand success/4xx/network/invalid map/unexpected failure checks actual Authorization header, existing no-save behavior and retained old fields. Cross-org lookup rejection test retained.

Two existing scheduled job tests were disabled. Re-enabled only after supplying complete tenant-aware/credential/client fixtures and verifying form encoding and preserved successful values. The old failure test asserted no save, conflicting with baseline code's explicit EXPIRED/save policy; corrected it to assert the actual pre-existing failure state, unchanged credentials/expiry and no encrypt. Tests prove behavior, not real encryption, real persistence/concurrent refresh or provider calls. Verify all targeted Surefire tests execute with zero skips, and ordinary backend verify succeeds.

OWASP API 2023: no endpoint, auth, role or route changes (API1/2/5/9); minimized diagnostics without raw property/message echo (API3/10); no expansion of traffic/work (API4/6); SSRF/redirect provider policy unchanged and remains review gate (API7); safe fixed logging, no insecure debug configuration (API8). No production readiness or complete audit claim.
