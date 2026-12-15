# Webhook security (threat note)

## Risk
Public unauthenticated endpoints start workflows: forged or replayed events, guessable
addresses, a legacy path that skipped verification, oversized bodies, silently open webhooks.

## Model
- **Addressing.** `/webhook-events/{callbackToken}`. Token: 32 random bytes (SecureRandom,
  base64url). Stored as SHA-256 hash (unique lookup key) plus AES-GCM ciphertext (for display).
  Workflow ids never address a webhook.
- **Modes.** Default `HMAC_SHA256`. `HEADER_SECRET` and HMAC compare with `MessageDigest.isEqual`.
  `CHALLENGE` serves GET handshakes. `NONE` is open delivery.
- **Open delivery (NONE).** Requires org setting `webhooks.allowOpenWebhooks` (default false,
  set by org admins via `PUT /settings/org-webhooks`) and a server-stamped acceptance
  (`openAcceptedBy`/`openAcceptedAt`, not client-settable). If the org setting is turned off,
  NONE fails closed with a generic 403. Open webhooks are reachable only by token.
- **Replay.** With `timestampHeaderName`, HMAC covers `timestamp + "." + body` and the timestamp
  must fall within tolerance. Without it, the legacy body-only signature applies. Duplicate
  suppression uses `eventIdPath`. Gap: with neither, an exact replay inside the window is accepted.
- **Limits.** Body is read bounded; over the limit returns 413. Every failure gives a generic
  message and goes through `recordVerificationFailure`.
- **Legacy.** `POST /webhooks/{id}` is deleted. The filter whitelists `/webhook-events` (it
  previously returned 401 for public events). Legacy `/webhook-events/{workflowId}` works only with
  the flag below, only for unmigrated registrations, and never for NONE. Re-saving issues a token.

## Config (application.properties untouched)
`workflow.api.webhook.token-length`=32 (min 16), `...allow-legacy-workflow-id-urls`=false,
`...max-body-bytes`=1048576, `...replay-tolerance-seconds`=300. Org setting
`webhooks.allowOpenWebhooks`=false.

## Open items
- Done (WP4/WP10): nginx access logs redact the `/webhook-events/` token segment (`redacted_main` format). Its error log is not redacted.
- Done: `RateLimitProperties` no longer lists the deleted `/webhooks/**` route.

## Tests
Backend: `WebhookEventVerifierTest`, `WebhookInboundResolverTest`, `WebhookOpenModeGuardTest`,
`WebhookCallbackTokensTest`, `WebhookUrlBuilderTest`, `OrgWebhookSettings*Test`, `WebhookEventControllerTest`.
Frontend: `ReceiveWebhookTab.test.tsx`, `OrgWebhookSettings.test.tsx`.
