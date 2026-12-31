# Classified payload lifecycle eligibility (staged, not enabled)

Extends the dormant [classified envelope](CLASSIFIED_PAYLOAD_ENVELOPE.md) with a pure typed policy decision. Metadata contains opaque server-established IDs only, scoped purpose, exact immutable key version, retention dates, hold and state; it never contains plaintext, raw headers or ciphertext. Default remains metadata-only. Configuration supplies positive retention ceilings (diagnostics no longer than recovery); this code does not choose retention periods.

| Operation | Snapshot eligibility |
| --- | --- |
| Seal | Exact independently verified actor/resource/action grant and revision, pending capture, unexpired approved class/purpose, scoped current immutable key |
| Open | Same checks, stored material, current or decrypt-only key; revoked/unknown key denied |
| Purge | Exact separate grant, expired, not held or already purged; no key operation necessary |

Expiry is exclusive. Legal hold prevents purge but does not bypass expiry, revoked access or key status. Revoked keys deny new use; rotation selects a new immutable key while old versions may be decrypt-only per policy. Rewrapping requires a new whole envelope because content AAD binds wrapped DEK bytes. Deletion of ciphertext alone is not a guarantee that all replicas/backups or cached plaintext have been erased.

## Production gates (not implemented)
- Resolve authenticated actor and tenant-scoped resource/grant/key metadata from independently authoritative stores, not caller-provided DTOs. No global/admin shortcut, no cached stale-positive authorization.
- Atomically fence authority, payload and key revisions; durable monotonic access-intent event before any decrypt, explicit result disposition, reconciliation for uncertain operations; no use of this pure evaluator directly as the envelope AccessPolicy. Revocation and open need an explicit serialized linearization point. If revocation can happen while KMS is in flight, suppress and clear output until the authoritative final check; define behavior for already-in-flight operations. Audit outage denies reveal.
- KMS independently enforces exact tenant/purpose/version/state, authenticated wrapping context and managed credentials; no alias fallbacks or plaintext key persistence. No production provider implemented.
- Tenant-scoped CAS on payload lifecycle and a bounded indexed purge worker, hold-vs-purge fencing, tombstone + journal atomic with deletion or durable reconciliation; bounded retries and idempotency. Backup expiration, legal hold propagation and separately audited access/retention policies are mandatory.
- Metadata audit events contain actor, tenant, resource/version, purpose, operation, intent/correlation ID, time, outcome and controlled reason, not raw payloads or arbitrary exception messages. Retention for metadata is separate from ciphertext and must avoid unbounded growth. Never silently overwrite a retained payload.
- Document access/retention policy, threat model, migration, KMS outage, key retirement, audit outage, hold and purge incident runbooks and integration/concurrency tests before enabling.

Threat note: tenant cross-read, stale key/grant, action substitution, expired reveal, and purge during hold are denied by exact typed snapshot checks. Unit tests prove these checks, **not concurrent authorization/revocation, persistence, legal compliance, KMS integration, or deletion from backups**. No existing endpoint, credential/session, policy or logging behavior changes; no network calls, new dependency or API surface. OWASP API categories are unchanged at runtime; object/function security and bounded input are future adapter gates, including data disclosure, abuse limits and inventory. 
