# Browser execution stream: closed metadata and bounded fanout

## Contract and threat

The existing authorized `GET /rest/executions/{id}/stream` endpoint is a browser invalidation channel, not the execution journal. Previously the API decoded the internal Redis message and then forwarded its **original** JSON bytes to the browser, including arbitrary payload fields, AI streaming chunks, task IDs and timestamps. It also installed a bus listener per SSE connection and created emitters with an unlimited timeout. This exposed more than the browser needed and made fanout and buffering unbounded.

Each API process now installs one internal bus listener. Before parsing, reject inputs above a configured character ceiling (measured after the existing shared subscriber converts Redis bytes into a String). Read only the two exact scalar fields, reject duplicate required fields and trailing JSON, and allow only exact current recorded statuses PENDING, QUEUED, RUNNING, PAUSED, COMPLETED or FAILED. Snapshot and bus events use the same closed projection. Browser data events contain exactly:

```json
{"executionId":"opaque-run-id","status":"RUNNING"}
```

Other fields and nested payloads are not materialized or serialized by the browser-facing service. In particular, STREAMING and unknown statuses are not forwarded. No raw event bytes, task details, organization fields, diagnostics or chunk text enter the SSE data. Malformed input and delivery failures do not expose raw exception messages. The internal ExecutionEvent schema, publisher and shared subscriber are unchanged; other internal consumers remain independent. An event can only cause a subscribed browser to re-read authoritative recorded facts; it is not an authorization grant or durable status assertion.

## Per-replica resource limits

Configure with standard Spring Boot properties under `workflow.api.execution-stream`:

| Property | Default | Accepted bounds |
|---|---:|---|
| `max-open` | 512 | 1–4096 |
| `max-per-execution` | 16 | 1–128 and no greater than max-open |
| `max-event-chars` | 8192 | 256–65,536 after String decode |
| `max-events-per-subscription` | 512 | 1–2048, including snapshot |
| `lifetime` | 5m | 15s–15m |
| `delivery-workers` | 8 | 1–32 |
| `delivery-queue-capacity` | 256 | 1–4096 |

Invalid limits fail startup instead of silently disabling protection. Subscription admission is synchronized and indexed by exact globally unique execution ID; a saturated or invalid subscription returns an empty 503 with no-store (no new listener). The browser's existing bounded retry behavior can reconnect and reauthorize or offer manual refresh.

An accepted input is parsed once and projected/serialized once for the matching run's subscribers, rather than once per connection. Each emitter may have at most one scheduled delivery and one replaceable pending projection. A fixed-size executor with a bounded queue performs routine SSE writes; when full, close the affected subscription rather than write on the Redis callback thread or keep an unbounded queue. The hard send budget includes the snapshot and bounds application attempts even if MVC has not yet initialized the emitter. Servlet async timeout, error, explicit unsubscribe, exhaustion and shutdown remove registry/pending entries. A blocked writer can occupy a worker but cannot grow the work queue or per-emitter pending slot. Socket-write deadlines, edge connection limits and slow-client load tests still matter; an async timeout does not prove a hard wall-clock limit for every blocked write.

## Verification

The real service tests exercise subscription-capacity checks (including concurrent claims), exact snapshot matching and rejection, startup validation, Spring property binding and bean lifecycle, pre-initialization send budget, actual MockMvc SSE response through the current controller, payload privacy and two-field projection including malformed/ambiguous/oversized/foreign events, distinct connection fanout, empty no-store 503, single-slot coalescing with a controlled blocked sink, and executor saturation with explicit subscriber release. The existing controller authorization tests remain applicable. No controller route or internal event schema changes in this slice.

Run the full backend Maven verify and existing security scans. Targeted tests: `mvn -pl services/api -am -Dtest=ExecutionStreamServiceTest,WorkflowExecutionControllerTest -Dsurefire.failIfNoSpecifiedTests=false test`. Review the actual test evidence before claiming success. 

## Security boundaries not certified

This change relies on the existing controller's tenant-authorized detail read before subscription and its fresh read after registration. A new HTTP request must still be authorized; a long-lived established servlet stream is not continuously reauthorized by this service. Finite lifetime/event budgets narrow its lifetime but do not provide immediate server-side revocation or tenant-wide fairness. Per-process/per-execution limits are not distributed business quotas. Redis input allocation before String decode, publisher/subscriber diagnostic privacy outside this API service, continuous authorization epochs, managed Redis trust, durable execution lineage, edge write/time limits and cross-replica load/recovery remain independent gates.

OWASP API Security 2023: no new route, credential, session, mutation, outbound destination, or privilege grant is introduced. Existing object/function-level authorization is unchanged, while browser property disclosure and resource consumption are narrowed. Internal bus data is treated as untrusted for this projection, and no arbitrary objects/payloads are returned. The endpoint remains an invalidation hint, not a lossless event delivery guarantee or production-readiness claim.
