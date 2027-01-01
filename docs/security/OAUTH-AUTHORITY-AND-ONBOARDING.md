# OAuth platform authority and isolated onboarding

Production defaults to OAUTH; DEMO must be explicitly selected for isolated local
or test data only. In OAuth, a global operator requires an actual successful
Google sign-in with verified email and **the exact configured stable provider
subject and email pair**. Configure `PLATFORM_ADMIN_IDENTITIES` as comma-separated
`subject=email` pairs; for example `123456789012345678901=operator@example.com`.
Use the real stable subject obtained from an authorized provider-account identity
record and verify it independently. Never infer subjects from email or client
input. Blank configuration grants no platform administration; ordinary OAuth
signup still works. Duplicate subjects or emails, invalid pairs, legacy
`PLATFORM_ADMIN_EMAILS` and unsafe first-user bootstrap fail startup. Recovery
is out-of-band: configure at least one independently verified operator pair,
protect deployment configuration, then perform a fresh real provider sign-in.
Never use first-login takeover or temporarily switch production to DEMO.
OAuth requires both client ID and secret for sign-in and existing session access,
HTTPS Secure cookies, SameSite=Lax and root cookie scope; invalid configuration
fails closed at startup. Session TTL must be positive and at most 30 days,
state/PKCE TTL positive and at most 10 minutes. DEMO local HTTP cookie override
is permitted only with explicit isolated DEMO mode. Never disable TLS to recover
operator access.

The trusted provider's last email-verification claim is persisted; older missing
claims are not verified. Account updates recalculate the stored sign-in grant
from server configuration. A fresh granted sign-in is required to elevate.
Every session principal read independently intersects the stored grant with
current pair and provider provenance. Stale true flags cannot grant access;
observed loss deletes prior sessions and reduces current request authority.
A changed grant at sign-in also revokes prior sessions. Provider revocation
outside the application is not automatically observable before the next real
provider exchange; configured identity removal is effective on the next
protected request. Operators must sign in through the verified provider again
after privilege policy changes. Ensure coordinated configuration rollout across
replicas; these local config checks are not a distributed configuration fence.

New ordinary OAuth users receive only their own isolated named tenant
`personal-<account ObjectId hex>` when no legitimate membership exists.
Account ID and organization ID use separate collections and the explicit named
ID mapping accepted by both existing repository and staged authority boundaries.
This makes retries deterministic rather than creating a new tenant per callback.
The required unique account index on (signInMethod, providerUserId) and unique
membership index (userId, organizationId) prevent duplicate writes with racing
callbacks. Duplicate-key sign-in attempts fail closed and require a fresh
provider exchange. Operator access does not create a durable operator-organization
membership. Legacy memberships to platform-admin-org and demo-org are filtered
and denied for non-operator OAuth access (list, switch, protected routes, and
staged admission source authority). Ordinary explicit membership in other tenants
still works through the existing authorized membership routes.

Startup in OAuth never seeds demo accounts, publishes/moves orphan legacy data,
or repairs authorization membership. It verifies immutable workflow version pins
before startup and provisions only an empty reserved platform operator shell if
absent. Invalid legacy publication state fails secure startup and requires separate
review; the old compatibility migration remains available only in explicit demo
mode for isolated data. No startup deletion of existing demo/legacy accounts or
memberships. Existing orphan data is not automatically assigned to a customer.
If external provisioning is selected, account/membership indexes must already
exist and match required unique identity semantics. Conflicts fail startup with
fixed diagnostics, no duplicate identity values or destructive reconciliation.
Review legacy database records and resolve conflicts in a separate authorized
maintenance task, not an automatic boot.

Legacy OAuth/demo sign-in, session creation/switch, membership insertion and
startup source writes are denied by the migration interlock in DURABLE_REQUIRED
mode. Restrictive session deletion remains allowed. This is a denial-only
boundary, not READY, and does not certify transaction-coordinated admission,
session/role revocation, complete future source writer fencing, or claim-time
authorization. Historical accepted execution claims are not rewritten. Deployment
must keep the new durable paths disabled until the remaining source writers and
configuration revision protocol are proven. No production data inspection,
migration, provider call or external deployment performed in this change.

Tests: explicit identity pair / wrong subject / unverified / missing config /
malformed duplicates, live existing-session denial after allowlist removal,
isolated ordinary signup / no reserved membership / changed-grant revocation,
source interlock, reserved historical memberships, secure vs demo startup,
required index creation/verification/conflict redaction and mapped Mongo authority.
Real provider and deployed multi-replica rollouts remain release validation.

Execution history uses an explicit required nonunique compound index
`execution_history_org_root_start_id` on organizationId ascending, targetTaskId
ascending, startTime descending, _id descending, simple collation. The managed
startup verifier checks names, field ordering, uniqueness/sparse/partial/TTL
options, and collation. External index management must provision the same index
before startup. Preflight malformed legacy execution fields (array/object instead
of scalar organizationId/targetTaskId/date, or parallel arrays) and reconcile
in an authorized maintenance task; compound multikey creation or conflicting
index may fail and must block startup. Never automatically delete, rewrite or
hide execution history merely to create an index. The application does not claim
that index readiness validates all document field types; query projection and
runtime scope checks must independently reject malformed rows.
