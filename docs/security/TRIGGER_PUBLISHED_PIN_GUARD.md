# Pre-effect publication pin guard (poll and webhook inbound)

A valid current published workflow must resolve to a positive PUBLISHED
snapshot with exact organization, workflow and version. The generic
snapshot-to-definition mapper also serves history/restore and labels even
a restore backup as a read-only PUBLISHED definition. A malformed
published pointer could previously reach poll HTTP/reprocess (before
engine claim) or webhook verifier configuration from a backup.

The shared snapshot mapper now exposes a strict, tenant-required pin
predicate. Poll production cycles/reprocess reject a wrong pin before
registration, provider HTTP, metrics or dispatch. Webhook inbound
resolution rejects wrong pin with its existing generic 404 before returning
any trigger or verification configuration. No fallback to draft when an
explicit published pin is invalid. Existing test previews and explicitly
legacy unversioned webhook behavior are unchanged; no new fallback is
introduced. A pre-existing valid PUBLISHED pin still works.

Tests: the match predicate rejects missing/type/tenant/workflow/version
mismatch; actual poll service entrypoints reject backup and foreign
snapshot without any HTTP, registration or execution interaction; actual
webhook resolver with active token and usable draft denies backup and
wrong version (generic not found). Existing positive published and draft
preview tests retain their assertions. Synthetic/mock-backed evidence only.

No authentication, signature, token, quota, endpoint, or storage change.
No vendor calls, new dependencies or production migration. Scope is
defense-in-depth on these two paths, not complete trigger consistency.
Scheduler, form, central admission and contained MCP catalog need the same
invariant before full cutover; already-admitted root pin validation is the
separate engine guard. Registration tenant/generation, exact applied
provider binding, external subscription reconciliation, immutable journal,
transactional publication and removal of legacy unversioned paths remain
release gates. Do not automatically rebuild missing historical snapshots
from drafts or retry/quarantine effects by guessing old provider config.
