# HTTP and connector execution data protection

## Threat and scope

`HttpTaskExecutor` and `ConnectorTaskExecutor` used to persist resolved request URLs, bodies and all headers after credential injection, including bearer tokens, Basic authorization, cookies and arbitrary connector-defined authentication header names. Raw response headers and exception text could also reveal credentials. Response output maps are saved separately by the workflow engine, so masking only audit details would not be sufficient.

## Safe projection

Both executors use the same per-request `HttpExecutionMetadata` projection. The real outgoing `HttpEntity` and URL are unchanged; credentials are attached exactly as before. The projection keeps only the destination origin (scheme, host, port), method, timestamp and an allowlist of operational headers for request metadata. It never records the path, user information, query, fragment or request body. Response diagnostics retain status/timestamp, allowlisted headers and the workflow response body. Sensitive header names are filtered case-insensitively, including authorization/proxy authorization, cookies, API-key, token/secret/password and connector-configured credential header names. Credential-provider values, sensitive header values (including common bearer/basic and cookie forms), URL user information/recognized sensitive query parameter values, and their common URL-encoded representations are tracked for literal masking in response values, JSON keys and nested workflow data. This is not a general decoder or data-loss-prevention system. No credentials are mutated or replaced on the wire.

To maintain ordinary workflow semantics, response outputs retain the same `statusCode`, `headers` and `body` keys. Non-sensitive response headers, such as pagination metadata, remain available in outputs; sensitive headers are intentionally omitted and known credential echoes are masked in both diagnostic records and outputs. Response bodies remain workflow data, not an authoritative audit log. A workflow that deliberately returns or reuses a known credential value from a response will now receive a mask rather than that value. Newly returned unknown credentials in arbitrary response payloads or other non-sensitive response header values, unknown secrets in arbitrary request bodies, and arbitrary encoding transformations cannot be recognized reliably by this projection and are **not** claimed confidential. A future data classification, encrypted retention/access policy and workflow-safe secret reference model must address that separately. Do not use this projection as a substitute for tenant isolation, outbound policy or encrypted storage.

Status errors retain a numeric status without logging raw remote body/exception detail. Transport errors produce a generic diagnostic message, avoiding persisted exception URLs and query strings. The projection does not retroactively remove existing stored records: production rollout must assess historical exposure, rotate affected credentials as appropriate, and authorize a migration/purge under retention policy. Existing raw trigger inputs, outputs from other task types, connector scripts, logs from other layers, and configuration/interpolation data are separate remediation items.

## Verification

`HttpExecutionMetadataTest` checks origin-only URLs, configured and standard credential names, known credential echoes (including encoded values in nested JSON/header values), and ordinary response values. `HttpTaskExecutorTest` and `ConnectorTaskExecutorTest` cover credentials on the actual request, safe persisted metadata and outputs, pagination headers, failures and generic transport diagnostics. Only synthetic test credentials are used.

## API security review

- Object/role authorization and authentication remain the existing credential provider and tenant policy; no new endpoint or permission is introduced.
- Object property exposure and unsafe remote API consumption are narrowed by separating wire values from persisted metadata, excluding sensitive headers and masking known credential echoes.
- No new network destination, dependency, session/credential mechanism or alternate route is introduced. Existing outbound validation, network timeouts, bounded inputs, response-size and concurrency controls, and global usage quotas remain distinct work; this projection cannot prevent SSRF or resource exhaustion.
- Logging and secure defaults are improved by avoiding full request/body/headers and raw transport exceptions. Encryption at rest and historical-data retention are separately governed.
- The existing output keys remain; intentional omission of sensitive response headers and full request diagnostics is an explicitly documented security compatibility change, not an undocumented response contract.
