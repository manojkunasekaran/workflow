# Coordinated TEST draft slug mutation (staged)

This bounded persistence path changes the active FORM draft's slug and its
existing TEST registration together. It does not replace or validate an
arbitrary workflow graph, create a registration, activate a trigger, publish,
modify a PROD registration, capture a full graph on every edit, or issue an
external link. It is not exposed through Spring or an HTTP route.

## Operation

The server-bound command identifies the current OAuth organization admin,
workflow, exact existing TEST registration, expected positive draft version and
expected registration timestamp, a bounded canonical new slug and a stable
server-generated operation UUID. The source is read from actual mapped MongoDB
collections; request-supplied actor/tenant/graph cannot substitute for it.
Existing role authorization is deliberately narrowed to explicit organization
admins for this first operation. No platform-only fallback.

The writer requires verified unique membership, registration environment/slug
and workflow/environment indexes and canonical journal/delivery uniqueness.
Explicit schema and cutover certifications must already exist. The cutover
certificate must be issued only after all relevant source writers are
coordinated, legacy source writes disabled, and in-flight/mixed-version
writers drained. The writer cannot create, promote or repair either certificate
or READY actor/organization fences. DDL and direct source privileges must be
frozen for the coordinated deployment; a marker does not itself prove
migration or make an unfenced writer safe.

In one same-client, primary, snapshot, majority+journal transaction:

1. Revalidate current admin session and membership.
2. Check the exact registration and draft tenant, identity, active TEST/FORM
   classification, current draft index, timestamp and matching slug; reject
   ambiguous, stale, foreign and malformed state. An existing published version
   remains unchanged.
3. Check global TEST slug collision under the required unique index. A racing
   duplicate aborts the entire transaction.
4. Fence the actor and organization source mutation, incrementing their
   authority revisions; then CAS-update the actual workflow draft's form slug,
   draftVersion, unpublished flag and audit timestamp/actor; synchronize the
   exact TEST registration slug, candidate draftVersion and timestamp. Neither
   existing PROD registration nor published version history changes.
5. Insert the immutable canonical metadata-only revision event
   `TEST_FORM_DRAFT_SLUG_CHANGED` and its `CANONICAL_PROJECTION` delivery outbox
   row atomically with both source updates. The journal records previous and
   committed draft versions, registration identity/timestamp and keyed
   operation/fingerprint digests. It contains no raw slug, graph, session
   signing secret, user email or bearer token. Delivery remains pending; this
   is not a claim that the existing UI projection has consumed the event.

An exact replay uses the scoped HMAC operation identity and request fingerprint,
requires current membership and the exact committed audit/delivery identity,
and returns the original immutable revision receipt, not a statement about
the present draft. A different request with the same operation ID conflicts.
An unknown commit is reconciliation-required; never blindly apply a new write.

The revision receipt is metadata-only immutable evidence, not an alternate
published-version document or full graph. Later explicit share issuance uses
the separately authorized immutable TEST draft snapshot writer. Old candidate
revision/timestamp pins cannot be considered current after a committed change.
Existing accepted root snapshot retention/revocation semantics remain separate.

## Required before connecting a route

- Complete source interlock and all writers (including auth/session/org/member,
  integration metadata, registration and administrative/migration writers),
  coordinated source mutation audit, mixed-version drain, verified cutover
  certificates, privilege/DDL freeze and rollback.
- Implement stable managed HMAC key provisioning and operation identity plumbing
  from actual authenticated server request context. Decide and enforce
  permission scope before broadening the admin-only mutation.
- Integrate canonical audit projection into the existing workflow audit product;
  confirm delivery and retention. No duplicate raw legacy audit write or
  false claim of user-visible audit until projection is verified.
- Wire a narrow validated Studio slug editing operation with expected-revision
  conflict handling; do not route generic graph edit payloads into this writer.
- Verify actual Mongo replica-set failure/rollback and replay, concurrent
  source writer conflicts and slug uniqueness, registration revision binding,
  tenant isolation, published version and PROD preservation, and UI behavior.
  Then separately verify external issuance/verification/revocation, immutable
  execution root pin, TEST quotas, runtime delivery, data classification,
  managed graph protection, historical access audit and retention.

No live environment or authority marker is created by this implementation.
