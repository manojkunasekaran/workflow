# Execution detail: scoped monitoring and honest connection state

## User-facing behavior

The standalone `/executions/:id` route and embedded Studio inspector share the same execution-view component. A signed-in actor with an active organization must be present before the component requests detail data. The scope includes account, active organization, authentication mode, current membership role and platform-admin flag. Changing any scope value or execution ID remounts the view, clears data, canvas and dialog state, and closes the prior event stream. Old responses and event callbacks cannot populate the newly scoped view.

The detail endpoint, not the event stream, determines the status, graph and task records displayed. The existing unavailable-pinned-snapshot view continues to show only observed facts when the historical graph is unavailable. The connection strip shows whether live updates are connecting, connected, reconnecting, stopped after the retry budget, or not required. It also shows the local time at which the last detail read succeeded. A connected indicator is transport state, not a claim of a lossless delivery guarantee. Completed or failed runs do not open a stream; operators can still manually refresh.

## Threat and resource model

- Account/tenant switches and execution navigation previously risked retaining the same component's data and asynchronous stream behavior. Scoped keys and layout cleanup invalidate these responses synchronously from the presentation perspective; each callback also checks the current auth-store scope.
- Open a credentialed stream only after a matching execution-detail read completes and has a known active status (pending, queued, running or paused). The server remains responsible for actual authorization on every request.
- Validate the execution ID and recorded status allowlist before treating an event as an invalidation hint. Ignore oversized (>8,192 characters), malformed, unknown-status, mismatched-ID and streaming-chunk events. Never copy stream fields into displayed run status and never log event payloads.
- Coalesce a burst into a detail read after 750 ms. While that refresh runs, keep at most one dirty flag; repeated hints do not start parallel reads. Manual refresh and stream refresh share one in-flight detail request per scoped component.
- Bound each connection establishment attempt to 10 seconds at the client. On failure close that source; make at most five retries with 1, 2, 4, 8 and 16 second delays, re-reading the authorized detail before reconnecting. Successful socket opens do not reset the retry budget; explicit manual refresh does. Stop reconnecting on terminal or failed detail reads, scope changes, unmount or exhaustion.
- The user sees last recorded data labelled while reconnecting/stopped. A failed detail refresh clears the graph and displays a fixed retry message (no raw upstream diagnostic).

## Verification and limitations

The component regression suite covers terminal no-connect, no-session denial, initial detail-before-connect, credentialed stream connection, matching hint coalescing, hostile/malformed event rejection, old organization response and callback invalidation, account and role changes, retry exhaustion and explicit restart, connection timeout, and failure on reauthorization. Existing exact historical snapshot and unavailable-history assertions remain.

This is frontend hardening, not backend authorization or stream-retention certification. No new endpoint, credential handling, token storage, permission or mutation is introduced (OWASP API Security 2023 applies to the existing APIs). The browser EventSource may still receive raw bus payload bytes prior to the character check; server-side closed metadata-only projection, subscriber limits, and continuous revocation remain separate security work. Already-dispatched HTTP requests are not canceled, and backend/detail loader timeouts and tenant-safe server reads remain necessary. The old component cannot publish their responses after scope changes. The graph loader may make dependent reads before the component receives its aggregate result; that path needs its own request-scoped cancellation/authority checks. No live-delivery guarantee, server capacity limit or production-readiness claim follows from this UI.

CI should run the existing frontend build, entire unit suite and browser smoke suite, plus strict lint for the changed view, live-update hook and component regression. The isolated hook logic can be exercised without a project checkout, but that does not replace actual React tests or responsive browser visual/accessibility review.
