# Webhook security (threat note)

## Risk
Public unauthenticated endpoints start workflows: forged or replayed events, guessable
addresses, a legacy path that skipped verification, oversized bodies, silently open webhooks.

## Model
- **Addressing.** `/webhook-events/{callbackToken}`. Token: 32 random bytes (SecureRandom,
  base64url). Stored as SHA-256 hash (unique lookup key) plus AES-GCM ciphertext (for display).
  Workflow identifiers are never accepted for GET challenges; optional legacy signed POST remains separately constrained below.
- **Modes.** Default `HMAC_SHA256`. `HEADER_SECRET` and HMAC compare with `MessageDigest.isEqual`.
  `CHALLENGE` serves only bearer-token GET handshakes; `NONE` is disabled.
- **Open delivery (NONE).** The historical preference and actor/time metadata are retained, but unsigned authoring and public execution are unavailable. A legacy preference cannot enable this mode. See [unsigned webhook containment](UNSIGNED-WEBHOOK-CONTAINMENT.md).
- **Challenge.** GET never falls back to a workflow identifier. One nonblank, valid UTF-8 challenge value is allowed (4096 bytes maximum; configured fields 256 bytes). Plain UTF-8 or escaped JSON response is not an HTML document; the final response forces safe media type and status, no-store, nosniff, restrictive CSP sandbox, same-origin resource policy, DENY framing and no-referrer. See [challenge response boundary](WEBHOOK-CHALLENGE-RESPONSE-BOUNDARY.md).
- **Replay.** With `timestampHeaderName`, HMAC covers `timestamp + "." + body` and the timestamp
  must fall within tolerance. Without it, the legacy body-only signature applies. Duplicate
  suppression uses `eventIdPath`. Gap: with neither, an exact replay inside the window is accepted.
- **Limits.** Body is read bounded; over the limit returns 413. Every failure gives a generic
  message; failed POST verification uses a bounded aggregate without disabling registration.
- **Legacy.** `POST /webhooks/{id}` is deleted. The filter whitelists `/webhook-events` (it
  previously returned 401 for public events). Legacy `/webhook-events/{workflowId}` works only with
  the flag below, only for unmigrated signed registrations, and never for NONE or challenge GET. Re-saving issues a token.

## Config (application.properties untouched)
`workflow.api.webhook.token-length`=32 (min 16), `...allow-legacy-workflow-id-urls`=false,
`...max-body-bytes`=1048576, `...replay-tolerance-seconds`=300. Org setting
`webhooks.allowOpenWebhooks`=false.

## Open items
- Done (WP4/WP10): nginx access logs exclude the `/webhook-events/` token segment and query (`redacted_main` format). Its error log is not redacted; restrict access and retention. The normalized webhook route also emits no-referrer.
- Done: `RateLimitProperties` no longer lists the deleted `/webhooks/**` route.

## Tests
Backend: `WebhookEventVerifierTest`, `WebhookInboundResolverTest`, `WebhookOpenModeGuardTest`,
`WebhookCallbackTokensTest`, `WebhookUrlBuilderTest`, `OrgWebhookSettings*Test`, `WebhookEventControllerTest`.
Frontend: `ReceiveWebhookTab.test.tsx`, `OrgWebhookSettings.test.tsx`.
