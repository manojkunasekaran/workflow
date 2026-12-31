# Dormant organization quota usage view

## Boundary and contract

The reusable `QuotaUsageDashboard` is an application-styled, read-only view with no
route, API client, localStorage, auth-store lookup, polling, or policy mutation.
It does not activate quota enforcement, expose a new endpoint, or grant privileges.
The caller must provide a current authoritative snapshot for the selected
organization only after the backend has checked a distinct quota-view permission
in that organization's context. Never retain a previous organization's available
state after the actor or selected organization changes. Change immediately to
loading, denied, or unavailable as appropriate, cancel stale reads, and reject
late responses for another context.

The shape corresponds to the dormant `OrganizationQuotaUsageStore.UsageProjection`
at e6740f17, not a live API DTO. The dormant API-layer DTO adapter now serializes every
Java `long` (revision, cap, accepted, remaining) to a canonical decimal string,
including zero; JSON numbers cannot preserve all int64s in browser JavaScript.

| Field | Meaning |
| --- | --- |
| revision | Positive exact effective policy revision |
| zone | Server-authoritative named IANA accounting timezone |
| evaluatedAtUtc | Trusted transaction evaluation instant, precise UTC ISO string |
| production, test | Separate pools |
| daily, monthly | Each pool's calendar windows |
| cap, accepted, remaining | Nonnegative finite int64 decimal strings; remaining = max(cap - accepted, 0) |
| windowStartUtc, nextResetUtc | Server-computed half-open UTC interval; nextResetUtc is the exclusive boundary |

No absent/unlimited cap semantics are inferred. Zero denies new roots. Test
counts are separate from production counts; their actual admission routing and
authorization are release gates. Counts are accepted roots, not task results,
workspace-specific quotas, concurrency, or billing data. Browser timezone logic
only formats the server boundaries, never derives/reset intervals or counts.
An unsupported timezone, malformed/partial snapshot, inconsistent counts, or
unsafe numeric wire representation makes the entire view unavailable. The
component does not keep stale data, auto-recompute policy, or infer a new
window when the clock passes a boundary.

The caller supplies a discriminated status: loading, denied, unavailable, empty
(no authoritative snapshot), or available with snapshot. Empty is not zero usage;
denied/unavailable disclose no quota values. No arbitrary error messages are
accepted. Optional refresh is a caller-provided read action only. Distinct
daily/monthly native meters uniquely labelled by pool and window clamp an exceeded cap visually to 100%; a zero cap has no
percentage and earlier accepted usage stays visible. Counts use BigInt and exact
formatting. The UI explains pool and policy semantics and shows UTC and named
local reset times. Policy is strictly read-only until backend capability and
audited mutation integration.

## Integration / release gates

- First enable an authenticated org-scoped usage read with ready verified indexes,
  membership/permission revocation handling, strict typed DTO, explicit generic
  denied/unavailable semantics, correlation/metadata-only access audit, and no
  fallback to legacy counters. Recheck server permission on every request.
- A separate tightening command must use current authoritative revision,
  separately authorized quota-admin role, exact integer caps within verified
  entitlement, no cap increase or timezone change, and server-side validation
  of every cap even if UI validation exists. The dormant
  `OrganizationQuotaPolicyStore` (5726fc3) serializes tightening/admission,
  preserves counts and writes audit/delivery atomically; it is not activated.
  Expose generic conflict/unavailable results and require refetch; no optimistic
  policy write, local reset, or writable controls until this gate is met.
- Do not infer permitted operations from this view or client-supplied org ID.
  Authorization, tenant isolation, idempotency/limits and auditing are
  enforcement in the backend. No changes to sessions, credentials, routes,
  networking, CORS, storage, or dependencies in this candidate. No live endpoint or
  provider traffic. The synthetic test-only QA component harness is not part
  of the product branch.

## Validation

Unit tests use the existing Vitest/Testing Library environment and actual view,
checking exact long counts, all status states, malformed/partial snapshots,
zero/reduced caps, separate pools, nanosecond/half-open windows, named timezone
and DST reset display data, and keyboard-only retry/refresh without edit controls.
Isolated QA-only browser harness uses a direct local Vite entry (not app
navigation), production styles/components, synthetic fixture and strict
loopback-only request handling; no backend or external API traffic. Actual
browser keyboard/device/theme verification is a view-level test, not a live
API, policy, or production accessibility certification.
