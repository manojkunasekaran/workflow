# Coordinated organization membership mutation (staged)

This bounded source writer role-changes or revokes an existing actual MongoDB
organization membership. It is not an invitation writer, organization delete,
global user/session mutation, production route, Spring bean or automatic
migration. The existing product member service remains unchanged; its legacy
source interlock still denies in DURABLE_REQUIRED mode.

## Authority and last-admin protection

The command contains a server-bound current OAuth session context, a parsed
membership ObjectId, exact expected role, explicit operation, optional new role,
and a stable server-generated operation UUID. A role change must provide a
different supported role; revocation must explicitly select REVOKE and omit a
new role. No target actor supplied by the caller can act as authority.

The current requester must have an actual active OAuth account, valid current
organization session, and exact current ORGANIZATION_ADMIN membership; global
platform-admin authority is deliberately not a substitute in this first
coordinated path. The affected user and organization are resolved from the
existing membership and verified against the natural-key unique index. Role
grant/change also requires an actual target OAuth account without platform
fallback. An orphan membership may be revoked only if its affected actor guard
already exists and is READY.

Self role changes or self revocation are denied. Since the distinct requester
is independently verified as an organization admin, at least one admin
remains; the shared actor+organization mutation fence protects that proof
against concurrent reciprocal demotion/revocation. No unbounded count of all
organization members is needed.

## Atomic source and audit mutation

An explicitly certified schema and drained cutover marker, verified unique
indexes, and READY source guards for requester actor, affected actor, and
organization are required. No code here creates or promotes them. All affected
source writers and authority readers must use the same verified-client
transaction protocol; markers alone do not certify operational migration.
Freeze DDL/source privileges and drain in-flight legacy/mixed-version writers
before a separately approved cutover. A future API adapter must additionally
require `workflow.api.source-writer-mode=DURABLE_REQUIRED`; never invoke this
writer while the legacy source service can still mutate the same records.

One primary/snapshot/majority+journal transaction serializes the three
verified source scopes, CAS-updates or deletes the exact membership record by
identity, organization, actual user and expected role, and inserts a canonical
immutable event (`ORGANIZATION_MEMBER_ROLE_CHANGED` or
`ORGANIZATION_MEMBER_REVOKED`) with delivery outbox. The audit holds opaque
actor/affected actor/membership/org identifiers, previous and new role (only
when applicable), HMAC operation identity/fingerprint and outcome/time. It
never contains account email/display name, session hash/token, bearer share
token, raw request body or credentials. Delivery is pending, not evidence of
projection consumption.

Exact current-admin replays recover the committed historical event receipt;
they do not repeat the membership mutation or affected actor authority change.
Different requests with the same scoped operation ID conflict. An uncertain
commit is reconciliation-required, not permission to blindly retry a new write.

Revocation removes only the membership from this organization. Other
organization memberships, the user account, and existing sessions remain
unchanged; subsequent authorization must re-read current membership under the
coordinated guard. This does not globally revoke platform authority or cancel
previously accepted workflow roots, nor does it itself revoke independently
issued external bearer links. Any product policy tying existing shares to the
issuer's current membership must be explicitly enforced and tested separately.

## Before production connectivity

Wire existing member API roles/removal through a narrow expected-role server
contract and current session binding, with managed HMAC key and idempotency
operation plumbing, actual source interlock, certified migration/rollback,
audited projection/delivery, and explicit conflict UX. Coordinate remaining
membership invitation, account/session, organization deletion/bulk membership,
direct administrative/maintenance and other source writers. Never set READY
from a fixture, read-only probe or API. Verify current policy readers including
TEST share, quota, MCP, and admission use the shared protocol and do not retain
stale grants. Release requires actual Mongo replica-set rollback, reciprocal
admin race, stale role, cross-organization, revocation/current authorization,
legacy denial and audit projection evidence.
