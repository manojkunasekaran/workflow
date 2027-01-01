# Organization settings boundary

The platform administration organization list/detail/create/rename responses
are metadata DTOs only. They never serialize the arbitrary stored
`Organization.settings` map, including encrypted MCP credentials or unknown
nested settings. The platform rename dialog now sends only the organization
name. Requests that submit any non-null generic settings map are rejected
before repository effects; use the existing typed organization Appearance,
Webhook and MCP settings endpoints instead. No existing settings are deleted.

Typed settings writes now use a single server-read organization snapshot and
a server-managed `settingsRevision` compare-and-set. Only the intended typed
namespace and revision are updated in MongoDB, not the entire organization
document. A stale write fails without returning a success or token. A legacy
null/missing revision initializes to 1, only when the observed revision still
matches; a legacy null/missing parent settings map is initialized only when
both parent and revision still match. This preserves other preferences and
unknown fields without allowing an unrelated appearance change or rename to
restore a revoked webhook policy or an old MCP token. Rename touches only
display name and timestamp. Open webhook reads require an actual Boolean true,
not a string or number that can be coerced into enabling unsigned access.

The legacy source-writer interlock covers organization create/rename/delete and
all typed settings mutation paths, with no fallback in DURABLE_REQUIRED.
This patch closes broad settings exposure and stale document replacement in
the covered active paths; it is not canonical audited policy mutation or proof
that old/mixed-version writers have been drained. Other source/admin writers,
direct maintenance access, source fence transaction integration, canonical
policy-change journal/delivery and audited read projection must be coordinated
before READY. Older binaries performing full-document organization saves
cannot coexist with a certified new-source cutover. MCP inbound containment is
unchanged; the patch does not enable the inbound server or expose existing
tokens to the platform admin DTO. Token regeneration still returns its newly
generated token only after a successful encrypted typed settings mutation.
