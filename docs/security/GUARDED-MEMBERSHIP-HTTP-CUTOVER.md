# Guarded organization membership mutation: HTTP cutover

This slice connects the existing transactional OrganizationMembershipMutation
to real organization-member role change and revoke endpoints. It preserves the
existing Antigravity workflow audit/versioning; these are organization POLICY
events, not workflow versions.

## Runtime contract

The existing global `workflow.api.source-writer-mode` remains LEGACY by
default while the whole-system coordinated cutover is incomplete. LEGACY
routes continue using the old service and **are not production readiness
evidence**. In DURABLE_REQUIRED:

- PUT /rest/organizations/members/{membershipId}/role requires JSON
  `{"expectedRole":"MEMBER","role":"ORGANIZATION_ADMIN"}` (observed current
  role and a different requested role).
- DELETE /rest/organizations/members/{membershipId}?expectedRole=MEMBER
  requires the observed role.
- Add-member/invitation remains unavailable; no guarded create path is
  implied.
- An explicit optional guarded writer bean is required. If absent, stale
  mode, malformed state, unavailable storage, or any required preparation
  proof is absent, no legacy repository path runs.
- The actual resolved guarded operation enforces trusted Origin/Referer
  independently of the global raw-path filter and derives the actor,
  organization and session digest only from the existing server context.
  The persistence store independently validates the current exact OAuth
  account, unexpired session, explicit current non-platform organization
  admin role, organization existence, scoped membership identity and
  current expected role within its snapshot transaction. It disallows
  self mutation and cross-org membership operations, checks the target
  account for promotion, and fences requester, affected actor and tenant.
  Role CAS or removal, canonical event and pending outbox commit atomically.
  No session digest, user email/display name, raw bearer or request body
  is included in that canonical event.
- Confirmed result is a no-store immutable receipt: operation
  (ROLE_CHANGE/REVOKE), acknowledgement (ACCEPTED/REPLAYED) and eventId.
  It is not a claim that the role still has its new value or that a
  read/projection was delivered. The UI submits the role observed on the
  member row and reloads the current list rather than replacing it with
  a historical receipt.
- Wrong scope/authority gets indistinguishable membership-unavailable 404
  after the existing outer admin gate; version conflict is fixed 409,
  unavailable or uncertain transaction is fixed 503. No blind retry on
  uncertainty. Refresh membership and reconcile the scoped canonical
  event and delivery with operations before making a new mutation.
  A new HTTP request uses a new server-generated operation identity;
  clients cannot choose a journal identity or replay token. Expected
  role is not a general optimistic-concurrency revision (ABA across
  separate actions is not eliminated); exact in-transaction CAS and
  coordinated guards protect the actual write.

## Operator-controlled activation, not an automatic migration

The following settings are necessary, not sufficient, and remain disabled
unless an operator explicitly provisions them in a reviewed cutover:

```properties
workflow.api.source-writer-mode=DURABLE_REQUIRED
workflow.api.guarded-membership.enabled=true
workflow.api.guarded-membership.audit-hmac-key-file=/run/secrets/membership-audit-hmac
```

The configuration refuses LEGACY mode, unavailable OAuth, insecure
session-cookie policy, disabled security/rate limits or enabled request/
Mongo-command diagnostic logging that could expose authority material.
Use a dedicated stable random 32-byte key in one canonical padded Base64
line on a protected read-only mounted secret; do not reuse credentials/
AES or the external TEST share key, generate a boot-time fallback, or
change the key without reviewing journal identity continuity. The mounted
key and same-Mongo verification are shared with the external TEST landing
boundary; the key values remain independent. The actual Spring-managed
Mongo factory supplies the database name and an actual session verified
against the same client used by the store. Configure replica-set snapshot
transactions, majority-journaled writes and bounded networking limits.
No runtime DDL, marker installation, source-guard provisioning or READY
promotion is performed.

Before enabling:

1. Inventory and drain all API, scheduler, core worker and startup writers
   for accounts, sessions, memberships, organizations, workflow definitions,
   immutable publication/draft snapshots, trigger registrations and deletes.
   Snapshot the current data and identify duplicates, legacy reserved orgs,
   malformed BSON identity and unmanaged writers. Prove rollback can keep
   historical canonical events and current authority intact.
2. Pre-provision existing unique membership index
   `manual_admission_member_org_unique` (userId, organizationId); canonical
   journal unique partition/operation and eventId indexes, and delivery
   unique partition/event/sink index exactly as defined in the store.
   Require simple collation, no hidden/sparse/partial/TTL variants.
   Validate canonical event schema against existing POLICY action records.
   Limit per-service runtime roles, freeze DDL, and preserve append-only
   journal. Do not rebuild/drop conflicting production indexes automatically.
3. Existing `admission_schema_preparation` rows must exactly match the
   store's `organization-membership-mutation-schema-v1` preparation schema.
   The independent `organization-membership-mutation-cutover-v1` certificate
   requires all affected legacy writers disabled/drained and all relevant
   future writers coordinated. PREPARED actor/org guard rows do not authorize
   a mutation. Requester, target and org must each have existing exact READY
   source guard protocol/revision/serialization rows, created only by an
   approved migration after coordination has been proven. Do not manually
   assert READY from an isolated fixture.
4. Set DURABLE_REQUIRED consistently across drained processes, not mixed with
   legacy-writing instances. Current source-writer code still denies
   various session start/revoke/switch, membership add, account upsert,
   organization mutation, draft/registration publication writers when
   required; these must be implemented or explicitly proven blocked before
   a functioning production cutover. In particular this patch alone does
   not establish new login/session lifecycle continuity, quota admission,
   immutable TEST share execution or native worker activation.
5. Verify current-admin denial, stale expected-role CAS, absent marker,
   PREPARED/missing source guard, cross-tenant target, concurrent last-admin
   protection and real late outbox rollback on an isolated replica set.
   Test actual HTTP origin, mode, expectedRole, receipt and no fallback.
   Account/session and tenant authorization remain per-transaction, not
   cached. Independently verify real source writer interlocks and drain
   before rollout; never re-enable unaudited mixed LEGACY writes as rollback.

The existing real Mongo test exercises the new public adapter through its
actual transactional store in the same disposable replica-set, in addition to
existing guard/replay/rollback/concurrency proofs. MVC tests exercise the
actual mapped role/revoke routes and guarded service with an adapter mock
for transport decisions; they are not a real deployed API+database E2E.
The frontend transport tests verify expected-role serialization. No
production deployment, source marker or data migration is performed by this
patch. Actual CI and full source-writer cutover remain release requirements.
