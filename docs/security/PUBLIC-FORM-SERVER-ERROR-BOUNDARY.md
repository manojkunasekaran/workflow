# Public form server error disclosure

Matched PublicFormController PROD/TEST GET and POST handlers are anonymous by design. A
controller-scoped, highest-priority error advice returns fixed JSON and no-store for
validation, not-found, authorization, malformed body, unknown internal exceptions,
and the existing admission denial codes/statuses. It neither logs exception details
nor copies user-supplied text, field errors, resource IDs, or request context into
error bodies. Existing success responses and other controllers are unchanged.

A POST validation error does **not** prove it is safe to retry. The current
FormPublicOrchestrationService can create/dispatch a root or persist answers/resume
before buildViewForExecution reports that the form has not settled. The new error
copy does not encourage retries or claim failure of all effects. Durable scoped
idempotency (landing and each step), immutable version/session binding, atomic
admission and reconciled outcome retrieval are still required. FormSubmissionStore
encrypts the separate submission records, but execution input variables and task
execution answers are separate existing storage paths, not covered by this change.

SessionOrganizationContextFilter and OriginCheckFilter explicitly exempt these
routes; anonymous TEST access remains existing behavior and requires independent
authorization policy review. RateLimitFilter denial retains independent static
429 problem response and Retry-After; no rate-limit or session policy change.
The advice does not cover requests rejected before a controller is selected,
container/proxy error pages, lower-layer runtime/driver diagnostics, or gateway
access/error logs (current Nginx log format retains non-webhook request URI and
referer). Those need separate redaction and retention proof before production.
This slice is not complete end-to-end data privacy certification.

Regression: real MVC dispatcher with public controller and both advice classes
(mock orchestration); PROD/TEST, GET, landing/step POST, malformed body,
authorization, 503 and 500, log capture, no-store/JSON, success and non-public
controller scope. Run ordinary PR Maven verify.
