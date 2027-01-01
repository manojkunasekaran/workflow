# Remaining Java CodeQL findings: source inventory and policy review

Read-only review of PR #11 at `587cff319c018793141a56bfe1f6dcfb597ecf37`. The
[exact-head Java job](https://github.com/manojkunasekaran/workflow/actions/runs/53125949458/job/164511504563)
completed on 2027-01-01 at 10:33 UTC. Its actual SARIF summary reported 3 high,
0 critical, 0 medium, 0 low, 0 unknown and 0 suppression-metadata records:
`java/potentially-weak-cryptographic-algorithm` at DataTransformUtils:382,
`java/user-controlled-bypass` at AuthController:93 and `java/xss` at
WebhookEventController:47. These are raw scanner records, not evidence of three
confirmed exploits. The enforced release gate continues to block them. No
suppression, migration, deployment, provider call, database change or policy
activation was performed in this review.

## Secure-by-default decision after this baseline review

On 2027-01-01, the project owner directed the development team to prioritize a secure platform and better standards over legacy compatibility. Accordingly, the development policy is SHA-256 only for workflow checksums: explicit legacy or unsupported values fail closed, never change output via silent substitution. New OAuth accounts must be isolated by default; administrative authority must be current, explicitly verified and non-sticky, with no first-user takeover or automatic shared administrator organization membership. OAuth startup must not create demo identities or restore insecure shared memberships. Development changes and final scanner/test evidence are tracked separately from this historical source inventory. No actual production data deletion, migration, deployment or release is authorized by this decision.

## 1. Explicit legacy MD5 checksum

The exact-head Java production inventory fetched and checked all 523
`src/main/java` files (zero read errors), searching for direct MD5 references
and calls to `calculateStringHash`. The only production computation is
`DataTransformUtils.calculateStringHash`, selecting MD5 only for explicit
case-insensitive, trimmed expression MD5, otherwise SHA-256.
`DataTransformTaskExecutor:89` is its sole direct production caller, in the
user-configured DATA_TRANSFORM/CALCULATE_HASH operation. The corresponding
TransformOperation enum comment is the other direct reference. No direct
application-authentication/credential cryptography consumer was found.
The separate `sha256Hex` helper remains distinct. The utility test pins the MD5
and SHA-256 known vectors; the studio renderer warns that MD5 is legacy and not
appropriate for passwords, signatures, authentication or security-sensitive
integrity. This source inventory does not prove that individual customer
workflows do not use the output for security purposes.

MD5 is collision-prone. Do not change existing outputs silently, substitute a
different library merely to avoid a finding, hide it from analysis, or assume
that the absence of internal auth callers is release approval.

### Historical compatibility and migration considerations

1. In a separately authorized read-only database inventory, count and list
   identifiers/version numbers only for persisted workflow definitions and
   immutable workflow versions whose tasks select DATA_TRANSFORM,
   CALCULATE_HASH, and trim/case-insensitive MD5. Include draft and published
   definitions, and running/paused executions pinned to matching versions.
   Include any supported nested task structures. Do not export workflow inputs,
   payloads, credential fields, or actual hash values. No deployed database is
   available to establish this inventory now.
2. Identify the contract and any downstream consumers for each affected
   version; identify whether the checksum is used in security-sensitive
   decisions, in which case immediately plan replacement with the appropriate
   standard (SHA-256 for non-secret digest, HMAC or signature for authentication,
   dedicated password hashing for passwords). Changing the digest string
   length/content is a breaking data contract.
3. Preferred direction for an enterprise product: prohibit new legacy MD5
   configurations through every authoring/publish channel after owner approval,
   migrate affected definitions to an explicit new version using the appropriate
   replacement algorithm, confirm downstream compatibility, and retire the
   legacy implementation once no accepted pinned executions need it.
   Alternatively, if unavoidable, an explicitly approved, expiring legacy
   compatibility policy may preserve exact output only for already identified
   non-security pinned versions, with auditable migration deadlines. Such a
   policy is not a scanner suppression or automatic release exception.
4. Test fixed vectors and preservation of historical/pinned results; publish
   rejection for new MD5 selections after policy takes effect; mixed
   legacy/strong workflows and pause/resume on exact pins; authorized migration
   creating new immutable versions without altering historic versions; ensure
   rollback policy cannot reactivate retired algorithms. Re-scan final release
   head. No automated migration or exception is implemented here.

## 2. OAuth provider identity and platform authority

The callback in `AuthController:93` calls the provider exchange and
`UserAuthService.upsertOAuthUser`. Browser-supplied code/state are not raw
identity claims: OAuthSignInService uses state cookie comparison and PKCE,
fixed Google HTTPS token/UserInfo URLs; the dedicated OAuth sign-in transport
disables redirects and has bounded connect/read timeouts. It checks successful
response, nonempty access token and nonempty provider subject. The wire profile
is copied to a closed immutable identity with a private constructor; no
application route accepts the email-verification flag as a request DTO.
Admin-by-email requires the verified provider claim plus configured allowlist.
This supports trust-boundary review but is not independently executed provider
verification or scanner clearance. Prefer an established OIDC client and
issuer/audience/nonce/expiry validation with UserInfo subject binding as a
future hardening step, using a real configured provider in an authorized test.

The complete 523-file Java inventory found these direct
`UserAccount.setPlatformAdmin` writers:

- UserAuthService:97,99: OAuth first-user bootstrap (explicit opt-in), or
  verified provider email on configured allowlist. Existing true flags are
  sticky (no removal on allowlist deletion, email change or unverified email).
- DemoSignInService:117: DEMO identity role creation, using DEMO-specific
  sign-in method and the guarded demo service.
- DataMigrationStartupRunner:341,373,400: standard DEMO accounts seeded on
  **every startup**, regardless of auth mode. The same startup runner always
  creates platform-admin-org if absent and `migrateUserMemberships` assigns
  platform admins to that org and every user lacking any valid membership to
  that org, regardless of mode. Thus even if store starts empty, normal
  application startup creates demo accounts before a later OAuth callback;
  the current OAuth first-user bootstrap count==0 generally cannot hold then.
  Its check-then-grant would also be racy if startup seeding were disabled.

The direct setter and literal field-name inventory found no separate
application manual OAuth global-admin grant writer. OrganizationMemberService
updates only organization membership roles. The admin organization controller
manages organizations and membership. Dormant SourceAuthorityPreparation
reads the platformAdmin field and denies true for scoped admission; it does
not grant global privilege. External database edits or legacy data may exist;
there is no deployed database inventory here.

The SessionOrganizationContextFilter reloads the account for each protected
request and sets AuthContext from the persisted boolean. UserAuthService
requireUser rejects stale DEMO or unknown provenance when OAuth mode is active.
PlatformAdminAccess checks AuthContext; organization access bypasses ordinary
membership for platform admins. Existing OAuth account records do not store
grant provenance or email_verified status; deleting an allowlist entry is not
currently a revocation. The session service has revokeAllSessionsForUser but
it is not a universal authority-change fence.

Separately, UserAuthService.ensureDefaultOrganization currently auto-enrolls
new ordinary OAuth users as MEMBER of platform-admin-org if that org exists
(which normal startup ensures). This auto-enrollment is a tenant-policy concern,
not an OAuth claim forgery. The startup membership repair can also restore
unintended access after deletion. No automatic role or membership changes are
safe without a selected policy and inventory of existing customer memberships.

### Mode-aware migration / reconciliation (not enacted)

- Obtain owner decision on signup (isolated personal organization vs invitation)
  and whether allowlist is authoritative or audited explicit global grants
  remain. Require verified identity and explicit provider subject binding for
  initial/bootstrap operator; never silently reinterpret existing boolean
  flags. Do not use open signup to populate an operator organization.
- Inventory account identifiers, sign-in method, counts of global admin flags,
  declared configuration and membership-role provenance/identifiers, not
  emails in logs or secrets. Review existing operator(s), unrecognized/manual
  provenance, demo accounts and orphaned records. Confirm at least one
  verified configured legitimate operator before revocation or mode switch.
  Establish protected recovery procedure and last-authorized-operator checks.
- In future secure OAuth policy, stop automatic demo user seeding and demo
  organization repair, stop automatically assigning ordinary OAuth users to
  operator organization, and distinguish true data-orphan repair from
  membership authorization. Preserve data and existing demo mode behavior;
  do not automatically delete historic demo accounts/memberships or relocate
  records during ordinary startup. An explicit maintenance reconciliation
  validates and migrates existing rows under owner-approved disposition,
  produces counts and audit evidence, and is safe to rerun.
- Introduce explicit grant provenance (configured authoritative subject/email,
  optional audited manual grant if selected; bootstrap is a separate, atomic,
  one-time enrollment and not a query count race). Reconcile stored grants
  against current effective policy. Revoke old sessions and enforce authority
  at the live request/transaction boundary; coordinate existing role writers
  with source authority fences. Test access removal after policy change,
  unverified/changed claims, duplicate OAuth callbacks, concurrent bootstrap
  attempts, last-admin lockout prevention, no demo authorization in OAuth,
  startup twice without demo seeding/operator membership restoration in secure
  mode, and mode-independent orphan-data migration without privilege creation.
- Current release must remain blocked until policy and deployed migration,
  access-control, provider, and final scanner evidence are approved; do not
  infer user authorization from this review.

## 3. Webhook challenge reflection

The webhook verifier requires a resolved callback token and configured challenge
mode, and only reflects the protocol challenge as text/plain UTF-8 or as a JSON
string inside a JSON object using Jackson JsonStringEncoder on both keys and values.
The controller independently allowlists those media types, sets exact content
type and nosniff/no-store, rejects unexpected service media types; it does not
honor a caller's HTML Accept as output format. GET challenge is not a workflow
execution. `deploy/nginx/default.conf` passes the upstream response for /rest/
and applies nosniff at the edge. Actual MVC tests use malicious-markup-shaped
input, HTML Accept, Unicode/plain and escaped JSON, and unexpected media type
rejection. No executable HTML path was demonstrated in this reviewed code.

The exact echo is an intentional provider handshake; do not escape plain text
into HTML entities, truncate it, or rewrite the scanner visibility merely to
obtain a green report. Additional defense-in-depth may use a restricted
response representation type rather than general ResponseEntity forwarding,
and a response-specific CSP sandbox where compatible with direct provider
consumers, but these must preserve byte-exact challenge and JSON semantics and
be verified in the actual deployed gateway/browser. Verify headers for both
representations via real Nginx+API test, including HTML Accept, direct navigation,
embedding, Unicode and script/control characters, plus no execution side
effects. Finding-specific disposition and owner review remain required.
