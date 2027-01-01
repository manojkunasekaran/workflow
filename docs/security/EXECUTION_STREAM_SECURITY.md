# Execution read and SSE authorization

## Threat and scope

The live execution endpoint (`GET /executions/{id}/stream`) previously attached a Redis event listener before checking whether the requested execution belonged to the caller's authenticated organization. A rejected cross-organization or missing execution could therefore retain a listener even when the HTTP request failed. Multiple subscribers for the same execution also overwrote a single execution-keyed emitter entry, while failed initial snapshots had no immediate listener cleanup.

This change reuses the existing authenticated organization context and makes execution detail/task read authorization a tenant-scoped repository lookup. A missing or foreign execution is a 404; the SSE endpoint returns an empty 404 to accommodate EventSource's `text/event-stream` accept header. No listener is installed for a failed initial lookup. A fresh authorized read after registration supplies the initial snapshot and prevents a state transition from being missed in the interval between initial authorization and subscription. If the second lookup fails, the subscription is discarded before returning; each listener is tracked separately per emitter and removed idempotently on completion, timeout, error, explicit discard or failed send. Malformed broker events are ignored and not logged verbatim.

## Verification

- `WorkflowExecutionControllerTest` covers inaccessible/missing execution with SSE acceptance and verifies no listener; it checks API authorization-before-subscription ordering, the fresh state snapshot, and cleanup when a run disappears after subscription.
- `WorkflowExecutionServiceTest` verifies execution details and task read access use the current organization and never query task executions after a failed execution lookup.
- `ExecutionStreamServiceTest` verifies snapshot failure cleanup, idempotent cleanup of independent connections and isolation from malformed/unrelated events.
- `WorkflowSecurityIsolationE2E` exercises the real session filter and tenant boundary across execution details, task reads, and SSE, including anonymous and foreign sessions.

## Security review / follow-up

This slice addresses object-level authorization and resource cleanup without changing the success response schema, authentication mode, authorization roles, or external API consumption. It introduces no outbound URL, credential storage, provider, dependency or public route. Existing rate limits still apply; per-tenant SSE connection budgets, ongoing authorization revocation of long-lived authenticated streams, and explicit sanitized execution/task DTOs and approved payload capture remain separate enterprise work packages. The existing task outputs and authorized stream event payloads have not been audited or redacted by this patch. Do not treat SSE authorization as proof of full execution data confidentiality or production readiness. The documented single route and status contract remain in use; error messages contain no raw payload or credential and tenant-mismatch details are not returned by this endpoint.
